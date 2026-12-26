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

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.SystemClock
import app.hide.accessibility.Const
import app.hide.accessibility.hook.ModuleLog
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * 把 Binder 调用方 UID 翻译成包名集合（运行于 `system_server` 进程内）。
 *
 * ## 三级降级路径
 *  1. `android.app.AppGlobals.getPackageManager().getPackagesForUid(uid)`（全版本 hidden API）；
 *  2. `android.app.ActivityThread.getPackageManager().getPackagesForUid(uid)`；
 *  3. `ActivityThread.currentActivityThread().getSystemContext().getPackageManager().getPackagesForUid(uid)`
 *     （公开 SDK 接口，抵御未来系统对 `IPackageManager` 的反射限制）。
 *
 * ## 关键正确性细节
 *  - **必须传完整 `uid` 而不是 `uid % 100000`（`appId`）**：
 *    `PackageManagerService.getPackagesForUid(int uid)` 内部按 `UserHandle.getUserId(uid)` 检查对应用户下的安装状态。
 *    若截断成 `appId`（等价于强制查主用户 User 0），安装在工作资料（Island / Shelter）、小米/ColorOS 应用分身（User 999）、
 *    Android 15+ 隐私空间（Private Space）中的应用在 User 0 未安装时会直接返回空，导致分身与多用户场景 100% 漏拦。
 *  - **单调时钟 + 容量上限**：
 *    使用 `SystemClock.elapsedRealtime()` 防止系统校时导致缓存失效异常；限制最大缓存条目数防止 isolated UID 长期累积造成内存泄漏。
 */
object PackageNames {

    private const val TAG = "${Const.TAG}.PackageNames"

    /** 正常解析结果缓存有效期：安装/卸载后最多 3 秒内自愈 */
    private const val CACHE_TTL_MS = 3_000L

    /** 空结果短期负缓存：避免无法映射的特殊 UID 在高频调用下反复反射打 Binder */
    private const val NEGATIVE_CACHE_TTL_MS = 1_000L

    /** 缓存容量上限：防止 WebView / isolatedProcess 动态 UID 随开机时长无限增长 */
    private const val MAX_CACHE_ENTRIES = 1024

    private class Entry(val packages: Array<String>, val at: Long, val ttl: Long)

    private val cache = ConcurrentHashMap<Int, Entry>()

    private sealed interface Resolver {
        val name: String
        fun getPackagesForUid(uid: Int): Array<String>?

        class Reflective(
            private val holder: Any,
            private val method: Method,
            override val name: String,
        ) : Resolver {
            override fun getPackagesForUid(uid: Int): Array<String>? {
                @Suppress("UNCHECKED_CAST")
                return method.invoke(holder, uid) as? Array<String>
            }
        }

        class SystemPackageManager(
            private val pm: PackageManager,
            override val name: String,
        ) : Resolver {
            override fun getPackagesForUid(uid: Int): Array<String>? = pm.getPackagesForUid(uid)
        }
    }

    @Volatile
    private var activeResolver: Resolver? = null

    /** 当前解析通道状态，用于诊断输出 */
    @Volatile
    var resolutionPath: String = "unresolved"
        private set

    /** 最近一次解析失败原因，用于诊断输出 */
    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var unavailableLogged = false

    /** 当前 Binder 事务的调用方包名列表；拿不到时返回空数组（调用方按 fail-open 不拦截处理） */
    fun callerPackages(): Array<String> {
        val uid = try {
            Binder.getCallingUid()
        } catch (_: Throwable) {
            return emptyArray()
        }
        return packagesForUid(uid)
    }

    /** 按指定完整 UID 查询包名列表 */
    fun packagesForUid(uid: Int): Array<String> {
        if (uid <= 0) return emptyArray()
        val now = SystemClock.elapsedRealtime()
        cache[uid]?.let { entry ->
            if (now - entry.at < entry.ttl) return entry.packages
        }

        val resolved = resolve(uid)
        if (resolved == null) {
            // 解析器尚未就绪或调用异常：若有旧缓存暂用旧缓存，否则返回空（绝不把解析器故障永久写死）
            return cache[uid]?.packages ?: emptyArray()
        }

        if (cache.size >= MAX_CACHE_ENTRIES) {
            evictExpired(now)
        }
        val normalized = if (resolved.isEmpty()) emptyArray() else resolved
        val ttl = if (normalized.isEmpty()) NEGATIVE_CACHE_TTL_MS else CACHE_TTL_MS
        cache[uid] = Entry(normalized, now, ttl)
        return normalized
    }

    /** 兼容用法：取首个包名（仅用于诊断/日志展示） */
    fun callerPackageName(): String? = callerPackages().firstOrNull()

    /** 清空缓存与绑定句柄（热重载或测试恢复时调用） */
    fun invalidate() {
        cache.clear()
        activeResolver = null
    }

    /**
     * 模块加载阶段的预热探测。
     *
     * 注意：`onSystemServerStarting` 发生在 `PackageManagerService` 注册之前，
     * 此时 `AppGlobals.getPackageManager()` 返回 null 是完全正常的启动时序，不能误报为 `UNAVAILABLE`；
     * 标记为 `deferred` 等首个外部请求到来时再完成最终绑定。
     */
    fun warmUp() {
        obtainResolver(isEarlyBoot = true)
    }

    /** 诊断快照 */
    fun debugSnapshot(): String =
        "resolver=$resolutionPath\ncachedUids=${cache.size}" + (lastError?.let { "\nlastError=$it" } ?: "")

    private fun evictExpired(now: Long) {
        val iterator = cache.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next().value
            if (now - item.at >= item.ttl) {
                iterator.remove()
            }
        }
        if (cache.size >= MAX_CACHE_ENTRIES) {
            cache.clear()
        }
    }

    private fun resolve(uid: Int): Array<String>? {
        val resolver = obtainResolver(isEarlyBoot = false) ?: return null
        val token = Binder.clearCallingIdentity()
        return try {
            // 清掉 calling identity，以 system_server 自身身份（UID 1000）查询，
            // 既避免被目标应用的权限边界拦截，也避免触发其他按非系统调用方过滤的 PMS 钩子。
            resolver.getPackagesForUid(uid) ?: emptyArray()
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            lastError = "${cause.javaClass.simpleName}: ${cause.message}"
            // 句柄可能已失效（如远端重建），清空以便下次重新绑定
            activeResolver = null
            ModuleLog.eThrottled(
                key = "pkg_resolve",
                tag = TAG,
                message = "UID $uid package resolution failed via ${resolver.name}",
                tr = cause,
            )
            null
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    @Synchronized
    private fun obtainResolver(isEarlyBoot: Boolean): Resolver? {
        activeResolver?.let { return it }

        bindReflective("android.app.AppGlobals", "AppGlobals.getPackageManager()")?.let { return it }
        bindReflective("android.app.ActivityThread", "ActivityThread.getPackageManager()")?.let { return it }
        bindSystemContextPm()?.let { return it }

        if (isEarlyBoot) {
            if (resolutionPath == "unresolved") {
                resolutionPath = "deferred(waiting_for_pms)"
            }
        } else {
            resolutionPath = "UNAVAILABLE"
            if (!unavailableLogged) {
                unavailableLogged = true
                ModuleLog.w(TAG) { "cannot resolve UID to package name yet; lastError=${lastError ?: "pms null"}" }
            }
        }
        return null
    }

    private fun bindReflective(holderClass: String, label: String): Resolver? = runCatching {
        val pm = Class.forName(holderClass).getMethod("getPackageManager").invoke(null) ?: return null
        val method = pm.javaClass.getMethod("getPackagesForUid", Int::class.javaPrimitiveType)
        method.isAccessible = true
        Resolver.Reflective(pm, method, label).also { onBound(it) }
    }.onFailure {
        lastError = "bind($label): ${it.javaClass.simpleName}: ${it.message}"
    }.getOrNull()

    @android.annotation.SuppressLint("PrivateApi")
    private fun bindSystemContextPm(): Resolver? = runCatching {
        val atClass = Class.forName("android.app.ActivityThread")
        val currentAt = atClass.getMethod("currentActivityThread").invoke(null) ?: return null
        val sysCtx = atClass.getMethod("getSystemContext").invoke(currentAt) as? Context ?: return null
        val pm = sysCtx.packageManager ?: return null
        Resolver.SystemPackageManager(pm, "ActivityThread.systemContext.packageManager").also { onBound(it) }
    }.onFailure {
        lastError = "bind(systemContext): ${it.javaClass.simpleName}: ${it.message}"
    }.getOrNull()

    private fun onBound(resolver: Resolver) {
        activeResolver = resolver
        resolutionPath = resolver.name
        unavailableLogged = false
        ModuleLog.i(TAG) { "resolver ready via ${resolver.name}" }
    }
}
