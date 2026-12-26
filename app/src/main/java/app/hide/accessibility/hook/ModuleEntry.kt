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
import app.hide.accessibility.data.LogLevel
import app.hide.accessibility.utils.PackageNames
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * 模块入口（libxposed API 102）。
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
            // 日常不刷 detach 日志（仅 DEBUG 等级可见），避免每次拉起系统分享/选择框都写一次日志
            ModuleLog.d(Const.TAG) { "detaching from non-system_server process: ${param.processName}" }
            runCatching { detach() }
            return
        }
        ModuleLog.i(Const.TAG) {
            "module loaded in system_server: process=${param.processName}, framework=$frameworkName $frameworkVersion (api=$apiVersion)"
        }
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        isSystemServerProcess = true
        systemClassLoader = param.classLoader
        installCoreIfNeeded(param.classLoader, origin = "onSystemServerStarting")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (!isSystemServerProcess) return

        if (!coreInstalled) {
            val fallbackCl = systemClassLoader ?: ClassLoader.getSystemClassLoader() ?: param.classLoader
            systemClassLoader = fallbackCl
            installCoreIfNeeded(fallbackCl, origin = "onPackageReady-fallback(${param.packageName})")
        }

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

        runCatching { ConfigStore.shutdownForHotReload() }
        runCatching { PackageNames.invalidate() }

        val saved = java.util.HashMap<String, Any>()
        saved[KEY_SAVED_SYS_CL] = sysCl
        settingsClassLoader?.let { saved[KEY_SAVED_SETTINGS_CL] = it }
        return runCatching {
            param.setSavedInstanceState(saved)
            true
        }.onFailure {
            ModuleLog.w(Const.TAG) { "hot reload state save rejected: ${it.message}" }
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
        loadedAtWallMs = System.currentTimeMillis()

        // 先接通配置与日志等级，再挂钩子：这样启动日志也会严格遵守用户设定的日志等级
        var configNote = "ok via getRemotePreferences"
        val listened = ConfigStore.listen(
            onLevelSync = { newLevel -> ModuleLog.level = newLevel },
            logger = { minLevel, msg, tr ->
                when (minLevel) {
                    LogLevel.ERROR -> ModuleLog.e(Const.TAG, msg, tr)
                    LogLevel.INFO -> ModuleLog.i(Const.TAG) { msg }
                    LogLevel.DEBUG -> ModuleLog.d(Const.TAG) { msg }
                    LogLevel.OFF -> Unit
                }
            },
            provider = { getRemotePreferences(Const.CONFIG_PREFS_NAME) },
        )
        if (!listened) {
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

    companion object {
        private const val KEY_SAVED_SYS_CL = "sys_cl"
        private const val KEY_SAVED_SETTINGS_CL = "settings_cl"

        /** 当前这一代模块代码在 `system_server` 内完成挂载（含热重载）的墙钟时间戳 */
        @Volatile
        var loadedAtWallMs: Long = 0L
            internal set
    }
}
