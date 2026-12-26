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

package app.hide.accessibility.utils

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import app.hide.accessibility.Const
import app.hide.accessibility.data.ConfigStore
import app.hide.accessibility.data.LogLevel
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 模块激活状态检测、框架目标进程核查与端到端非破坏式自检。
 */
object Activation {

    private const val TAG = "${Const.TAG}.Activation"

    enum class State { UNKNOWN, ACTIVE, INACTIVE }

    @Volatile
    private var service: XposedService? = null

    @Volatile
    private var observedAt = 0L

    @Volatile
    private var firstObserveAt = 0L

    /** 支持多个监听者（ModuleApp 与 MainActivity 不会互相覆盖回调） */
    private val listeners = CopyOnWriteArrayList<(XposedService?) -> Unit>()

    @Volatile
    private var registered = false

    private val hotReloadAttempted = AtomicBoolean(false)

    private const val CACHE_TRUST_MS = 30_000L
    private const val UNKNOWN_TIMEOUT_MS = 1_500L

    /**
     * 注册服务状态监听，立即以当前已知服务回调一次。
     * 返回取消监听的句柄，Activity 销毁时可移除以避免泄漏。
     */
    fun observe(onChange: (XposedService?) -> Unit): () -> Unit {
        listeners.add(onChange)
        ensureRegistered()
        service?.let { ConfigStore.bindService(it) }
        onChange(service)
        return { listeners.remove(onChange) }
    }

    private fun ensureRegistered() {
        if (registered) return
        synchronized(this) {
            if (registered) return
            registered = true
            firstObserveAt = SystemClock.elapsedRealtime()
            runCatching {
                XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                    override fun onServiceBind(svc: XposedService) {
                        markActive(svc)
                        listeners.forEach { cb -> runCatching { cb(svc) } }
                    }

                    override fun onServiceDied(svc: XposedService) {
                        Activation.service = null
                        observedAt = SystemClock.elapsedRealtime()
                        ConfigStore.bindService(null)
                        listeners.forEach { cb -> runCatching { cb(null) } }
                    }
                })
            }.onFailure {
                observedAt = SystemClock.elapsedRealtime()
                listeners.forEach { cb -> runCatching { cb(null) } }
            }
        }
    }

    private fun markActive(svc: XposedService) {
        service = svc
        observedAt = SystemClock.elapsedRealtime()
        ConfigStore.bindService(svc)
    }

    fun current(): XposedService? = service

    val state: State
        get() {
            if (service != null) return State.ACTIVE
            val now = SystemClock.elapsedRealtime()
            if (observedAt != 0L) {
                return if (now - observedAt < CACHE_TRUST_MS) State.INACTIVE else State.UNKNOWN
            }
            if (firstObserveAt == 0L) return State.UNKNOWN
            return if (now - firstObserveAt < UNKNOWN_TIMEOUT_MS) State.UNKNOWN else State.INACTIVE
        }

    /**
     * 判断当前连接的是否为 LSPosed / Vector 家族框架（含官方 LSPosed、JingMatrix 分支、LSPosed 2.x / Vector）。
     *
     * 在该家族的所有现代分支中，`ModuleDatabase` 里代表 `system_server`（「系统框架」）的作用域标识符均为 `"system"`，
     * 而 `"android"` 仅对应 `framework-res.apk`（不会注入 `system_server`）；
     * 其他部分实现 `libxposed` 规范的框架则可能使用 `"android"` 指代 `system_server`。
     */
    fun isLsposedFamily(service: XposedService): Boolean {
        val name = runCatching { service.frameworkName }.getOrDefault("")
        return name.contains("LSPosed", ignoreCase = true) ||
            name.contains("Vector", ignoreCase = true)
    }

    /**
     * 校验当前框架作用域是否已覆盖 `system_server`。
     *
     * - 若 [serverAlreadyLoaded] 为 `true`（探针已应答或 `runningTargets` 已命中 `system_server`），
     *   说明当前框架上的作用域已实测生效，直接判定通过，兼容任何分支自定义命名。
     * - 否则：在 LSPosed / Vector 家族上严格校验 `"system"`（防止只勾了 `"android"` 导致误判为已就绪但 `system_server` 永不注入）；
     *   在其他框架上同时认可 `"system"` 或 `"android"`。
     */
    fun hasSystemScope(
        service: XposedService,
        serverAlreadyLoaded: Boolean = false,
    ): Boolean = runCatching {
        if (serverAlreadyLoaded) return true
        val scopes = service.scope
        if (isLsposedFamily(service)) {
            scopes.contains("system")
        } else {
            scopes.any { it == "system" || it == "android" }
        }
    }.getOrDefault(serverAlreadyLoaded)

    enum class ScopeRequestOutcome {
        /** 已经具备所需系统作用域 */
        ALREADY_GRANTED,
        /** 用户在框架通知/弹窗中批准了作用域申请（需重启手机使 system_server 注入生效） */
        APPROVED,
        /** 当前框架版本/分支不支持自动申请系统框架作用域（例如早期 LSPosed 分支对 `"system"` 报 Package not found 或被用户禁止询问），需手动在管理器勾选 */
        NEEDS_MANUAL_IN_MANAGER,
        /** 用户拒绝或划掉了申请通知 */
        DENIED_OR_DISMISSED,
    }

    /**
     * 针对不同版本与分支的 LSPosed / libxposed 框架，自动申请 `system_server` 所需作用域。
     *
     * - 优先申请 `"system"`（适配 LSPosed 2.2+ / Vector / JingMatrix 等分支）；
     * - 若非 LSPosed 家族框架返回 `"not found"` / `"invalid"`（该实现以 `"android"` 表示系统框架），自动回退申请 `"android"`；
     * - 若旧版 LSPosed 分支因守护进程历史限制无法通过通知批准 `"system"`，回调 [ScopeRequestOutcome.NEEDS_MANUAL_IN_MANAGER] 由界面弹窗引导手动勾选。
     */
    fun requestSystemScope(
        service: XposedService,
        onPromptPosted: (() -> Unit)? = null,
        onResult: (ScopeRequestOutcome, String?) -> Unit,
    ) {
        if (hasSystemScope(service)) {
            onResult(ScopeRequestOutcome.ALREADY_GRANTED, null)
            return
        }
        val lsposedFamily = isLsposedFamily(service)
        val currentScopes = runCatching { service.scope.toSet() }.getOrDefault(emptySet())

        runCatching {
            service.requestScope(
                listOf("system"),
                object : XposedService.OnScopeEventListener {
                    override fun onScopeRequestApproved(approved: List<String>) {
                        if (approved.contains("system") || hasSystemScope(service)) {
                            onResult(ScopeRequestOutcome.APPROVED, null)
                        } else {
                            onResult(ScopeRequestOutcome.NEEDS_MANUAL_IN_MANAGER, "empty approval")
                        }
                    }

                    override fun onScopeRequestFailed(message: String) {
                        val msg = message.trim()
                        val pkgNotFound = msg.contains("not found", ignoreCase = true) ||
                            msg.contains("invalid", ignoreCase = true)
                        if (pkgNotFound && !lsposedFamily && !currentScopes.contains("android")) {
                            requestAndroidFallbackScope(service, onResult)
                            return
                        }
                        val manualNeeded = pkgNotFound ||
                            msg.contains("block", ignoreCase = true) ||
                            msg.contains("static scope", ignoreCase = true) ||
                            msg.contains("unsupported", ignoreCase = true)
                        onResult(
                            if (manualNeeded) ScopeRequestOutcome.NEEDS_MANUAL_IN_MANAGER
                            else ScopeRequestOutcome.DENIED_OR_DISMISSED,
                            msg.ifEmpty { null },
                        )
                    }
                },
            )
            onPromptPosted?.invoke()
        }.onFailure { err ->
            Log.w(TAG, "requestScope(system) threw: ${err.message}")
            onResult(ScopeRequestOutcome.NEEDS_MANUAL_IN_MANAGER, err.message)
        }
    }

    private fun requestAndroidFallbackScope(
        service: XposedService,
        onResult: (ScopeRequestOutcome, String?) -> Unit,
    ) {
        runCatching {
            service.requestScope(
                listOf("android"),
                object : XposedService.OnScopeEventListener {
                    override fun onScopeRequestApproved(approved: List<String>) {
                        if (approved.contains("android") || hasSystemScope(service)) {
                            onResult(ScopeRequestOutcome.APPROVED, null)
                        } else {
                            onResult(ScopeRequestOutcome.NEEDS_MANUAL_IN_MANAGER, "empty approval")
                        }
                    }

                    override fun onScopeRequestFailed(message: String) {
                        onResult(ScopeRequestOutcome.NEEDS_MANUAL_IN_MANAGER, message.ifBlank { null })
                    }
                },
            )
        }.onFailure { err ->
            onResult(ScopeRequestOutcome.NEEDS_MANUAL_IN_MANAGER, err.message)
        }
    }

    // ------------------------------------------------------------------ 框架侧 system_server 目标查询（API 102）

    data class SystemTargetInfo(
        val queried: Boolean,
        val found: Boolean,
        val pid: Int?,
        val processName: String?,
        val state: HookedTarget.State?,
        val loadedVersionCode: Long?,
        val rawTarget: HookedTarget?,
    )

    /**
     * 直接向框架守护进程询问当前已被本模块注入的运行进程列表（API 102 `getRunningTargets`）。
     *
     * 这一步能把两种完全不同的故障精准区分开：
     *  - `found == false`：框架本身就没有把本模块注入 `system_server`（未重启 / 安全模式 / 作用域未生效）；
     *  - `found == true` 但 `probe.answered == false`：模块确实已加载进 `system_server`，
     *    但 Settings 调用链路被第三方底层钩子（如 `HMA-OSS`）覆盖或拦截。
     */
    fun querySystemServerTarget(svc: XposedService? = service): SystemTargetInfo {
        if (svc == null) return SystemTargetInfo(false, false, null, null, null, null, null)
        return runCatching {
            if (svc.apiVersion < XposedService.API_102) {
                return SystemTargetInfo(false, false, null, null, null, null, null)
            }
            val targets = svc.runningTargets
            val match = targets.firstOrNull { t ->
                t.processName == "system" ||
                    t.processName == "system_server" ||
                    (t.uid == 1000 && t.processName == "android")
            }
            if (match == null) {
                SystemTargetInfo(true, false, null, null, null, null, null)
            } else {
                SystemTargetInfo(
                    queried = true,
                    found = true,
                    pid = match.pid,
                    processName = match.processName,
                    state = match.state,
                    loadedVersionCode = match.loadedVersionCode,
                    rawTarget = match,
                )
            }
        }.onFailure {
            Log.w(TAG, "getRunningTargets failed: ${it.message}")
        }.getOrDefault(SystemTargetInfo(false, false, null, null, null, null, null))
    }

    /**
     * 当框架报告 `system_server` 中的模块处于 `STALE`（覆盖更新 APK 后尚未重载）时，
     * 主动尝试一次 API 102 热重载，成功后用户无需整机重启即可生效。
     */
    fun tryHotReloadIfStale(svc: XposedService? = service, onComplete: ((Boolean) -> Unit)? = null) {
        val activeSvc = svc ?: return
        val info = querySystemServerTarget(activeSvc)
        val target = info.rawTarget ?: return
        if (info.state != HookedTarget.State.STALE) return
        if (!hotReloadAttempted.compareAndSet(false, true)) return

        runCatching {
            activeSvc.hotReloadModule(target, null) { _, result ->
                val ok = result.status() == io.github.libxposed.service.HotReloadResult.Status.SUCCEEDED
                Log.i(TAG, "system_server hot reload result: ${result.status()} (${result.message() ?: "ok"})")
                onComplete?.invoke(ok)
            }
        }.onFailure {
            Log.w(TAG, "hotReloadModule failed: ${it.message}")
            onComplete?.invoke(false)
        }
    }

    /** 读取当前模块 APK 最近一次安装或覆盖更新的墙钟时间戳（毫秒） */
    fun apkLastUpdateTimeMs(context: Context): Long = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L)).lastUpdateTime
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0).lastUpdateTime
        }
    }.getOrDefault(0L)

    /** 模块 APK 是否在本次开机之后安装或更新过 */
    fun installedAfterBoot(context: Context): Boolean {
        val installedAt = apkLastUpdateTimeMs(context)
        if (installedAt <= 0L) return false
        val bootedAt = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        return installedAt > bootedAt
    }

    // ------------------------------------------------------------------ 进程内缓存刷新

    /**
     * 获取一份状态位已重新向 `system_server` 同步的 [AccessibilityManager]。
     */
    fun freshAccessibilityManager(context: Context): AccessibilityManager? {
        val existing = runCatching { context.getSystemService(AccessibilityManager::class.java) }.getOrNull()
        if (existing != null && clearServiceField(existing)) {
            runCatching { existing.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK) }
            return existing
        }
        return newAccessibilityManager(context)
    }

    private fun clearServiceField(am: AccessibilityManager): Boolean = runCatching {
        val field = AccessibilityManager::class.java.declaredFields
            .firstOrNull { it.type.name == "android.view.accessibility.IAccessibilityManager" }
            ?: return false
        field.isAccessible = true
        field.set(am, null)
        field.get(am) == null
    }.getOrDefault(false)

    @android.annotation.SuppressLint("PrivateApi")
    private fun newAccessibilityManager(context: Context): AccessibilityManager? = runCatching {
        val ctor = AccessibilityManager::class.java.getDeclaredConstructor(
            Context::class.java,
            Class.forName("android.view.accessibility.IAccessibilityManager"),
            Int::class.javaPrimitiveType,
        )
        ctor.isAccessible = true
        ctor.newInstance(context, null, Process.myUid() / PER_USER_RANGE) as AccessibilityManager
    }.onFailure { Log.w(TAG, "could not rebuild AccessibilityManager: ${it.message}") }
        .getOrNull()

    // ------------------------------------------------------------------ 直连读数（兼容 API 27~37+）

    /**
     * 直连 SETTINGS ContentProvider 执行 `call`。
     *
     * 兼容性注意：`ContentResolver.call(String authority, ...)` 自 API 29（Android 10）才引入；
     * 本模块 `minSdk = 27`，在 Android 8.1 / 9 上必须回退到 API 11 起就存在的
     * `ContentResolver.call(Uri, ...)`，否则会抛 `NoSuchMethodError` 并被静默吞掉导致探针永远无响应。
     */
    private fun callSettingsProvider(context: Context, method: String, arg: String?): Bundle? {
        val cr = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val res = runCatching { cr.call(SETTINGS_AUTHORITY, method, arg, null) }.getOrNull()
            if (res != null) return res
        }
        return runCatching { cr.call(Settings.Secure.CONTENT_URI, method, arg, null) }.getOrNull()
    }

    /** 直连 SETTINGS 提供者读一条 secure 设置，绕过应用进程内的 `NameValueCache` */
    fun readSecureDirect(context: Context, key: String): String? {
        val directBundle = callSettingsProvider(context, CALL_METHOD_GET_SECURE, key)
        if (directBundle != null && directBundle.containsKey(VALUE_KEY)) {
            return directBundle.getString(VALUE_KEY)
        }
        return runCatching { Settings.Secure.getString(context.contentResolver, key) }.getOrNull()
    }

    /** `Settings.Secure` 通道当前是否可见无障碍已开启 */
    fun accessibilityVisible(context: Context): Boolean {
        val enabled = readSecureDirect(context, Settings.Secure.ACCESSIBILITY_ENABLED)
        val services = readSecureDirect(context, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        return enabled == "1" || !services.isNullOrEmpty()
    }

    /** `AccessibilityManager` 通道当前是否可见无障碍已开启 */
    fun accessibilityManagerVisible(context: Context): Boolean {
        val am = freshAccessibilityManager(context) ?: return false
        val list = runCatching {
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        }.getOrDefault(emptyList())
        return am.isEnabled || list.isNotEmpty()
    }

    /** 向 `system_server` 侧钩子发送一次探针查询（兼容新版与升级重启前的旧版探针键） */
    fun probeSystemSide(context: Context): String? =
        callSettingsProvider(context, CALL_METHOD_GET_SECURE, Const.PROBE_KEY)?.getString(VALUE_KEY)
            ?: callSettingsProvider(context, CALL_METHOD_GET_SECURE, LEGACY_PROBE_KEY)?.getString(VALUE_KEY)

    data class ProbeReport(
        val answered: Boolean,
        val raw: String?,
        val hook: String?,
        /** 探针在哪一层被认领：`Transport`（正常）或 `SettingsProvider`（说明 Transport 层被其他钩子覆盖） */
        val probeVia: String?,
        /** `system_server` 内正在运行的模块 versionCode */
        val versionCode: Int?,
        /** `system_server` 内正在运行的模块 versionName */
        val versionName: String?,
        /** `system_server` 内当前模块代码挂载完成的墙钟时间戳（毫秒） */
        val loadedAtMs: Long?,
        val pid: Int?,
        val blockedCount: Int?,
        val blockedSelf: Boolean,
        val queries: Long?,
        val hits: Long?,
        val logLevel: String?,
        val resolver: String?,
        val resolverError: String?,
    ) {
        val hookHealthy: Boolean
            get() {
                val text = hook ?: return false
                return text.isNotBlank() &&
                    !text.contains("MISSING") &&
                    !text.contains("FAILED") &&
                    !text.contains("not found") &&
                    !text.contains("not installed")
            }

        /**
         * `ContentProvider$Transport` 已安装钩子，但探针却落到了下一层 `SettingsProvider` 才被截获：
         * 直接证明 `Transport`（以及很可能连同 `AMS`）的方法入口被 `HMA-OSS` 等 Zygisk ART 钩子后发覆盖了。
         */
        val transportOverridden: Boolean
            get() = answered && probeVia == "SettingsProvider"

        val addClientStatus: String? get() = hookStatus("addClient")
        val serviceListStatus: String? get() = hookStatus("getEnabledAccessibilityServiceList")
        val transportStatus: String? get() = hookStatus("Transport")
        val settingsProviderStatus: String? get() = hookStatus("SettingsProvider")

        private fun hookStatus(name: String): String? {
            val text = hook ?: return null
            val pattern = if (name == "Transport" || name == "SettingsProvider") {
                Regex(Regex.escape(name) + ":\\s*([^;]+)")
            } else {
                Regex(Regex.escape(name) + ":\\s*([^,;]+)")
            }
            return pattern.find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    fun probeReport(context: Context): ProbeReport {
        val raw = probeSystemSide(context)
        if (raw.isNullOrBlank()) {
            return ProbeReport(
                answered = false,
                raw = raw,
                hook = null,
                probeVia = null,
                versionCode = null,
                versionName = null,
                loadedAtMs = null,
                pid = null,
                blockedCount = null,
                blockedSelf = false,
                queries = null,
                hits = null,
                logLevel = null,
                resolver = null,
                resolverError = null,
            )
        }
        val fields = raw.lineSequence()
            .mapNotNull { line ->
                val separator = line.indexOf('=')
                if (separator <= 0) null
                else line.substring(0, separator).trim() to line.substring(separator + 1).trim()
            }
            .toMap()
        // 兼容新版 blockedCount 字段与旧版（v1.0.2）逗号分隔的 blocked 字段
        val count = fields["blockedCount"]?.toIntOrNull()
            ?: fields["blocked"]?.let { text -> text.split(',').count { it.isNotBlank() } }
        return ProbeReport(
            answered = true,
            raw = raw,
            hook = fields["hook"],
            probeVia = fields["probeVia"],
            versionCode = fields["versionCode"]?.toIntOrNull(),
            versionName = fields["versionName"]?.takeIf { it.isNotBlank() },
            loadedAtMs = fields["loadedAt"]?.toLongOrNull()?.takeIf { it > 0L },
            pid = fields["pid"]?.toIntOrNull(),
            blockedCount = count,
            blockedSelf = fields["blockedSelf"] == "1",
            queries = fields["queries"]?.toLongOrNull(),
            hits = fields["hits"]?.toLongOrNull(),
            logLevel = fields["logLevel"],
            resolver = fields["resolver"],
            resolverError = fields["resolverError"],
        )
    }

    // ------------------------------------------------------------------ 端到端非破坏式自检

    enum class SelfCheckVerdict {
        /** 设备当前未开启无障碍，或配置通道未就绪，无法实测对比 */
        INCONCLUSIVE,
        /** `AccessibilityManager` 与 `Settings.Secure` 两条通道均已验证成功隐藏 */
        EFFECTIVE,
        /** `Settings.Secure` 已隐藏，但 `AccessibilityManager` 仍可读到开启（常见于 AMS 钩子被 HMA-OSS 覆盖） */
        PARTIAL_AMS_EXPOSED,
        /** `AccessibilityManager` 已隐藏，但 `Settings.Secure` 仍可读到开启 */
        PARTIAL_SETTINGS_EXPOSED,
        /** 两条通道均未生效 */
        NOT_EFFECTIVE,
    }

    /**
     * 非破坏式端到端自检：同时实测 `Settings.Secure` 与 `AccessibilityManager` 两条拦截通道。
     *
     * 全程仅通过 [ConfigStore.beginSelfCheckWindow] 设置一个数秒后自动过期的临时时间戳，
     * **绝不触碰用户的隐藏应用列表**，并通过 [probeSystemSide] 驱动 `system_server` 同步重读，
     * 正常情况下在数十毫秒内即可完成。
     */
    fun runSelfCheck(context: Context): SelfCheckVerdict = runCatching {
        val pkg = context.packageName
        val verbose = ConfigStore.readLogLevel(context).code >= LogLevel.INFO.code
        val probe = probeReport(context)
        if (verbose) Log.i(TAG, "self-check: probe answered=${probe.answered} via=${probe.probeVia ?: "-"}")

        val secureBefore = accessibilityVisible(context)
        val amBefore = accessibilityManagerVisible(context)
        if (!secureBefore && !amBefore) {
            if (verbose) Log.i(TAG, "self-check: accessibility reads as off on both channels; inconclusive")
            return SelfCheckVerdict.INCONCLUSIVE
        }

        val userList = ConfigStore.read(context)
        if (userList.contains(pkg)) {
            val verdict = classifyExposure(secureHidden = !secureBefore, amHidden = !amBefore)
            if (verbose) Log.i(TAG, "self-check: $pkg already in hidden list, verdict=$verdict")
            return verdict
        }

        if (!ConfigStore.hasChannel) {
            if (verbose) Log.i(TAG, "self-check: framework channel unavailable")
            return SelfCheckVerdict.INCONCLUSIVE
        }

        if (!ConfigStore.beginSelfCheckWindow(SELF_CHECK_WINDOW_MS)) {
            if (verbose) Log.i(TAG, "self-check: beginSelfCheckWindow failed")
            return SelfCheckVerdict.INCONCLUSIVE
        }

        var secureHidden = !secureBefore
        var amHidden = !amBefore
        try {
            // 主动催促 system_server 立即同步刚写入的自检窗口，省去等待异步通知的延迟
            probeSystemSide(context)

            val deadline = SystemClock.elapsedRealtime() + PROBE_TIMEOUT_MS
            while (true) {
                if (!secureHidden) secureHidden = !accessibilityVisible(context)
                if (!amHidden) amHidden = !accessibilityManagerVisible(context)
                if (secureHidden && amHidden) break
                if (SystemClock.elapsedRealtime() >= deadline) break
                if (Thread.currentThread().isInterrupted) break
                runCatching { Thread.sleep(PROBE_POLL_MS) }
            }
        } finally {
            ConfigStore.endSelfCheckWindow()
            // 立即让 system_server 刷新清除自检窗口，使随后的主界面状态展示立刻回到真实基线
            probeSystemSide(context)
        }

        val verdict = classifyExposure(secureHidden = secureHidden, amHidden = amHidden)
        if (verbose) Log.i(TAG, "self-check finished: secureHidden=$secureHidden amHidden=$amHidden -> $verdict")
        verdict
    }.onFailure {
        if (ConfigStore.readLogLevel(context).code >= LogLevel.ERROR.code) {
            Log.e(TAG, "self-check threw", it)
        }
    }.getOrDefault(SelfCheckVerdict.INCONCLUSIVE)

    private fun classifyExposure(secureHidden: Boolean, amHidden: Boolean): SelfCheckVerdict = when {
        secureHidden && amHidden -> SelfCheckVerdict.EFFECTIVE
        secureHidden && !amHidden -> SelfCheckVerdict.PARTIAL_AMS_EXPOSED
        !secureHidden && amHidden -> SelfCheckVerdict.PARTIAL_SETTINGS_EXPOSED
        else -> SelfCheckVerdict.NOT_EFFECTIVE
    }

    private const val SETTINGS_AUTHORITY = "settings"
    private const val CALL_METHOD_GET_SECURE = "GET_secure"
    private const val VALUE_KEY = "value"
    private const val LEGACY_PROBE_KEY = "_hide_accessibility_probe"
    private const val SELF_CHECK_WINDOW_MS = 4_000L
    private const val PROBE_TIMEOUT_MS = 1_500L
    private const val PROBE_POLL_MS = 80L
    private const val PER_USER_RANGE = 100_000
}
