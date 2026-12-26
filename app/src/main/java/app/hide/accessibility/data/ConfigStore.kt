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
import android.util.Log
import app.hide.accessibility.Const
import app.hide.accessibility.hook.ModuleLog
import io.github.libxposed.service.XposedService
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.util.Collections

/**
 * 隐藏列表的**唯一**跨进程存储通道。
 *
 * ## 核心一致性与并发设计
 *  1. **强引用持有 `OnSharedPreferenceChangeListener`**：
 *     `libxposed` 的 `RemotePreferences` 内部使用 `WeakHashMap` 保存监听器。若直接传入匿名 lambda，
 *     下一次 GC 就会把监听器回收，导致后续配置变更通知永远丢失。必须用对象字段强引用持有。
 *  2. **不可变快照原子替换（`@Volatile blockedSet`）**：
 *     读路径（高频 Binder 拦截）只做一次 `@Volatile` 引用读取 + `HashSet.contains`（无锁 O(1)）。
 *     严禁在原集合上做 `clear() + addAll()`，否则并发线程会在重读瞬间读到空集而放行目标应用的 `addClient`，
 *     导致目标应用把“无障碍已开启”永久缓存在自身进程内。
 *  3. **非破坏式自检窗口（[Const.KEY_SELF_CHECK_UNTIL]）**：
 *     自检期间不再篡改用户的 [Const.KEY_BLOCK_APPS] 列表，彻底消除自检中断或并发操作覆盖用户配置的风险。
 */
object ConfigStore {

    /** 框架服务的 remote preferences（App 侧，只有拿到服务后才可用） */
    @Volatile
    private var remotePrefs: SharedPreferences? = null

    /** 通道状态，用于界面提示与 logcat 诊断 */
    @Volatile
    var channelState: String = "未初始化"
        private set

    @Volatile
    private var recoveryAttempted = false

    /**
     * 绑定框架服务（App 侧在拿到 `XposedService` 后调用）。
     */
    fun bindService(service: XposedService?): Boolean {
        if (service == null) {
            remotePrefs = null
            channelState = "框架服务未绑定 → 无法读写配置"
            return false
        }
        val ok = runCatching {
            remotePrefs = service.getRemotePreferences(Const.CONFIG_PREFS_NAME)
            channelState = "remote preferences(${Const.CONFIG_PREFS_NAME})"
            true
        }.onFailure {
            remotePrefs = null
            channelState = "取 remote preferences 失败: ${it.message}"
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

    /** 取 remote preferences 的动作（hook 进程侧由框架注入） */
    @Volatile
    private var remoteProvider: (() -> SharedPreferences)? = null

    /** system_server 侧当前持有的 SharedPreferences 实例 */
    @Volatile
    private var remote: SharedPreferences? = null

    /**
     * 必须作为字段强引用持有，防止被 `RemotePreferences` 内部的 `WeakHashMap` 在 GC 时回收。
     */
    private val remoteChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == null || key == Const.KEY_BLOCK_APPS || key == Const.KEY_SELF_CHECK_UNTIL) {
            synchronized(reloadLock) {
                reloadLocked(freshRemote() ?: prefs, reason = "listener")
            }
        }
    }

    /**
     * 被 hook 进程侧登记句柄（`system_server` 由框架注入）。
     */
    fun listen(provider: () -> SharedPreferences): Boolean {
        remoteProvider = provider
        val prefs = runCatching { provider() }
            .onFailure { ModuleLog.e(Const.TAG, "getRemotePreferences failed", it) }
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
                ModuleLog.w(Const.TAG, "listener registration failed: ${it.message}")
            }
        }
        return true
    }

    /**
     * API 102 热重载前清理旧代数监听器引用，确保旧模块 ClassLoader 可被虚拟机回收。
     */
    fun shutdownForHotReload() {
        synchronized(reloadLock) {
            runCatching { remote?.unregisterOnSharedPreferenceChangeListener(remoteChangeListener) }
            remote = null
            remoteProvider = null
        }
    }

    // ------------------------------------------------------------------ App 侧读写

    val hasChannel: Boolean get() = remotePrefs != null

    @Volatile
    private var appFallback: SharedPreferences? = null

    fun attachApp(context: Context) {
        appFallback = context.getSharedPreferences(Const.LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
    }

    /** App 侧读取当前隐藏列表；未配置时返回空集 */
    fun read(context: Context): Set<String> {
        val src = remotePrefs ?: appFallback
            ?: context.getSharedPreferences(Const.LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        return runCatching { src.getStringSet(Const.KEY_BLOCK_APPS, null) }
            .getOrNull()
            ?.let { HashSet(it) }
            ?: emptySet()
    }

    /**
     * App 侧写入隐藏列表。返回是否真正写入了框架通道。
     */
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
                // 同步备份一份到本地，防止极端情况下重装框架后丢失列表
                runCatching { appFallback?.edit()?.putStringSet(Const.KEY_BLOCK_APPS, snapshot)?.apply() }
                return true
            }
        }
        runCatching { appFallback?.edit()?.putStringSet(Const.KEY_BLOCK_APPS, snapshot)?.apply() }
        return false
    }

    // ------------------------------------------------------------------ system_server 侧无锁快照判定

    /** 不可变集合引用，写时整体替换，读路径完全无锁且不存在半空中间态 */
    @Volatile
    private var blockedSet: Set<String> = emptySet()

    /** 非破坏式自检窗口截止时间（elapsedRealtime ms） */
    @Volatile
    private var selfCheckUntilElapsed: Long = 0L

    /**
     * 兜底重读周期。
     *
     * 有了强引用监听器 + 自检探针主动 `forceReload()`，正常情况下变更即时送达；
     * 这里保留 2.5s 低频兜底，既能覆盖个别框架实现漏发通知的情况，又避免在高频 Binder 路径上频繁重读与刷日志。
     */
    private const val RELOAD_TTL_MS = 2_500L

    /** 自检临时窗口最大合法时长，防止异常时钟值导致模块自身常驻隐藏 */
    private const val MAX_SELF_CHECK_WINDOW_MS = 10_000L

    @Volatile
    private var loadedAt = 0L

    private val reloadLock = Any()

    /** system_server 侧当前生效的用户隐藏列表快照（不含临时自检标记） */
    fun blockedSnapshot(): Set<String> = currentBlockedSet()

    /** system_server 侧当前生效的隐藏列表大小 */
    fun blockedCount(): Int = currentBlockedSet().size

    /**
     * 判断包名是否需要隐藏无障碍状态。
     */
    fun isBlocked(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false
        val current = currentBlockedSet()
        if (current.contains(packageName)) return true
        if (packageName == Const.MODULE_PACKAGE && isSelfCheckWindowActive()) return true
        return false
    }

    /** 当前是否处于针对模块自身的临时自检窗口内 */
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

    /**
     * 强制立即从框架重读一次配置（由模块 App 访问探针时顺带触发，确保勾选/自检零延迟同步）。
     */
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

        val listChanged = nextSet != blockedSet
        blockedSet = nextSet
        selfCheckUntilElapsed = nextUntil
        loadedAt = SystemClock.elapsedRealtime()

        // 仅在初始化或列表内容实际发生变化时记录日志，杜绝周期性刷屏冲掉关键诊断日志
        if (reason == "init" || listChanged) {
            ModuleLog.i(Const.TAG, "block list updated ($reason): ${nextSet.size} package(s)")
        }
    }

    // ------------------------------------------------------------------ 非破坏式自检支持

    /**
     * 开启针对模块自身的临时自检窗口，绝不修改 [Const.KEY_BLOCK_APPS]。
     */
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

    /** 立即关闭自检临时窗口 */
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

    // 兼容旧版（v1.0.2）遗留的自检备份键，升级后首次启动自动恢复并清理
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
