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

import app.hide.accessibility.Const
import app.hide.accessibility.data.ConfigStore
import app.hide.accessibility.utils.PackageNames
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * 模块入口（libxposed API 102）。
 *
 * ## 作用域与生命周期保障
 *  - `scope.list` 同时声明 `system` 与 `android`，兼容官方 LSPosed 2.x（以 `system` 表示 `system_server`）
 *    与部分将系统框架映射为 `android` 的 API 102 实现（如 Vector）。
 *  - 非 `system_server` 进程（例如 `android:ui` 系统弹窗进程）在 [onModuleLoaded] 中立即调用 [detach]，
 *    停止一切后续回调，零额外内存与性能开销。
 *  - [onSystemServerStarting] 安装 `AMS` 与 `ContentProvider$Transport` 基础钩子；
 *    随后当 `com.android.providers.settings` 在 `system_server` 内触发 [onPackageReady] 时，
 *    补装 `SettingsProvider` 直连钩子；若个别框架漏调 [onSystemServerStarting]，[onPackageReady] 也会兜底初始化。
 *  - 完整支持 API 102 热重载（[onHotReloading] / [onHotReloaded]）：模块更新后无需整机重启即可在支持的框架上平滑替换钩子，
 *    同时彻底释放旧代数监听器引用，避免 ClassLoader 泄漏。
 */
class ModuleEntry : XposedModule() {

    @Volatile
    private var isSystemServerProcess = false

    @Volatile
    private var coreInstalled = false

    @Volatile
    private var systemClassLoader: ClassLoader? = null

    @Volatile
    private var settingsClassLoader: ClassLoader? = null

    @Volatile
    private var activeHooks: FrameworkHooks? = null

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        ModuleLog.attach(this)
        isSystemServerProcess = param.isSystemServer
        if (!param.isSystemServer) {
            // `android` 作用域在官方 LSPosed 下还会覆盖 `android:ui` 等非 system_server 进程；
            // 本模块只需要在 system_server 内工作，立即 detach 解除后续回调。
            ModuleLog.i(Const.TAG, "detaching from non-system_server process: ${param.processName}")
            runCatching { detach() }
            return
        }
        ModuleLog.i(
            Const.TAG,
            "module loaded in system_server: process=${param.processName}, framework=$frameworkName $frameworkVersion (api=$apiVersion)",
        )
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        isSystemServerProcess = true
        systemClassLoader = param.classLoader
        installCoreIfNeeded(param.classLoader, origin = "onSystemServerStarting")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (!isSystemServerProcess) return

        // 兜底：若某个框架实现未派发 onSystemServerStarting，在 system_server 首次加载包时补装核心钩子
        if (!coreInstalled) {
            val fallbackCl = systemClassLoader ?: ClassLoader.getSystemClassLoader() ?: param.classLoader
            systemClassLoader = fallbackCl
            installCoreIfNeeded(fallbackCl, origin = "onPackageReady-fallback(${param.packageName})")
        }

        // SettingsProvider 驻留在 system_server 内，类加载器就绪后立即加装直连钩子
        if (param.packageName == Const.SETTINGS_PROVIDER_PACKAGE) {
            settingsClassLoader = param.classLoader
            runCatching {
                activeHooks?.installSettingsProvider(param.classLoader)
            }.onFailure {
                ModuleLog.e(Const.TAG, "install SettingsProvider hooks failed", it)
            }
        }
    }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        val sysCl = systemClassLoader
        if (!isSystemServerProcess || sysCl == null) return false

        // 释放注册在框架 RemotePreferences 上的旧监听器，避免持留旧代数 ClassLoader
        runCatching { ConfigStore.shutdownForHotReload() }
        runCatching { PackageNames.invalidate() }

        // 仅保存由系统/启动类加载器创建的对象（HashMap / String / PathClassLoader），不放任何模块自定义类型
        val saved = java.util.HashMap<String, Any>()
        saved[KEY_SAVED_SYS_CL] = sysCl
        settingsClassLoader?.let { saved[KEY_SAVED_SETTINGS_CL] = it }
        return runCatching {
            param.setSavedInstanceState(saved)
            true
        }.onFailure {
            ModuleLog.w(Const.TAG, "hot reload state save rejected: ${it.message}")
        }.getOrDefault(false)
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        ModuleLog.attach(this)
        param.oldHookHandles.forEach { handle ->
            runCatching { handle.unhook() }
        }
        isSystemServerProcess = param.isSystemServer
        if (!param.isSystemServer) {
            runCatching { detach() }
            return
        }

        val saved = param.savedInstanceState as? Map<*, *>
        val sysCl = (saved?.get(KEY_SAVED_SYS_CL) as? ClassLoader)
            ?: ClassLoader.getSystemClassLoader()
        val settingsCl = saved?.get(KEY_SAVED_SETTINGS_CL) as? ClassLoader

        systemClassLoader = sysCl
        settingsClassLoader = settingsCl
        coreInstalled = false

        installCoreIfNeeded(sysCl, origin = "hotReload")
        if (settingsCl != null) {
            runCatching { activeHooks?.installSettingsProvider(settingsCl) }
                .onFailure { ModuleLog.e(Const.TAG, "reinstall SettingsProvider hooks failed", it) }
        }
    }

    @Synchronized
    private fun installCoreIfNeeded(classLoader: ClassLoader, origin: String) {
        if (coreInstalled) return
        coreInstalled = true

        var configNote = "ok via getRemotePreferences"
        if (!ConfigStore.listen { getRemotePreferences(Const.CONFIG_PREFS_NAME) }) {
            configNote = "FAILED: remote preferences unavailable"
            ModuleLog.e(Const.TAG, "remote preferences unavailable ($origin)")
        }

        val hooks = FrameworkHooks(this, classLoader)
        activeHooks = hooks
        val hookResult = runCatching { hooks.install() }
            .onFailure { ModuleLog.e(Const.TAG, "install core hooks failed ($origin)", it) }
            .getOrElse { "install threw: ${it.javaClass.simpleName}: ${it.message}" }

        Diagnostics.reportInstalled(hookResult, configNote, origin = origin)
    }

    private companion object {
        const val KEY_SAVED_SYS_CL = "sys_cl"
        const val KEY_SAVED_SETTINGS_CL = "settings_cl"
    }
}
