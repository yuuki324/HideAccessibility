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

/**
 * 模块全局日志等级（通过 RemotePreferences 实时同步到 `system_server`）。
 *
 * 默认采用 [ERROR]：日常正常运行时不拼接任何日志字符串、不写 logd、也不触发到 lspd 的跨进程日志调用，
 * 把运行期日志开销降为零；需要反馈问题时可在界面一键切到 [DEBUG] 实时生效。
 */
enum class LogLevel(val code: Int) {
    /** 完全关闭所有模块日志 */
    OFF(0),

    /** 仅记录异常与钩子安装失败（默认推荐，日常运行零日志开销） */
    ERROR(1),

    /** 记录启动初始化与配置变更摘要，不记录高频拦截命中 */
    INFO(2),

    /** 详细调试：额外记录拦截命中（带冷却限流）与探针细节，仅建议排障时开启 */
    DEBUG(3);

    companion object {
        val DEFAULT: LogLevel = ERROR

        fun fromCode(code: Int): LogLevel = entries.firstOrNull { it.code == code } ?: DEFAULT
    }
}
