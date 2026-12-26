/*
 * Copyright (C) 2026 yuuki324 <https://github.com/yuuki324/HideAccessibility>
 * Copyright (C) Nitsuya <https://github.com/Nitsuya/DoNotTryAccessibility>
 *
 * This file is part of HideAccessibility, a port of DoNotTryAccessibility.
 *
 * This program is free software: you can redistribute it and/or modify it under the
 * terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with this
 * program. If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.hide.accessibility.data

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import app.hide.accessibility.Const
import io.github.libxposed.service.XposedService
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.util.Collections

/**
 * 隐藏列表与模块运行参数（日志等级、自检窗口）的**唯一**跨进程存储通道。
 *
 * 注意：本类会被 App 进程与 `system_server` 进程同时加载，因此严禁在此直接引用 `compileOnly` 的
 * `io.github.libxposed.api.*`（包括 `ModuleLog`），以免在低版本 ART 类校验阶段产生 `NoClassDefFoundError`；
 * hook 侧日志通过 [listen] 注入回调解耦。
 */
object ConfigStore {

    /** 框架服务的 remote preferences（App 侧，只有拿到服务后才可用） */
    @Volatile
    private var remotePrefs: SharedPreferences? = null

    /** 通道状态，用于界面诊断展示 */
    @Volatile
    var channelState: String = "未初始化"
        private set

    /** 框架服务已连接但 RemotePreferences 获取失败时置为 true，供界面弹出显式异常警告 */
    @Volatile
    var hasChannelError: Boolean = false
        private set

    @Volatile
    private var recoveryAttempted = false

    fun bindService(service: XposedService?): Boolean {
        if (service == null) {
            remotePrefs = null
            hasChannelError = false
            channelState = "框架服务未绑定 → 无法读写配置"
            return false
        }
        val ok = runCatching {
            remotePrefs = service.getRemotePreferences(Const.CONFIG_PREFS_NAME)
            hasChannelError = false
            channelState = "RemotePreferences (${Const.CONFIG_PREFS_NAME})"
            true
        }.onFailure {
            remotePrefs = null
            hasChannelError = true
            channelState = "取 RemotePreferences 失败: ${it.message}"
            Log.e(Const.TAG, "getRemotePreferences failed", it)
        }.getOrDefault(false)

        if (ok && !recoveryAttempted) {
            recoveryAttempted = true
            recoverLegacyInterruptedSelfCheck()
            cleanupStaleSelfCheckFlag()
        }
        return ok
    }

    // ------------------------------------------------------------------ system_server 侧监听与读取

    @Volatile
    private var remoteProvider: (() -> SharedPreferences)? = null

    @Volatile
    private var remote: SharedPreferences? = null

    @Volatile
    private var hookLogSink: ((minLevel: LogLevel, message: String, tr: Throwable?) -> Unit)? = null

    @Volatile
    private var onLogLevelChanged: ((LogLevel) -> Unit)? = null

    /** 强引用持有，防止被 RemotePreferences 的 WeakHashMap 在 GC 时回收 */
    private val remoteChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == null ||
            key == Const.KEY_BLOCK_APPS ||
            key == Const.KEY_SELF_CHECK_UNTIL ||
            key == Const.KEY_LOG_LEVEL
        ) {
            synchronized(reloadLock) {
                reloadLocked(freshRemote() ?: prefs, reason = "listener")
            }
        }
    }

    /**
     * 被 hook 进程侧登记句柄（`system_server` 由框架注入）。
     */
    fun listen(
        onLevelSync: (LogLevel) -> Unit,
        logger: (minLevel: LogLevel, message: String, tr: Throwable?) -> Unit,
        provider: () -> SharedPreferences,
    ): Boolean {
        onLogLevelChanged = onLevelSync
        hookLogSink = logger
        remoteProvider = provider
        val prefs = runCatching { provider() }
            .onFailure { logger(LogLevel.ERROR, "getRemotePreferences failed", it) }
            .getOrNull() ?: return false
        synchronized(reloadLock) {
            remote?.let { old ->
                if (old !== prefs) {
                    runCatching { old.unregisterOnSharedPreferenceChangeListener(remoteChangeListener) }
                }
            }
            remote = prefs
            reloadLocked(prefs, reason = "init")
            runCatching {
                prefs.registerOnSharedPreferenceChangeListener(remoteChangeListener)
            }.onFailure {
                logger(LogLevel.ERROR, "listener registration failed: ${it.message}", null)
            }
        }
        return true
    }

    fun shutdownForHotReload() {
        synchronized(reloadLock) {
            runCatching { remote?.unregisterOnSharedPreferenceChangeListener(remoteChangeListener) }
            remote = null
            remoteProvider = null
            hookLogSink = null
            onLogLevelChanged = null
        }
    }

    // ------------------------------------------------------------------ App 侧读写

    val hasChannel: Boolean get() = remotePrefs != null

    @Volatile
    private var appFallback: SharedPreferences? = null

    /**
     * Direct Boot 安全兜底：框架可能在开机后用户尚未解锁锁屏前就向 `XposedProvider` 投递 Binder 并拉起 Application，
     * 此时访问凭据加密区（CE）SharedPreferences 会直接抛 `IllegalStateException` 导致进程崩溃。
     */
    private fun safeLocalPrefs(context: Context): SharedPreferences? {
        appFallback?.let { return it }
        val unlocked = runCatching {
            context.getSystemService(UserManager::class.java)?.isUserUnlocked != false
        }.getOrDefault(true)
        val storageCtx = if (unlocked) {
            context
        } else {
            runCatching { context.createDeviceProtectedStorageContext() }.getOrDefault(context)
        }
        return runCatching {
            storageCtx.getSharedPreferences(Const.LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()?.also {
            if (unlocked) appFallback = it
        }
    }

    fun attachApp(context: Context) {
        safeLocalPrefs(context)
    }

    /** App 侧读取当前隐藏列表 */
    fun read(context: Context): Set<String> {
        val src = remotePrefs ?: safeLocalPrefs(context) ?: return emptySet()
        return runCatching { src.getStringSet(Const.KEY_BLOCK_APPS, null) }
            .getOrNull()
            ?.let { HashSet(it) }
            ?: emptySet()
    }

    /** App 侧写入隐藏列表；返回是否真正写入了框架通道 */
    fun write(context: Context, packages: Set<String>): Boolean {
        val snapshot = HashSet<String>(packages.size)
        for (pkg in packages) {
            val trimmed = pkg.trim()
            if (trimmed.isNotEmpty() && trimmed != "android" && trimmed != "system") {
                snapshot.add(trimmed)
            }
        }
        val target = remotePrefs
        if (target != null) {
            val ok = runCatching {
                target.edit().putStringSet(Const.KEY_BLOCK_APPS, snapshot).commit()
            }.onFailure {
                Log.e(Const.TAG, "write remote preferences failed", it)
            }.getOrDefault(false)
            if (ok) {
                runCatching { appFallback?.edit()?.putStringSet(Const.KEY_BLOCK_APPS, snapshot)?.apply() }
                return true
            }
        }
        runCatching { appFallback?.edit()?.putStringSet(Const.KEY_BLOCK_APPS, snapshot)?.apply() }
        return false
    }

    /** App 侧读取当前日志等级（默认 [LogLevel.ERROR]） */
    fun readLogLevel(context: Context): LogLevel {
        val src = remotePrefs ?: safeLocalPrefs(context) ?: return LogLevel.DEFAULT
        val code = runCatching { src.getInt(Const.KEY_LOG_LEVEL, LogLevel.DEFAULT.code) }
            .getOrDefault(LogLevel.DEFAULT.code)
        return LogLevel.fromCode(code)
    }

    /** App 侧写入日志等级；返回是否已同步进框架通道 */
    fun writeLogLevel(context: Context, level: LogLevel): Boolean {
        runCatching { safeLocalPrefs(context)?.edit()?.putInt(Const.KEY_LOG_LEVEL, level.code)?.apply() }
        val target = remotePrefs ?: return false
        return runCatching {
            target.edit().putInt(Const.KEY_LOG_LEVEL, level.code).commit()
        }.onFailure {
            Log.e(Const.TAG, "writeLogLevel failed", it)
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------------ system_server 侧无锁快照判定

    @Volatile
    private var blockedSet: Set<String> = emptySet()

    @Volatile
    private var selfCheckUntilElapsed: Long = 0L

    @Volatile
    var currentLogLevel: LogLevel = LogLevel.DEFAULT
        private set

    /** 配置代数序号：每次隐藏名单或自检窗口变化时自增，供 `CallerGuard` 的零装箱 UID 决策表 O(1) 瞬时失效 */
    @Volatile
    var generation: Int = 1
        private set

    private const val RELOAD_TTL_MS = 2_500L
    private const val MAX_SELF_CHECK_WINDOW_MS = 10_000L

    @Volatile
    private var loadedAt = 0L

    private val reloadLock = Any()

    /** 快速短路：当前既没有任何被隐藏应用，也不在临时自检窗口内时，热路径无需查 UID 或包名直接放行 */
    fun hasAnyActiveRule(): Boolean =
        currentBlockedSet().isNotEmpty() || isSelfCheckWindowActive()

    fun blockedSnapshot(): Set<String> = currentBlockedSet()

    fun blockedCount(): Int = currentBlockedSet().size

    fun isBlocked(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false
        val current = currentBlockedSet()
        if (current.contains(packageName)) return true
        if (packageName == Const.MODULE_PACKAGE && isSelfCheckWindowActive()) return true
        return false
    }

    fun isSelfCheckWindowActive(): Boolean {
        val until = selfCheckUntilElapsed
        if (until <= 0L) return false
        val now = SystemClock.elapsedRealtime()
        return now < until && (until - now) <= MAX_SELF_CHECK_WINDOW_MS
    }

    private fun currentBlockedSet(): Set<String> {
        if (remote == null && remoteProvider == null) return blockedSet
        val now = SystemClock.elapsedRealtime()
        if (now - loadedAt < RELOAD_TTL_MS) return blockedSet
        synchronized(reloadLock) {
            if (SystemClock.elapsedRealtime() - loadedAt < RELOAD_TTL_MS) return blockedSet
            val prefs = freshRemote() ?: return blockedSet
            reloadLocked(prefs, reason = "ttl")
        }
        return blockedSet
    }

    fun forceReload() {
        val prefs = freshRemote() ?: return
        synchronized(reloadLock) {
            reloadLocked(prefs, reason = "probe")
        }
    }

    private fun freshRemote(): SharedPreferences? {
        val fresh = runCatching { remoteProvider?.invoke() }.getOrNull()
        if (fresh != null && fresh !== remote) {
            remote?.let { old ->
                runCatching { old.unregisterOnSharedPreferenceChangeListener(remoteChangeListener) }
            }
            remote = fresh
            runCatching { fresh.registerOnSharedPreferenceChangeListener(remoteChangeListener) }
        }
        return fresh ?: remote
    }

    private fun reloadLocked(prefs: SharedPreferences, reason: String) {
        val rawSet = runCatching { prefs.getStringSet(Const.KEY_BLOCK_APPS, null) }.getOrNull()
        val nextSet: Set<String> = if (rawSet.isNullOrEmpty()) {
            emptySet()
        } else {
            Collections.unmodifiableSet(HashSet(rawSet))
        }
        val nextUntil = runCatching { prefs.getLong(Const.KEY_SELF_CHECK_UNTIL, 0L) }.getOrDefault(0L)
        val nextLevel = LogLevel.fromCode(
            runCatching { prefs.getInt(Const.KEY_LOG_LEVEL, LogLevel.DEFAULT.code) }
                .getOrDefault(LogLevel.DEFAULT.code),
        )

        val listChanged = nextSet != blockedSet
        val untilChanged = nextUntil != selfCheckUntilElapsed
        val levelChanged = nextLevel != currentLogLevel
        blockedSet = nextSet
        selfCheckUntilElapsed = nextUntil
        currentLogLevel = nextLevel
        loadedAt = SystemClock.elapsedRealtime()
        if (reason == "init" || listChanged || untilChanged) {
            generation++
        }

        if (reason == "init" || levelChanged) {
            onLogLevelChanged?.invoke(nextLevel)
        }
        if (reason == "init" || listChanged) {
            hookLogSink?.invoke(
                LogLevel.INFO,
                "block list updated ($reason): ${nextSet.size} package(s), logLevel=${nextLevel.name}",
                null,
            )
        }
    }

    // ------------------------------------------------------------------ 非破坏式自检支持

    fun beginSelfCheckWindow(durationMs: Long): Boolean {
        val target = remotePrefs ?: return false
        val safeDuration = durationMs.coerceIn(500L, MAX_SELF_CHECK_WINDOW_MS)
        val until = SystemClock.elapsedRealtime() + safeDuration
        return runCatching {
            target.edit().putLong(Const.KEY_SELF_CHECK_UNTIL, until).commit()
        }.onFailure {
            Log.e(Const.TAG, "beginSelfCheckWindow failed", it)
        }.getOrDefault(false)
    }

    fun endSelfCheckWindow(): Boolean {
        val target = remotePrefs ?: return false
        return runCatching {
            target.edit().remove(Const.KEY_SELF_CHECK_UNTIL).commit()
        }.onFailure {
            Log.e(Const.TAG, "endSelfCheckWindow failed", it)
        }.getOrDefault(false)
    }

    private fun cleanupStaleSelfCheckFlag() {
        val target = remotePrefs ?: return
        runCatching {
            if (target.contains(Const.KEY_SELF_CHECK_UNTIL)) {
                target.edit().remove(Const.KEY_SELF_CHECK_UNTIL).apply()
            }
        }
    }

    private const val LEGACY_KEY_SELF_CHECK_BACKUP = "_self_check_backup"

    private fun recoverLegacyInterruptedSelfCheck(): Boolean {
        val target = remotePrefs ?: return false
        val backup = runCatching { target.getStringSet(LEGACY_KEY_SELF_CHECK_BACKUP, null) }.getOrNull()
            ?: return false
        val restored = runCatching {
            target.edit()
                .putStringSet(Const.KEY_BLOCK_APPS, HashSet(backup))
                .remove(LEGACY_KEY_SELF_CHECK_BACKUP)
                .commit()
        }.onFailure { Log.e(Const.TAG, "recoverLegacyInterruptedSelfCheck failed", it) }
            .getOrDefault(false)
        if (restored) {
            Log.w(Const.TAG, "restored hidden list from legacy interrupted self-check (${backup.size} package(s))")
        }
        return restored
    }

    // ------------------------------------------------------------------ 导入导出

    fun exportXml(packages: Set<String>): String = buildString {
        append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n")
        append("<map>\n")
        append("    <set name=\"${Const.KEY_BLOCK_APPS}\">\n")
        packages.sorted().forEach { append("        <string>${escapeXml(it)}</string>\n") }
        append("    </set>\n")
        append("</map>\n")
    }

    fun parseXml(parser: XmlPullParser): MutableSet<String> {
        val result = HashSet<String>()
        var insideBlockSet = false
        var hasNamedSet = false
        val fallbackStrings = HashSet<String>()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "set" -> {
                        val setName = parser.getAttributeValue(null, "name")
                        if (setName != null) hasNamedSet = true
                        insideBlockSet = setName == null || setName == Const.KEY_BLOCK_APPS
                    }
                    "string" -> {
                        val text = runCatching { parser.nextText() }.getOrNull()?.trim().orEmpty()
                        if (isValidPackageName(text)) {
                            if (insideBlockSet) result.add(text)
                            fallbackStrings.add(text)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "set") insideBlockSet = false
                }
            }
            event = parser.next()
        }
        return if (hasNamedSet) result else fallbackStrings
    }

    fun newParser(): XmlPullParser {
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false
            runCatching { setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        return factory.newPullParser()
    }

    private fun isValidPackageName(value: String): Boolean {
        if (value.isEmpty() || value.length > 255) return false
        if (value == "android" || value == "system") return false
        if (!value.contains('.')) return false
        for (c in value) {
            val ok = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_' || c == '.'
            if (!ok) return false
        }
        return true
    }

    private fun escapeXml(value: String): String = buildString(value.length) {
        value.forEach { c ->
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(c)
            }
        }
    }
}
