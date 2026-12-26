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

import android.os.Process
import android.os.SystemClock
import app.hide.accessibility.BuildConfig
import app.hide.accessibility.Const
import app.hide.accessibility.data.ConfigStore
import app.hide.accessibility.data.LogLevel
import app.hide.accessibility.utils.PackageNames
import java.util.concurrent.atomic.AtomicLong

/**
 * system_server 侧的诊断日志，按 [ModuleLog.level] 分级输出。
 *
 * 日常默认等级（[LogLevel.ERROR]）下 [reportHit] 首行即短路返回，零时间查询、零字符串拼接、零 I/O。
 */
object Diagnostics {

    private const val TAG = "${Const.TAG}.Diagnostics"
    private const val HIT_LOG_COOLDOWN_MS = 5_000L

    fun reportInstalled(hookResult: String, configNote: String, origin: String = "boot") {
        PackageNames.warmUp()
        ModuleLog.i(TAG) {
            "system_server loaded ($origin): pid=${Process.myPid()} version=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})"
        }
        ModuleLog.i(TAG) { "hooks: $hookResult" }
        ModuleLog.i(TAG) { "config: $configNote" }
        ModuleLog.i(TAG) { "blockedCount=${ConfigStore.blockedCount()} logLevel=${ModuleLog.level.name}" }
        ModuleLog.i(TAG) { PackageNames.debugSnapshot() }
    }

    private val lastTouchElapsed = AtomicLong(0L)

    /** 仅在 [LogLevel.DEBUG] 下按冷却窗口记录命中日志，日常使用完全零开销 */
    fun reportHit(pkg: String, hook: String) {
        if (!ModuleLog.isEnabled(LogLevel.DEBUG)) return
        val now = SystemClock.elapsedRealtime()
        val prev = lastTouchElapsed.get()
        if (prev != 0L && now - prev < HIT_LOG_COOLDOWN_MS) return
        if (lastTouchElapsed.compareAndSet(prev, now)) {
            ModuleLog.d(TAG) {
                "$hook masked for $pkg (queries=${CallerGuard.queries.get()} hits=${CallerGuard.hits.get()})"
            }
        }
    }
}
