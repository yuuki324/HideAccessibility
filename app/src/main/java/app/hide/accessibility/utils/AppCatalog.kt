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

package app.hide.accessibility.utils

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import app.hide.accessibility.data.ConfigStore

/** 已安装应用的基础元数据（不含勾选状态，可在同一会话内缓存复用，避免搜索/勾选时反复跨进程解析 APK 标签） */
data class InstalledApp(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val lastUpdateTime: Long,
)

/** 列表展示用的一行数据 */
data class AppRow(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val lastUpdateTime: Long,
    val blocked: Boolean,
)

/** 枚举设备上已安装的应用并组装成列表行 */
object AppCatalog {

    /** 从 PackageManager 扫描全部已安装应用（耗时操作，应在后台线程调用并缓存结果） */
    fun fetchInstalled(context: Context): List<InstalledApp> {
        val pm = context.packageManager
        val raw: List<PackageInfo> = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
        }.getOrNull() ?: emptyList()

        val result = ArrayList<InstalledApp>(raw.size)
        for (info in raw) {
            val pkgName = info.packageName ?: continue
            if (pkgName == "android" || pkgName == "system") continue
            val appInfo: ApplicationInfo = info.applicationInfo ?: continue
            val label = runCatching { appInfo.loadLabel(pm).toString() }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: pkgName
            result.add(
                InstalledApp(
                    packageName = pkgName,
                    label = label,
                    isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                    lastUpdateTime = info.lastUpdateTime,
                ),
            )
        }
        return result
    }

    /** 纯内存过滤、匹配勾选状态并排序（< 1ms，适合每次搜索输入或勾选切换即时刷新） */
    fun buildRows(
        installed: List<InstalledApp>,
        blockedSet: Set<String>,
        filter: Filter,
        keyword: String,
    ): List<AppRow> {
        val key = keyword.trim()
        val matched = ArrayList<AppRow>(installed.size)
        for (app in installed) {
            val passFilter = when (filter) {
                Filter.USER -> !app.isSystem
                Filter.SYSTEM -> app.isSystem
                Filter.ALL -> true
            }
            if (!passFilter) continue

            val passKey = key.isEmpty() ||
                app.packageName.contains(key, ignoreCase = true) ||
                app.label.contains(key, ignoreCase = true)
            if (!passKey) continue

            matched.add(
                AppRow(
                    packageName = app.packageName,
                    label = app.label,
                    isSystem = app.isSystem,
                    lastUpdateTime = app.lastUpdateTime,
                    blocked = blockedSet.contains(app.packageName),
                ),
            )
        }
        // 已隐藏的排前面，同一组内按最近更新时间倒序
        matched.sortWith(
            compareByDescending<AppRow> { it.blocked }
                .thenByDescending { it.lastUpdateTime }
                .thenBy { it.packageName },
        )
        return matched
    }

    fun load(context: Context, filter: Filter, keyword: String): List<AppRow> {
        val installed = fetchInstalled(context)
        val blockedSet = ConfigStore.read(context)
        return buildRows(installed, blockedSet, filter, keyword)
    }

    enum class Filter { ALL, USER, SYSTEM }
}
