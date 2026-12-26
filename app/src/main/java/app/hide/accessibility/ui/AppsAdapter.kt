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

package app.hide.accessibility.ui

import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import app.hide.accessibility.R
import app.hide.accessibility.utils.AppRow
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 应用列表适配器（纯 framework View，不依赖 androidx / material）。
 *
 * 优化点：
 *  1. 使用 `ViewHolder` 复用子视图引用，避免滑动时每帧重复 `findViewById`；
 *  2. 使用有界 [LruCache] 缓存应用图标，避免应用数量多（500+）时无界 `HashMap` 撑爆内存；
 *  3. 图标解码放到后台线程池异步完成，彻底消除列表快速滑动时的主线程卡顿。
 */
class AppsAdapter(
    private val context: Context,
    private val onToggle: (AppRow) -> Unit,
) : BaseAdapter() {

    private inner class ViewHolder(view: View) {
        val icon: ImageView = view.findViewById(R.id.app_icon)
        val name: TextView = view.findViewById(R.id.app_name)
        val pkg: TextView = view.findViewById(R.id.app_package)
        val check: CheckBox = view.findViewById(R.id.app_check)
        var boundRow: AppRow? = null

        init {
            val listener = View.OnClickListener { boundRow?.let(onToggle) }
            view.setOnClickListener(listener)
            check.setOnClickListener(listener)
        }
    }

    private val rows = ArrayList<AppRow>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val iconExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "ha-icon-loader").apply { isDaemon = true }
    }
    private val pendingIcons: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    private val iconCache = object : LruCache<String, Drawable>(128) {}
    private val defaultIcon: Drawable? by lazy {
        runCatching { context.packageManager.defaultActivityIcon }.getOrNull()
    }

    @Volatile
    private var released = false

    fun submit(list: List<AppRow>) {
        rows.clear()
        rows.addAll(list)
        notifyDataSetChanged()
    }

    fun shutdown() {
        released = true
        mainHandler.removeCallbacksAndMessages(null)
        iconExecutor.shutdownNow()
        iconCache.evictAll()
    }

    override fun getCount(): Int = rows.size
    override fun getItem(position: Int): Any = rows[position]
    override fun getItemId(position: Int): Long = rows[position].packageName.hashCode().toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val view: View
        val holder: ViewHolder
        if (convertView == null) {
            view = LayoutInflater.from(context).inflate(R.layout.item_app, parent, false)
            holder = ViewHolder(view)
            view.tag = holder
        } else {
            view = convertView
            holder = (view.tag as? ViewHolder) ?: ViewHolder(view).also { view.tag = it }
        }

        val row = rows[position]
        holder.boundRow = row
        holder.name.text = row.label
        holder.pkg.text = row.packageName
        holder.check.isChecked = row.blocked
        bindIcon(holder.icon, row.packageName)
        return view
    }

    private fun bindIcon(imageView: ImageView, packageName: String) {
        imageView.tag = packageName
        val cached = iconCache.get(packageName)
        if (cached != null) {
            if (imageView.drawable !== cached) {
                imageView.setImageDrawable(cached)
            }
            return
        }
        if (imageView.drawable !== defaultIcon) {
            imageView.setImageDrawable(defaultIcon)
        }
        if (released || !pendingIcons.add(packageName)) return

        iconExecutor.execute {
            val loaded = try {
                if (released) null else context.packageManager.getApplicationIcon(packageName)
            } catch (_: Throwable) {
                null
            } finally {
                pendingIcons.remove(packageName)
            }
            if (loaded != null && !released) {
                iconCache.put(packageName, loaded)
                mainHandler.post {
                    if (!released && imageView.tag == packageName) {
                        imageView.setImageDrawable(loaded)
                    }
                }
            }
        }
    }
}
