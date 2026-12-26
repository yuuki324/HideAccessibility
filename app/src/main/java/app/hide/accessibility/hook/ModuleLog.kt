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
import app.hide.accessibility.data.LogLevel
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * hook 侧分级日志门面。
 *
 * ## 零日常开销设计
 *  - 默认等级为 [LogLevel.ERROR]：所有 [d] / [i] 调用采用 `inline` + 惰性 lambda，
 *    当等级未开启时**连字符串拼接都不会执行**，更不会触发 `logd` 与 `XposedInterface.log` 跨进程写入。
 *  - 错误与告警（[w] / [e] / [eThrottled]）在 [LogLevel.ERROR] 及以上生效，[LogLevel.OFF] 下完全静默。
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

    @Volatile
    var level: LogLevel = LogLevel.DEFAULT

    fun attach(xposed: XposedInterface) {
        iface = xposed
    }

    fun isEnabled(minLevel: LogLevel): Boolean = level.code >= minLevel.code

    inline fun d(tag: String, message: () -> String) {
        if (isEnabled(LogLevel.DEBUG)) {
            writeRaw(Log.DEBUG, tag, message(), null)
        }
    }

    inline fun i(tag: String, message: () -> String) {
        if (isEnabled(LogLevel.INFO)) {
            writeRaw(Log.INFO, tag, message(), null)
        }
    }

    inline fun w(tag: String, message: () -> String) {
        if (isEnabled(LogLevel.ERROR)) {
            writeRaw(Log.WARN, tag, message(), null)
        }
    }

    fun e(tag: String, message: String, tr: Throwable? = null) {
        if (isEnabled(LogLevel.ERROR)) {
            writeRaw(Log.ERROR, tag, message, tr)
        }
    }

    /**
     * 按 [key] 限流的错误日志：首次触发立即打印完整堆栈，[THROTTLE_WINDOW_MS] 内重复触发只累计次数。
     */
    fun eThrottled(key: String, tag: String, message: String, tr: Throwable? = null) {
        if (!isEnabled(LogLevel.ERROR)) return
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
        writeRaw(Log.ERROR, tag, finalMsg, tr)
    }

    @PublishedApi
    internal fun writeRaw(priority: Int, tag: String, message: String, tr: Throwable?) {
        runCatching {
            when (priority) {
                Log.DEBUG -> Log.d(tag, message)
                Log.INFO -> Log.i(tag, message)
                Log.WARN -> Log.w(tag, message)
                else -> if (tr == null) Log.e(tag, message) else Log.e(tag, message, tr)
            }
        }
        runCatching {
            // libxposed 仅在 WARN/ERROR 或用户显式开启 INFO/DEBUG 时写入框架日志
            if (tr == null) iface?.log(priority, tag, message)
            else iface?.log(priority, tag, message, tr)
        }
    }
}
