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

import android.os.Binder
import android.os.Process
import app.hide.accessibility.data.ConfigStore
import app.hide.accessibility.utils.PackageNames
import java.util.concurrent.atomic.AtomicLong

/**
 * 「这次 Binder 调用的发起方，是否在被隐藏列表里」的唯一判定点。
 *
 * ## 自身调用快速短路（[MY_PID]）
 *  - 当 `Binder.getCallingPid() == Process.myPid()` 时，说明这次调用来自 `system_server` 进程内部
 *    （例如 `AccessibilityManagerService` 自己在后台线程读 `Settings.Secure`，或已执行 `clearCallingIdentity`）。
 *  - **绝对不能**对 `system_server` 自己返回伪造结果：否则一旦用户在“系统应用”里误勾了与 `android.uid.system`（UID 1000）
 *    共享 UID 的系统包（如 `com.android.settings`），`system_server` 自己读配置时也会被拦，导致全系统的无障碍服务彻底瘫痪。
 *  - 同时，这层短路以 O(1) 零开销跳过了 `system_server` 自身的海量内部设置读取。
 */
object CallerGuard {

    private val MY_PID: Int = Process.myPid()

    /** 累计外部查询决策计数，用于诊断 */
    val queries = AtomicLong()
    val hits = AtomicLong()

    /** 最近一次命中的包名 */
    @Volatile
    var lastHit: String? = null
        private set

    /** 最近一次实际问到的外部调用方包名 */
    @Volatile
    var lastCaller: String? = null
        private set

    /** 是否为 system_server 进程内部发起的本地调用 */
    fun isSelfProcessCall(): Boolean =
        try {
            Binder.getCallingPid() == MY_PID
        } catch (_: Throwable) {
            false
        }

    /**
     * 调用方在被隐藏列表里时返回它的包名，否则返回 null（含内部调用或解析失败 → fail-open 不拦截）。
     */
    fun blockedCallerOrNull(): String? {
        if (isSelfProcessCall()) return null
        queries.incrementAndGet()
        val uid = try {
            Binder.getCallingUid()
        } catch (_: Throwable) {
            return null
        }
        if (uid <= 0) return null
        val packages = PackageNames.packagesForUid(uid)
        if (packages.isEmpty()) return null
        lastCaller = packages[0]
        for (pkg in packages) {
            if (ConfigStore.isBlocked(pkg)) {
                hits.incrementAndGet()
                lastHit = pkg
                return pkg
            }
        }
        return null
    }

    /** 诊断读数 */
    fun debugSnapshot(): String = buildString {
        append("queries=").append(queries.get())
        append("  hits=").append(hits.get()).append('\n')
        append("lastCaller=").append(lastCaller ?: "-").append('\n')
        append("lastHit=").append(lastHit ?: "-").append('\n')
        append("blockedCount=").append(ConfigStore.blockedCount())
    }
}
