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
import app.hide.accessibility.utils.PackageNames
import java.util.concurrent.atomic.AtomicLong

/**
 * system_server 侧的诊断日志，同时写入 logcat 与框架日志（`ModuleLog`）。
 */
object Diagnostics {

    private const val TAG = "${Const.TAG}.Diagnostics"
    private const val HIT_LOG_COOLDOWN_MS = 5_000L

    /** 记录模块已加载进 system_server 以及 hook 安装结果 */
    fun reportInstalled(hookResult: String, configNote: String, origin: String = "boot") {
        ModuleLog.i(
            TAG,
            "system_server loaded ($origin): pid=${Process.myPid()} version=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})",
        )
        ModuleLog.i(TAG, "hooks: $hookResult")
        ModuleLog.i(TAG, "config: $configNote")
        // 早期启动阶段仅做预探测（PMS 尚未就绪时标记为 deferred，不误报失败）
        PackageNames.warmUp()
        ModuleLog.i(TAG, "blockedCount=${ConfigStore.blockedCount()}")
        ModuleLog.i(TAG, PackageNames.debugSnapshot())
    }

    private val lastTouchElapsed = AtomicLong(0L)

    /** 命中时按冷却窗口限流记日志，既能证明判定链走通，又不在高频查询下刷屏 */
    fun reportHit(pkg: String, hook: String) {
        val now = SystemClock.elapsedRealtime()
        val prev = lastTouchElapsed.get()
        if (prev != 0L && now - prev < HIT_LOG_COOLDOWN_MS) return
        if (lastTouchElapsed.compareAndSet(prev, now)) {
            ModuleLog.i(TAG, "$hook masked for $pkg (queries=${CallerGuard.queries.get()} hits=${CallerGuard.hits.get()})")
        }
    }
}
