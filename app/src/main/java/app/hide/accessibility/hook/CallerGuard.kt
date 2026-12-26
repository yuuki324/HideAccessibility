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
import android.os.SystemClock
import app.hide.accessibility.data.ConfigStore
import app.hide.accessibility.utils.PackageNames
import java.util.concurrent.atomic.AtomicLong

/**
 * 「这次 Binder 调用的发起方，是否在被隐藏列表里」的唯一判定点。
 *
 * ## 性能优化设计
 *  1. **自身调用快速短路（[MY_PID]）**：O(1) 放行 `system_server` 内部自身调用，绝不欺骗系统自身。
 *  2. **空规则快速短路**：当用户未勾选任何应用且未处于自检窗口时，不查 UID、不查包名，首行直接放行。
 *  3. **256 槽直接映射无锁 UID 决策表（[uidTable]）**：
 *     在 `ConcurrentHashMap<Int, ...>` 中查询 `uid >= 10000` 每次都会触发 `Integer.valueOf(uid)` 堆内存装箱与哈希链表查找；
 *     这里采用黄金分割乘法散列的固定 256 槽不可变引用数组，按 `(uid, configGeneration, expiresAt)` 直接命中，
 *     **重复请求全程 0 字节分配、0 装箱、0 锁竞争**，且隐藏名单变更时通过 `ConfigStore.generation` O(1) 瞬时全局失效。
 */
object CallerGuard {

    private val MY_PID: Int = Process.myPid()

    private const val UID_TABLE_MASK = 255
    private const val UID_SLOT_TTL_MS = 3_000L

    private class UidDecision(
        val uid: Int,
        val configGen: Int,
        val expiresAt: Long,
        val firstCaller: String?,
        val blockedPkg: String?,
    )

    private val uidTable = arrayOfNulls<UidDecision>(UID_TABLE_MASK + 1)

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
        if (!ConfigStore.hasAnyActiveRule()) return null

        val uid = try {
            Binder.getCallingUid()
        } catch (_: Throwable) {
            return null
        }
        if (uid <= 0) return null

        val gen = ConfigStore.generation
        val now = SystemClock.elapsedRealtime()
        val slotIdx = ((uid * -1640531527) ushr 24) and UID_TABLE_MASK
        val cached = uidTable[slotIdx]
        // 若处于自检窗口，实时校验 ConfigStore.isSelfCheckWindowActive() 以免 4 秒自检过期后仍沿用槽缓存
        if (cached != null &&
            cached.uid == uid &&
            cached.configGen == gen &&
            now < cached.expiresAt &&
            !ConfigStore.isSelfCheckWindowActive()
        ) {
            cached.firstCaller?.let { lastCaller = it }
            val matched = cached.blockedPkg
            if (matched != null) {
                hits.incrementAndGet()
                lastHit = matched
            }
            return matched
        }

        val packages = PackageNames.packagesForUid(uid)
        if (packages.isEmpty()) return null
        val first = packages[0]
        lastCaller = first
        var matchedPkg: String? = null
        for (pkg in packages) {
            if (ConfigStore.isBlocked(pkg)) {
                matchedPkg = pkg
                break
            }
        }
        if (!ConfigStore.isSelfCheckWindowActive()) {
            uidTable[slotIdx] = UidDecision(
                uid = uid,
                configGen = gen,
                expiresAt = now + UID_SLOT_TTL_MS,
                firstCaller = first,
                blockedPkg = matchedPkg,
            )
        }
        if (matchedPkg != null) {
            hits.incrementAndGet()
            lastHit = matchedPkg
        }
        return matchedPkg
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
