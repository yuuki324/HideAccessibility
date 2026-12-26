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

package app.hide.accessibility.hook

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ContentProvider
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import app.hide.accessibility.BuildConfig
import app.hide.accessibility.Const
import app.hide.accessibility.data.ConfigStore
import app.hide.accessibility.data.LogLevel
import app.hide.accessibility.utils.PackageNames
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * `system_server` 进程内的核心拦截器。
 *
 * ## 拦截架构（全版本兼容 + 双层防覆盖 + 零分配快速放行）
 *
 *  1. **`AccessibilityManagerService#addClient`**：
 *     按实际返回类型动态返回零值（Android 8.1~11 返回 `int 0`，Android 12+ 返回 `long 0L`），
 *     不硬编码参数个数，兼容各版本 AOSP 与 OEM 扩展签名。
 *  2. **`AccessibilityManagerService#getEnabledAccessibilityServiceList`**：
 *     按实际返回类型返回空 `List` 或空 `ParceledListSlice`。
 *  3. **`ContentProvider$Transport`（`call` + `query`）与 `SettingsProvider`（`call` + `query`）双层联动**：
 *     - 预计算各重载的参数位置，热路径使用 `chain.getArg(idx)` O(1) 读取，**非目标请求零堆内存分配**；
 *     - 完整兼容 Android 8.1~17+ 全部 `Transport#call` 签名（4 参无 authority、5 参带 callingPkg、
 *       6 参带 attributionTag、5 参带 AttributionSource）；
 *     - 同时覆盖 `GET_secure`、`LIST_secure` 与 `ContentResolver.query(content://settings/secure...)`，
 *       堵死安全检测 SDK 通过 `Cursor` 查询绕过 `GET_secure` 的路径；
 *     - 通过 `ThreadLocal` 去重标志联动 `SettingsProvider` 直连钩子：正常情况下 `SettingsProvider` 层零开销直通；
 *       一旦 `ContentProvider$Transport` 被 `HMA-OSS` 等 Zygisk 底层钩子覆盖，`SettingsProvider` 层自动接管拦截并向界面上报冲突。
 *
 * ## 异常隔离原则
 *  - 原方法（`chain.proceed()`）自身抛出的业务异常（如 `SettingsProvider` 的 `SecurityException`）原样透传，
 *    绝不误记为模块故障，也绝不二次调用 `chain.proceed()`；
 *  - 模块自身逻辑若发生异常，限流记录堆栈后安全回退到原方法或原返回值，绝不危及 `system_server`。
 */
class FrameworkHooks(
    private val module: XposedModule,
    private val classLoader: ClassLoader,
) {

    private val tag = "${Const.TAG}.Hooks"

    /** 模块自身在框架侧登记的 appId（不依赖 PackageManager 即可校验自检探针身份） */
    private val moduleAppId: Int = runCatching {
        val uid = module.moduleApplicationInfo.uid
        if (uid > 0) uid % PER_USER_RANGE else -1
    }.getOrDefault(-1)

    /** GET_secure 的探测日志只打前 3 条，避免刷屏 */
    private val probeBudget = AtomicInteger(3)

    @Volatile
    private var amsNote = "not installed"

    @Volatile
    private var transportNote = "not installed"

    @Volatile
    private var settingsProviderNote = "pending"

    @Volatile
    private var settingsProviderHooked = false

    /** 防止 Transport 层与 SettingsProvider 层重复拦截同一笔请求 */
    private val inTransportCall = ThreadLocal<Boolean>()
    private val inTransportQuery = ThreadLocal<Boolean>()

    /** 防止 SettingsProvider 内部 query 重载互相委托时重复包装 Cursor */
    private val inProviderQuery = ThreadLocal<Boolean>()

    /** 标记原方法自身抛出的异常，与模块 hook 异常严格区分（关闭堆栈填充以保持零额外开销） */
    private class OriginalMethodThrowable(val causeThrowable: Throwable) :
        Throwable(null, causeThrowable, false, false)

    /** 安装 system_server 基础钩子（AMS + ContentProvider$Transport） */
    fun install(): String {
        amsNote = hookAccessibilityManagerService()
        transportNote = hookContentProviderTransport()
        return currentHookSummary(multiline = true)
    }

    /**
     * 在 `com.android.providers.settings` 加载进 `system_server` 时加装 `SettingsProvider` 直连钩子。
     *
     * 幂等：重复调用不会重复挂钩。
     */
    @Synchronized
    fun installSettingsProvider(providerClassLoader: ClassLoader): String {
        if (settingsProviderHooked) return settingsProviderNote
        val clazz = findClass("com.android.providers.settings.SettingsProvider", providerClassLoader)
        if (clazz == null) {
            settingsProviderNote = "SettingsProvider: class not found"
            ModuleLog.w(tag) { "SettingsProvider class not found in $providerClassLoader" }
            return settingsProviderNote
        }

        val hooked = mutableListOf<String>()

        // call(String method, String arg, Bundle extras) 或 call(String authority, String method, String arg, Bundle extras)
        clazz.declaredMethods
            .filter { it.name == "call" && it.returnType == Bundle::class.java }
            .forEach { method ->
                val spec = resolveProviderCallSpec(method) ?: return@forEach
                if (hookAround(method) { chain ->
                        if (inTransportCall.get() == java.lang.Boolean.TRUE) {
                            proceedOriginal(chain)
                        } else {
                            handleSettingsCall(chain, spec, outerProviderField = null, via = "SettingsProvider")
                        }
                    }
                ) {
                    hooked += signatureOf(method)
                }
            }

        // query(...) -> Cursor
        clazz.declaredMethods
            .filter { it.name == "query" && Cursor::class.java.isAssignableFrom(it.returnType) }
            .forEach { method ->
                val spec = resolveQuerySpec(method) ?: return@forEach
                if (hookAround(method) { chain ->
                        if (inTransportQuery.get() == java.lang.Boolean.TRUE ||
                            inProviderQuery.get() == java.lang.Boolean.TRUE
                        ) {
                            proceedOriginal(chain)
                        } else {
                            inProviderQuery.set(java.lang.Boolean.TRUE)
                            try {
                                handleSettingsQuery(chain, spec, via = "SettingsProvider")
                            } finally {
                                inProviderQuery.set(java.lang.Boolean.FALSE)
                            }
                        }
                    }
                ) {
                    hooked += signatureOf(method)
                }
            }

        settingsProviderHooked = hooked.isNotEmpty()
        settingsProviderNote = if (hooked.isEmpty()) {
            "SettingsProvider: hook failed"
        } else {
            "SettingsProvider: " + hooked.joinToString(",")
        }
        ModuleLog.i(tag) { "SettingsProvider hooks -> $settingsProviderNote" }
        return settingsProviderNote
    }

    private fun currentHookSummary(multiline: Boolean): String {
        val sep = if (multiline) "\n" else ";"
        return "accessibility=$amsNote${sep}transport=$transportNote${sep}settingsProvider=$settingsProviderNote"
    }

    // ------------------------------------------------------------ AccessibilityManagerService

    private fun hookAccessibilityManagerService(): String {
        val clazz = findClass("com.android.server.accessibility.AccessibilityManagerService", classLoader)
        if (clazz == null) {
            ModuleLog.e(tag, "AccessibilityManagerService not found; AMS hooks NOT installed")
            return "AMS: class not found"
        }

        val results = mutableListOf<String>()

        // 1. addClient: 不硬编码参数个数，按实际 returnType 返回 0（API <=30 为 int）或 0L（API 31+ 为 long）
        val addClientMethods = clazz.declaredMethods.filter { method ->
            method.name == "addClient" &&
                method.parameterTypes.any { it.name == "android.view.accessibility.IAccessibilityManagerClient" }
        }
        if (addClientMethods.isEmpty()) {
            ModuleLog.e(
                tag,
                "addClient not found in ${clazz.name}; candidates: " +
                    clazz.declaredMethods.filter { it.name.contains("Client", ignoreCase = true) }
                        .joinToString { signatureOf(it) },
            )
            results += "addClient:MISSING"
        } else {
            var okCount = 0
            for (method in addClientMethods) {
                val zeroResult = zeroValueFor(method.returnType)
                if (hookAround(method) { chain ->
                        val caller = CallerGuard.blockedCallerOrNull()
                        if (caller != null) {
                            Diagnostics.reportHit(caller, "addClient")
                            zeroResult
                        } else {
                            proceedOriginal(chain)
                        }
                    }
                ) {
                    okCount++
                }
            }
            results += if (okCount > 0) "addClient:ok" else "addClient:FAILED"
        }

        // 2. getEnabledAccessibilityServiceList: 兼容 List 与 ParceledListSlice 返回类型
        val serviceListMethods = clazz.declaredMethods.filter { it.name == "getEnabledAccessibilityServiceList" }
        if (serviceListMethods.isEmpty()) {
            ModuleLog.e(tag, "getEnabledAccessibilityServiceList not found in ${clazz.name}")
            results += "getEnabledAccessibilityServiceList:MISSING"
        } else {
            var okCount = 0
            for (method in serviceListMethods) {
                val returnType = method.returnType
                if (hookAround(method) { chain ->
                        val caller = CallerGuard.blockedCallerOrNull()
                        if (caller != null) {
                            Diagnostics.reportHit(caller, "getEnabledAccessibilityServiceList")
                            emptyServiceListFor(returnType)
                        } else {
                            proceedOriginal(chain)
                        }
                    }
                ) {
                    okCount++
                }
            }
            results += if (okCount > 0) "getEnabledAccessibilityServiceList:ok" else "getEnabledAccessibilityServiceList:FAILED"
        }

        // 3. getInstalledAccessibilityServiceList: 针对通过 <queries> 枚举无障碍服务的风控/反作弊检测，
        //    对受限调用方仅保留系统预装无障碍服务（如 TalkBack），剔除全部用户安装的第三方无障碍工具，
        //    既隐藏第三方辅助工具，又避免返回完全空列表触发「ROM 异常」特征检测。
        val installedListMethods = clazz.declaredMethods.filter { it.name == "getInstalledAccessibilityServiceList" }
        if (installedListMethods.isNotEmpty()) {
            var okCount = 0
            for (method in installedListMethods) {
                val returnType = method.returnType
                if (hookAround(method) { chain ->
                        val orig = proceedOriginal(chain)
                        val caller = CallerGuard.blockedCallerOrNull() ?: return@hookAround orig
                        filterSystemOnlyServices(orig, returnType, caller)
                    }
                ) {
                    okCount++
                }
            }
            if (okCount > 0) results += "installedList:ok"
        }

        // 4. getAccessibilityShortcutTargets (Android 11+): 防止直接调 IAccessibilityManager 读取音量键/悬浮钮绑定的无障碍组件名
        clazz.declaredMethods
            .filter { it.name == "getAccessibilityShortcutTargets" && List::class.java.isAssignableFrom(it.returnType) }
            .forEach { method ->
                hookAround(method) { chain ->
                    val caller = CallerGuard.blockedCallerOrNull()
                    if (caller != null) {
                        Diagnostics.reportHit(caller, "getAccessibilityShortcutTargets")
                        Collections.emptyList<String>()
                    } else {
                        proceedOriginal(chain)
                    }
                }
            }

        // 5. getWindowToken / isAudioDescriptionByDefaultEnabled: 消除底层 Binder 直连探测无障碍活跃态的侧信道
        clazz.declaredMethods
            .filter { it.name == "getWindowToken" && !it.returnType.isPrimitive }
            .forEach { method ->
                hookAround(method) { chain ->
                    if (CallerGuard.blockedCallerOrNull() != null) null else proceedOriginal(chain)
                }
            }
        clazz.declaredMethods
            .filter { it.name == "isAudioDescriptionByDefaultEnabled" && it.returnType == java.lang.Boolean.TYPE }
            .forEach { method ->
                hookAround(method) { chain ->
                    if (CallerGuard.blockedCallerOrNull() != null) false else proceedOriginal(chain)
                }
            }

        return results.joinToString(",")
    }

    // ------------------------------------------------------------ ContentProvider$Transport

    private fun hookContentProviderTransport(): String {
        val clazz = findClass("android.content.ContentProvider\$Transport", classLoader)
            ?: findClass("android.content.ContentProvider\$Transport", null)
        if (clazz == null) {
            ModuleLog.e(tag, "ContentProvider\$Transport not found; Transport hooks NOT installed")
            return "Transport: class not found"
        }

        val outerProviderField: Field? = runCatching {
            clazz.declaredFields
                .firstOrNull { ContentProvider::class.java.isAssignableFrom(it.type) }
                ?.apply { isAccessible = true }
        }.getOrNull()

        val hooked = mutableListOf<String>()

        // 1. Transport#call
        val callCandidates = clazz.declaredMethods.filter { it.name == "call" && it.returnType == Bundle::class.java }
        if (callCandidates.isEmpty()) {
            ModuleLog.e(tag, "ContentProvider\$Transport#call not found")
        } else {
            ModuleLog.i(tag) { "Transport#call candidates: " + callCandidates.joinToString { signatureOf(it) } }
            for (method in callCandidates) {
                val spec = resolveTransportCallSpec(method) ?: continue
                if (hookAround(method) { chain ->
                        inTransportCall.set(java.lang.Boolean.TRUE)
                        try {
                            handleSettingsCall(chain, spec, outerProviderField, via = "Transport")
                        } finally {
                            inTransportCall.set(java.lang.Boolean.FALSE)
                        }
                    }
                ) {
                    hooked += signatureOf(method)
                }
            }
        }

        // 2. Transport#query（拦截通过 ContentResolver.query 直接读 settings/secure 表的检测手段）
        val queryCandidates = clazz.declaredMethods.filter {
            it.name == "query" && Cursor::class.java.isAssignableFrom(it.returnType)
        }
        for (method in queryCandidates) {
            val spec = resolveQuerySpec(method) ?: continue
            if (hookAround(method) { chain ->
                    inTransportQuery.set(java.lang.Boolean.TRUE)
                    try {
                        handleSettingsQuery(chain, spec, via = "Transport")
                    } finally {
                        inTransportQuery.set(java.lang.Boolean.FALSE)
                    }
                }
            ) {
                hooked += signatureOf(method)
            }
        }

        return if (hooked.isEmpty()) "Transport: hook failed" else "Transport: " + hooked.joinToString(",")
    }

    // ------------------------------------------------------------ Settings call / query 核心拦截实现

    /**
     * 预计算的 `call` 参数索引。
     *
     * - [authorityIdx] >= 0 时直接比较该位置参数是否为 `"settings"`；
     *   < 0 表示该签名不含 authority（例如 API 27~28 的 `Transport#call(callingPkg, method, arg, extras)`
     *   或 `SettingsProvider#call(method, arg, extras)`），必要时通过 [requireOuterSettingsProvider] 校验实例。
     * - [fallbackScan] 为 true 时退回按下标扫描（零分配）定位 `"GET_secure"` / `"LIST_secure"`，兼容非标 OEM 重载。
     */
    private class CallParamSpec(
        val authorityIdx: Int,
        val methodIdx: Int,
        val argIdx: Int,
        val requireOuterSettingsProvider: Boolean,
        val fallbackScan: Boolean = false,
    )

    private class QueryParamSpec(
        val uriIdx: Int,
        val projectionIdx: Int,
    )

    private fun resolveTransportCallSpec(method: Method): CallParamSpec? {
        val types = method.parameterTypes
        if (types.none { it == String::class.java }) return null
        val bundleIdx = types.indexOfLast { it == Bundle::class.java }
        if (bundleIdx >= 2 &&
            types[bundleIdx - 1] == String::class.java &&
            types[bundleIdx - 2] == String::class.java
        ) {
            val methodIdx = bundleIdx - 2
            val argIdx = bundleIdx - 1
            // API 27~28: call(String callingPkg, String method, String arg, Bundle extras) -> bundleIdx == 3
            // API 29:    call(String callingPkg, String authority, String method, String arg, Bundle extras) -> bundleIdx == 4
            // API 30:    call(String callingPkg, String attributionTag, String authority, String method, String arg, Bundle extras) -> bundleIdx == 5
            // API 31+:   call(AttributionSource, String authority, String method, String arg, Bundle extras) -> bundleIdx == 4
            return if (bundleIdx == 3 && types[0] == String::class.java) {
                CallParamSpec(
                    authorityIdx = -1,
                    methodIdx = methodIdx,
                    argIdx = argIdx,
                    requireOuterSettingsProvider = true,
                )
            } else if (bundleIdx >= 3 && types[bundleIdx - 3] == String::class.java) {
                CallParamSpec(
                    authorityIdx = bundleIdx - 3,
                    methodIdx = methodIdx,
                    argIdx = argIdx,
                    requireOuterSettingsProvider = false,
                )
            } else {
                CallParamSpec(-1, -1, -1, requireOuterSettingsProvider = false, fallbackScan = true)
            }
        }
        return CallParamSpec(-1, -1, -1, requireOuterSettingsProvider = false, fallbackScan = true)
    }

    private fun resolveProviderCallSpec(method: Method): CallParamSpec? {
        val types = method.parameterTypes
        val bundleIdx = types.indexOfLast { it == Bundle::class.java }
        // SettingsProvider#call(String method, String arg, Bundle extras) -> bundleIdx == 2
        if (bundleIdx == 2 && types[0] == String::class.java && types[1] == String::class.java) {
            return CallParamSpec(
                authorityIdx = -1,
                methodIdx = 0,
                argIdx = 1,
                requireOuterSettingsProvider = false,
            )
        }
        // SettingsProvider#call(String authority, String method, String arg, Bundle extras) -> bundleIdx == 3
        if (bundleIdx == 3 &&
            types[0] == String::class.java &&
            types[1] == String::class.java &&
            types[2] == String::class.java
        ) {
            return CallParamSpec(
                authorityIdx = 0,
                methodIdx = 1,
                argIdx = 2,
                requireOuterSettingsProvider = false,
            )
        }
        if (types.any { it == String::class.java }) {
            return CallParamSpec(-1, -1, -1, requireOuterSettingsProvider = false, fallbackScan = true)
        }
        return null
    }

    private fun resolveQuerySpec(method: Method): QueryParamSpec? {
        val types = method.parameterTypes
        val uriIdx = types.indexOfFirst { it == Uri::class.java }
        if (uriIdx < 0) return null
        val projIdx = if (uriIdx + 1 < types.size && types[uriIdx + 1] == Array<String>::class.java) {
            uriIdx + 1
        } else {
            -1
        }
        return QueryParamSpec(uriIdx = uriIdx, projectionIdx = projIdx)
    }

    private fun handleSettingsCall(
        chain: XposedInterface.Chain,
        spec: CallParamSpec,
        outerProviderField: Field?,
        via: String,
    ): Any? {
        // 顺手在首次看到 SettingsProvider 实例时补挂直连钩子（兜底个别不派发 onPackageReady 的环境）
        var callMethod: String? = null
        var key: String? = null

        if (!spec.fallbackScan) {
            callMethod = chain.getArg(spec.methodIdx) as? String ?: return proceedOriginal(chain)
            if (callMethod != CALL_METHOD_GET_SECURE && callMethod != CALL_METHOD_LIST_SECURE) {
                return proceedOriginal(chain)
            }
            if (spec.authorityIdx >= 0) {
                val authority = chain.getArg(spec.authorityIdx) as? String
                if (authority != SETTINGS_AUTHORITY) return proceedOriginal(chain)
            } else if (spec.requireOuterSettingsProvider) {
                if (!isSettingsTransportInstance(chain.thisObject, outerProviderField)) {
                    return proceedOriginal(chain)
                }
            }
            key = chain.getArg(spec.argIdx) as? String
        } else {
            // 非标签名零分配扫描：按参数位置直接读，不构造临时集合
            val args = chain.args
            val count = args.size
            var foundIdx = -1
            for (i in 0 until count) {
                val v = args[i]
                if (v === CALL_METHOD_GET_SECURE || v === CALL_METHOD_LIST_SECURE ||
                    v == CALL_METHOD_GET_SECURE || v == CALL_METHOD_LIST_SECURE
                ) {
                    foundIdx = i
                    callMethod = v as String
                    break
                }
            }
            if (foundIdx < 0) return proceedOriginal(chain)
            if (foundIdx >= 1 && args[foundIdx - 1] is String && args[foundIdx - 1] != SETTINGS_AUTHORITY) {
                // 前一个参数若不是 settings，再看更前一个是否出现了 settings（兼容意外穿插参数）
                var hasAuthority = false
                for (j in 0 until foundIdx) {
                    if (args[j] == SETTINGS_AUTHORITY) {
                        hasAuthority = true
                        break
                    }
                }
                if (!hasAuthority && !isSettingsTransportInstance(chain.thisObject, outerProviderField)) {
                    return proceedOriginal(chain)
                }
            }
            key = if (foundIdx + 1 < count) args[foundIdx + 1] as? String else null
        }

        if (!settingsProviderHooked && outerProviderField != null) {
            maybeHookSettingsProviderFromTransport(chain.thisObject, outerProviderField)
        }

        // 1. 自检探针：在原实现执行前直接拦截返回，不把虚拟键交给真实 SettingsProvider
        if (callMethod == CALL_METHOD_GET_SECURE && key == Const.PROBE_KEY && isModuleCaller()) {
            runCatching { ConfigStore.forceReload() }
            return probeBundle(via)
        }

        // 2. system_server 内部自身调用一律放行（绝不欺骗系统服务自己）
        if (CallerGuard.isSelfProcessCall()) {
            return proceedOriginal(chain)
        }

        // 3. GET_secure 快速键过滤：非无障碍相关键不查 UID、不碰缓存，直接放行
        if (callMethod == CALL_METHOD_GET_SECURE) {
            val action = classifySecureKey(key)
            if (action == SecureKeyAction.PASS) return proceedOriginal(chain)
            val result = proceedOriginal(chain)
            return try {
                val bundle = result as? Bundle ?: return result
                val realValue = bundle.getString(VALUE_KEY)
                // 自然基线原则：原本就是 null 或已是 "0" 的键原样透传，绝不凭空伪造出该 ROM 原本不存在的设置项
                val needSpoof = when (action) {
                    SecureKeyAction.CLEAR_TO_NULL -> realValue != null
                    SecureKeyAction.ZERO_WHEN_ACTIVE -> !realValue.isNullOrEmpty() && realValue != "0"
                    SecureKeyAction.PASS -> false
                }
                if (!needSpoof) return result

                val caller = CallerGuard.blockedCallerOrNull()
                if (ModuleLog.isEnabled(LogLevel.DEBUG) &&
                    probeBudget.getAndUpdate { if (it > 0) it - 1 else it } > 0
                ) {
                    ModuleLog.d(tag) {
                        "GET_secure($via) key=$key caller=${CallerGuard.lastCaller ?: "?"} blocked=${caller != null}"
                    }
                }
                if (caller == null) return result
                Diagnostics.reportHit(caller, "GET_secure($key)")
                val spoofed = if (action == SecureKeyAction.CLEAR_TO_NULL) null else "0"
                buildSpoofedValueBundle(bundle, spoofed)
            } catch (t: Throwable) {
                ModuleLog.eThrottled("post_get_secure", tag, "GET_secure post-hook failed", t)
                result
            }
        }

        // 4. LIST_secure：防检测器批量拉取全部 secure 设置项（保持与 GET_secure / QUERY_secure 完全一致）
        val result = proceedOriginal(chain)
        return try {
            val bundle = result as? Bundle ?: return result
            val caller = CallerGuard.blockedCallerOrNull() ?: return result
            val lines = bundle.getStringArrayList(RESULT_SETTINGS_LIST_KEY) ?: return result
            val sanitized = ArrayList<String>(lines.size)
            var changed = false
            for (line in lines) {
                val sep = line.indexOf('=')
                if (sep > 0) {
                    val itemKey = line.substring(0, sep)
                    val itemVal = line.substring(sep + 1)
                    when (classifySecureKey(itemKey)) {
                        SecureKeyAction.CLEAR_TO_NULL -> {
                            changed = true
                            continue
                        }
                        SecureKeyAction.ZERO_WHEN_ACTIVE -> {
                            if (itemVal.isNotEmpty() && itemVal != "0") {
                                sanitized.add("$itemKey=0")
                                changed = true
                                continue
                            }
                        }
                        SecureKeyAction.PASS -> Unit
                    }
                }
                sanitized.add(line)
            }
            if (!changed) return result
            Diagnostics.reportHit(caller, "LIST_secure")
            Bundle(bundle).apply {
                putStringArrayList(RESULT_SETTINGS_LIST_KEY, sanitized)
            }
        } catch (t: Throwable) {
            ModuleLog.eThrottled("post_list_secure", tag, "LIST_secure post-hook failed", t)
            result
        }
    }

    private fun handleSettingsQuery(
        chain: XposedInterface.Chain,
        spec: QueryParamSpec,
        via: String,
    ): Any? {
        if (CallerGuard.isSelfProcessCall()) {
            return proceedOriginal(chain)
        }
        val uri = chain.getArg(spec.uriIdx) as? Uri ?: return proceedOriginal(chain)
        if (uri.authority != SETTINGS_AUTHORITY) return proceedOriginal(chain)
        val segments = uri.pathSegments
        if (segments.isEmpty() || segments[0] != SECURE_PATH_SEGMENT) {
            return proceedOriginal(chain)
        }
        // content://settings/secure/<specific_key>：若明确查的是无关设置项，直接放行
        val explicitKey = if (segments.size >= 2) segments[1] else null
        if (explicitKey != null && classifySecureKey(explicitKey) == SecureKeyAction.PASS) {
            return proceedOriginal(chain)
        }

        val caller = CallerGuard.blockedCallerOrNull() ?: return proceedOriginal(chain)

        // 若调用方只投影了 ["value"] 而未请求 "name" 且未在 URI 指定具体键，临时补上 "name" 以便按行识别
        var expandedProjection = false
        var originalProjection: Array<String>? = null
        var customArgs: Array<Any?>? = null
        if (explicitKey == null && spec.projectionIdx >= 0) {
            @Suppress("UNCHECKED_CAST")
            val proj = chain.getArg(spec.projectionIdx) as? Array<String>
            if (proj != null && proj.isNotEmpty() && COL_VALUE in proj && COL_NAME !in proj) {
                originalProjection = proj
                val expanded = proj.copyOf(proj.size + 1)
                expanded[proj.size] = COL_NAME
                val rawArgs = chain.args
                customArgs = Array(rawArgs.size) { idx ->
                    if (idx == spec.projectionIdx) expanded else rawArgs[idx]
                }
                expandedProjection = true
            }
        }

        val result = proceedOriginal(chain, customArgs)
        val cursor = result as? Cursor ?: return result

        return try {
            sanitizeSecureCursor(cursor, explicitKey, originalProjection, expandedProjection, caller, via)
        } catch (t: Throwable) {
            ModuleLog.eThrottled("post_query_secure", tag, "query(settings/secure) post-hook failed", t)
            runCatching { cursor.moveToPosition(-1) }
            cursor
        }
    }

    private fun sanitizeSecureCursor(
        cursor: Cursor,
        explicitKey: String?,
        originalProjection: Array<String>?,
        expandedProjection: Boolean,
        caller: String,
        via: String,
    ): Cursor {
        if (cursor.count <= 0) return cursor
        val valueIdx = cursor.getColumnIndex(COL_VALUE)
        val nameIdx = cursor.getColumnIndex(COL_NAME)
        if (valueIdx < 0 || (explicitKey == null && nameIdx < 0)) return cursor

        val outColumns = originalProjection ?: cursor.columnNames
        val outColIndices = IntArray(outColumns.size) { cursor.getColumnIndex(outColumns[it]) }
        val rows = ArrayList<Array<Any?>>(cursor.count)
        var modified = false

        cursor.moveToPosition(-1)
        while (cursor.moveToNext()) {
            val rowKey = explicitKey ?: cursor.getString(nameIdx)
            val action = classifySecureKey(rowKey)
            if (action == SecureKeyAction.CLEAR_TO_NULL) {
                // 组件名列表键在干净出厂设备上不存在对应行，直接剔除整行以与 GET_secure(null) / LIST_secure 保持 100% 一致
                modified = true
                continue
            }
            val curVal = if (action == SecureKeyAction.ZERO_WHEN_ACTIVE) cursor.getString(valueIdx) else null
            val zeroRow = action == SecureKeyAction.ZERO_WHEN_ACTIVE && !curVal.isNullOrEmpty() && curVal != "0"
            if (zeroRow) modified = true

            val row = arrayOfNulls<Any>(outColumns.size)
            for (i in outColumns.indices) {
                val colName = outColumns[i]
                if (zeroRow && colName == COL_VALUE) {
                    row[i] = "0"
                } else {
                    val srcIdx = outColIndices[i]
                    row[i] = readCursorCell(cursor, srcIdx)
                }
            }
            rows.add(row)
        }

        if (!modified && !expandedProjection) {
            cursor.moveToPosition(-1)
            return cursor
        }

        val matrix = MatrixCursor(outColumns, rows.size)
        for (row in rows) {
            matrix.addRow(row)
        }
        runCatching {
            val extras = cursor.extras
            if (extras != null && extras !== Bundle.EMPTY) {
                matrix.extras = Bundle(extras)
            }
        }
        // 确认新 Cursor 已完整构建后再关闭原 Cursor，保证异常兜底时原 Cursor 仍可用
        runCatching { cursor.close() }
        if (modified) {
            Diagnostics.reportHit(caller, "QUERY_secure($via)")
        }
        return matrix
    }

    private fun readCursorCell(cursor: Cursor, index: Int): Any? {
        if (index < 0 || cursor.isNull(index)) return null
        return when (cursor.getType(index)) {
            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
            Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
            Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
            Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(index)
            else -> null
        }
    }

    /**
     * 构造伪造的 `GET_secure` 返回 Bundle。
     *
     * 绝不原地修改原 `Bundle`（避免遇到 `Bundle.EMPTY` 抛出 `UnsupportedOperationException` 或污染共享缓存），
     * 同时剥离 `_track_generation` / `_generation` 并将 `_generation_index` 置为 `-1`，
     * 使客户端 `Settings.NameValueCache` 不会把伪造值或真值写入永久 ashmem 缓存。
     */
    private fun buildSpoofedValueBundle(original: Bundle, replacement: String?): Bundle =
        Bundle(original).apply {
            remove(TRACK_GENERATION_KEY)
            remove(GENERATION_KEY)
            putString(VALUE_KEY, replacement)
            putInt(GENERATION_INDEX_KEY, -1)
        }

    private enum class SecureKeyAction {
        PASS,
        /** 存储无障碍组件名的键：伪装为 `null`（并在 LIST / Cursor 中移除该行），模拟从未配置第三方无障碍服务的出厂基线 */
        CLEAR_TO_NULL,
        /** 无障碍功能开关与超时键：仅在真值非空且非 `"0"` 时改写为 `"0"`，绝不伪造原本不存在的键 */
        ZERO_WHEN_ACTIVE,
    }

    private fun classifySecureKey(key: String?): SecureKeyAction {
        if (key.isNullOrEmpty()) return SecureKeyAction.PASS
        return SECURE_KEY_ACTIONS[key] ?: SecureKeyAction.PASS
    }

    private fun isSettingsTransportInstance(thisObj: Any?, outerField: Field?): Boolean {
        if (thisObj == null || outerField == null) return true
        return runCatching {
            val provider = outerField.get(thisObj) ?: return true
            provider.javaClass.name.contains("SettingsProvider")
        }.getOrDefault(true)
    }

    private fun maybeHookSettingsProviderFromTransport(thisObj: Any?, outerField: Field) {
        runCatching {
            val provider = outerField.get(thisObj) ?: return
            if (provider.javaClass.name == "com.android.providers.settings.SettingsProvider") {
                provider.javaClass.classLoader?.let { installSettingsProvider(it) }
            }
        }
    }

    // ------------------------------------------------------------ 自检探针

    /**
     * 校验调用方是否为本模块 App。
     *
     * 优先对比 `Binder.getCallingUid()` 的 `appId` 与框架注入的 `moduleApplicationInfo.uid`：
     * 这一步完全在内存里完成，不依赖 `IPackageManager`，因此即使 `PackageNames` 解析出错或被其他模块干扰，
     * 自检探针依然能可靠回应并把真实的 `resolver` 错误原因带回界面。
     */
    private fun isModuleCaller(): Boolean {
        val callingUid = runCatching { Binder.getCallingUid() }.getOrDefault(-1)
        if (callingUid > 0 && moduleAppId > 0 && (callingUid % PER_USER_RANGE) == moduleAppId) {
            return true
        }
        return runCatching {
            PackageNames.packagesForUid(callingUid).any { it == Const.MODULE_PACKAGE }
        }.getOrDefault(false)
    }

    private fun probeBundle(via: String): Bundle = Bundle().apply {
        val caller = runCatching { PackageNames.callerPackageName() }.getOrNull() ?: "-"
        val snapshot = runCatching { ConfigStore.blockedSnapshot() }.getOrDefault(emptySet())
        val selfBlocked = snapshot.contains(Const.MODULE_PACKAGE) || ConfigStore.isSelfCheckWindowActive()
        putString(
            VALUE_KEY,
            buildString {
                append("hook=").append(currentHookSummary(multiline = false)).append('\n')
                append("probeVia=").append(via).append('\n')
                append("versionCode=").append(BuildConfig.VERSION_CODE).append('\n')
                append("versionName=").append(BuildConfig.VERSION_NAME).append('\n')
                append("loadedAt=").append(ModuleEntry.loadedAtWallMs).append('\n')
                append("pid=").append(Process.myPid()).append('\n')
                append("caller=").append(caller).append('\n')
                append("blockedCount=").append(snapshot.size).append('\n')
                append("blockedSelf=").append(if (selfBlocked) "1" else "0").append('\n')
                append("queries=").append(CallerGuard.queries.get()).append('\n')
                append("hits=").append(CallerGuard.hits.get()).append('\n')
                append("logLevel=").append(ModuleLog.level.name).append('\n')
                append("resolver=").append(PackageNames.resolutionPath)
                PackageNames.lastError?.let { err ->
                    append('\n').append("resolverError=").append(err.replace('\n', ' '))
                }
            },
        )
        putInt(GENERATION_INDEX_KEY, -1)
    }

    // ------------------------------------------------------------ Hook 基础工具与异常兜底

    private fun proceedOriginal(chain: XposedInterface.Chain, customArgs: Array<Any?>? = null): Any? {
        try {
            return if (customArgs == null) chain.proceed() else chain.proceed(customArgs)
        } catch (t: Throwable) {
            throw OriginalMethodThrowable(t)
        }
    }

    private fun hookAround(executable: Executable, body: (XposedInterface.Chain) -> Any?): Boolean {
        val sig = signatureOf(executable)
        return try {
            module.hook(executable)
                .setPriority(XposedInterface.PRIORITY_HIGHEST)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    try {
                        body(chain)
                    } catch (orig: OriginalMethodThrowable) {
                        // 原方法自身抛出的异常（如权限校验 SecurityException）必须直接透传，不记为模块错误
                        throw orig.causeThrowable
                    } catch (t: Throwable) {
                        // 走到这里说明异常发生在 proceedOriginal 之前（模块自身的预处理逻辑）：
                        // 限流记录后回退调用一次原实现，确保系统调用不中断且绝不二次执行原方法。
                        ModuleLog.eThrottled(sig, tag, "pre-hook failed for $sig", t)
                        chain.proceed()
                    }
                }
            ModuleLog.i(tag) { "hooked $sig" }
            true
        } catch (t: Throwable) {
            ModuleLog.e(tag, "install hook $sig failed", t)
            false
        }
    }

    private fun zeroValueFor(returnType: Class<*>): Any? = when (returnType) {
        java.lang.Long.TYPE, java.lang.Long::class.java -> 0L
        java.lang.Integer.TYPE, java.lang.Integer::class.java -> 0
        java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> false
        java.lang.Short.TYPE, java.lang.Short::class.java -> 0.toShort()
        java.lang.Byte.TYPE, java.lang.Byte::class.java -> 0.toByte()
        java.lang.Float.TYPE, java.lang.Float::class.java -> 0f
        java.lang.Double.TYPE, java.lang.Double::class.java -> 0.0
        else -> null
    }

    private fun filterSystemOnlyServices(
        orig: Any?,
        returnType: Class<*>,
        caller: String,
    ): Any? = try {
        val rawList: List<*>? = when {
            orig == null -> null
            orig is List<*> -> orig
            orig.javaClass.name == "android.content.pm.ParceledListSlice" ->
                orig.javaClass.getMethod("getList").invoke(orig) as? List<*>
            else -> null
        }
        if (rawList.isNullOrEmpty()) {
            orig
        } else {
            val sysMask = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
            val filtered = ArrayList<AccessibilityServiceInfo>(rawList.size)
            var removedAny = false
            for (item in rawList) {
                val info = item as? AccessibilityServiceInfo ?: continue
                val appInfo = info.resolveInfo?.serviceInfo?.applicationInfo
                if (appInfo != null && (appInfo.flags and sysMask) != 0) {
                    filtered.add(info)
                } else {
                    removedAny = true
                }
            }
            if (!removedAny) {
                orig
            } else {
                Diagnostics.reportHit(caller, "getInstalledAccessibilityServiceList")
                if (returnType.name == "android.content.pm.ParceledListSlice") {
                    returnType.getConstructor(List::class.java).newInstance(filtered)
                } else {
                    filtered
                }
            }
        }
    } catch (t: Throwable) {
        ModuleLog.eThrottled("filter_installed_a11y", tag, "filterSystemOnlyServices failed", t)
        orig
    }

    private fun emptyServiceListFor(returnType: Class<*>): Any? {
        if (List::class.java.isAssignableFrom(returnType)) {
            return Collections.emptyList<AccessibilityServiceInfo>()
        }
        if (returnType.name == "android.content.pm.ParceledListSlice") {
            return runCatching {
                returnType.getMethod("emptyList").invoke(null)
            }.getOrElse {
                runCatching {
                    returnType.getConstructor(List::class.java)
                        .newInstance(Collections.emptyList<AccessibilityServiceInfo>())
                }.getOrNull()
            }
        }
        return Collections.emptyList<AccessibilityServiceInfo>()
    }

    private fun findClass(name: String, loader: ClassLoader?): Class<*>? =
        runCatching { Class.forName(name, false, loader) }
            .onFailure { ModuleLog.w(tag) { "Class.forName($name) failed: ${it.message}" } }
            .getOrNull()

    private fun signatureOf(executable: Executable): String =
        executable.name + "(" + executable.parameterTypes.joinToString(",") { it.simpleName } + ")"

    private companion object {
        const val SETTINGS_AUTHORITY = "settings"
        const val SECURE_PATH_SEGMENT = "secure"
        const val CALL_METHOD_GET_SECURE = "GET_secure"
        const val CALL_METHOD_LIST_SECURE = "LIST_secure"
        const val RESULT_SETTINGS_LIST_KEY = "result_settings_list"
        const val COL_NAME = "name"
        const val COL_VALUE = "value"
        const val VALUE_KEY = "value"
        const val GENERATION_INDEX_KEY = "_generation_index"
        const val GENERATION_KEY = "_generation"
        const val TRACK_GENERATION_KEY = "_track_generation"
        const val PER_USER_RANGE = 100_000

        /** 单次哈希查表完成全部无障碍相关 Settings.Secure 键分类（容量 64，负载 < 0.35，热路径极低碰撞） */
        val SECURE_KEY_ACTIONS: Map<String, SecureKeyAction> = HashMap<String, SecureKeyAction>(64).apply {
            // 会直接暴露已启用/已授权/快捷方式绑定无障碍组件名的键 → 清除为 null
            put("enabled_accessibility_services", SecureKeyAction.CLEAR_TO_NULL)
            put("touch_exploration_granted_accessibility_services", SecureKeyAction.CLEAR_TO_NULL)
            put("accessibility_shortcut_target_service", SecureKeyAction.CLEAR_TO_NULL)
            put("accessibility_button_targets", SecureKeyAction.CLEAR_TO_NULL)
            put("accessibility_qs_targets", SecureKeyAction.CLEAR_TO_NULL)
            put("accessibility_direct_access_target_service", SecureKeyAction.CLEAR_TO_NULL)

            // 会暴露无障碍子功能开启状态或自定义无障碍超时读数的键 → 活跃时归零为 "0"
            put("accessibility_enabled", SecureKeyAction.ZERO_WHEN_ACTIVE)
            put("touch_exploration_enabled", SecureKeyAction.ZERO_WHEN_ACTIVE)
            put("accessibility_display_inversion_enabled", SecureKeyAction.ZERO_WHEN_ACTIVE)
            put("accessibility_display_daltonizer_enabled", SecureKeyAction.ZERO_WHEN_ACTIVE)
            put("accessibility_display_magnification_enabled", SecureKeyAction.ZERO_WHEN_ACTIVE)
            put("accessibility_display_magnification_navbar_enabled", SecureKeyAction.ZERO_WHEN_ACTIVE)
            put("accessibility_autoclick_enabled", SecureKeyAction.ZERO_WHEN_ACTIVE)
            put("high_text_contrast_enabled", SecureKeyAction.ZERO_WHEN_ACTIVE)
            put("speak_password", SecureKeyAction.ZERO_WHEN_ACTIVE)
            put("enabled_accessibility_audio_description_by_default", SecureKeyAction.ZERO_WHEN_ACTIVE)
            put("accessibility_interactive_ui_timeout_ms", SecureKeyAction.ZERO_WHEN_ACTIVE)
            put("accessibility_non_interactive_ui_timeout_ms", SecureKeyAction.ZERO_WHEN_ACTIVE)
        }
    }
}
