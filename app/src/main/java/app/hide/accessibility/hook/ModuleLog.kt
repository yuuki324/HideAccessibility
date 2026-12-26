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

import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * hook 侧日志门面：同一条日志**同时**写 logcat 和框架日志。
 *
 * ## 为什么要写两份
 *
 * logcat 只写进当前进程的环形缓冲区，而本模块的关键日志都在 `system_server` 里——
 * 普通用户既没有 root 也没有 adb，根本读不到。libxposed 的 [XposedInterface.log]
 * 会把日志交给框架并写进导出的 `modules_*.log`，无需 root 即可远程排障。
 *
 * ## 异常限流保护
 *
 * Hook 点位于 `system_server` 高频 Binder 路径上。一旦某台定制 ROM 出现持续性的反射或运行时异常，
 * 无节制地输出堆栈会拖慢 `system_server` 并冲刷掉开机阶段的关键初始化日志。
 * [eThrottled] 按故障键限流（首次立即输出完整堆栈，冷却窗口内仅计数并在恢复窗口后汇总）。
 */
object ModuleLog {

    private const val THROTTLE_WINDOW_MS = 10_000L
    private const val MAX_THROTTLE_KEYS = 64

    private class ThrottleState(
        @Volatile var lastLoggedAt: Long,
        val suppressed: AtomicInteger = AtomicInteger(0),
    )

    private val throttleMap = ConcurrentHashMap<String, ThrottleState>()

    @Volatile
    private var iface: XposedInterface? = null

    /** 由 [ModuleEntry] 在被框架加载或热重载时登记；登记前所有调用只写 logcat */
    fun attach(xposed: XposedInterface) {
        iface = xposed
    }

    fun i(tag: String, message: String) {
        runCatching { Log.i(tag, message) }
        runCatching { iface?.log(Log.INFO, tag, message) }
    }

    fun w(tag: String, message: String) {
        runCatching { Log.w(tag, message) }
        runCatching { iface?.log(Log.WARN, tag, message) }
    }

    fun e(tag: String, message: String, tr: Throwable? = null) {
        runCatching {
            if (tr == null) Log.e(tag, message) else Log.e(tag, message, tr)
        }
        runCatching {
            if (tr == null) iface?.log(Log.ERROR, tag, message)
            else iface?.log(Log.ERROR, tag, message, tr)
        }
    }

    /**
     * 按 [key] 限流的错误日志：首次触发立即打印完整堆栈，[THROTTLE_WINDOW_MS] 内重复触发只累计次数。
     */
    fun eThrottled(key: String, tag: String, message: String, tr: Throwable? = null) {
        val now = SystemClock.elapsedRealtime()
        if (throttleMap.size > MAX_THROTTLE_KEYS) {
            throttleMap.clear()
        }
        val state = throttleMap.getOrPut(key) { ThrottleState(0L) }
        val prev = state.lastLoggedAt
        if (prev != 0L && now - prev < THROTTLE_WINDOW_MS) {
            state.suppressed.incrementAndGet()
            return
        }
        state.lastLoggedAt = now
        val dropped = state.suppressed.getAndSet(0)
        val finalMsg = if (dropped > 0) "$message (suppressed $dropped similar error(s))" else message
        e(tag, finalMsg, tr)
    }
}
