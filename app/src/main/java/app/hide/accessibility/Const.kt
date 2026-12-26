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

package app.hide.accessibility

/**
 * 全局常量。
 */
object Const {

    /** 模块包名 */
    const val MODULE_PACKAGE = "app.hide.accessibility"

    /** SettingsProvider 包名（运行在 system_server 进程内） */
    const val SETTINGS_PROVIDER_PACKAGE = "com.android.providers.settings"

    /** 配置组名（App 侧与 system_server 侧共用同一个 RemotePreferences 组名） */
    const val CONFIG_PREFS_NAME = "config"

    /** 本地兜底 prefs 文件名 */
    const val LEGACY_PREFS_NAME = "${MODULE_PACKAGE}_preferences"

    /** 隐藏列表在 prefs 里的键名 */
    const val KEY_BLOCK_APPS = "_block_apps"

    /** 日志等级在 prefs 里的键名（存储 [app.hide.accessibility.data.LogLevel.code]） */
    const val KEY_LOG_LEVEL = "_log_level"

    /** 非破坏式自检窗口截止时刻（基于 `SystemClock.elapsedRealtime()` 的毫秒时间戳） */
    const val KEY_SELF_CHECK_UNTIL = "_self_check_until"

    /** 自检探针虚拟设置键（仅在 system_server 内校验调用方 UID 为模块自身时响应） */
    const val PROBE_KEY = "_sys_a11y_state_sync"

    /** 日志 TAG */
    const val TAG = "HideAccessibility"
}
