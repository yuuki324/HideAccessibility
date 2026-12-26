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

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.TextView
import app.hide.accessibility.R

/**
 * 极简页面基类：不引入 androidx，统一使用 `NoActionBar` 主题并自动适配状态栏与手势导航栏间距。
 */
abstract class BaseActivity : Activity() {

    enum class BadgeTone { OK, WARN, ACCENT, NEUTRAL }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onCreate()
    }

    override fun setContentView(layoutResID: Int) {
        super.setContentView(layoutResID)
        applySystemBarInsets()
    }

    /** 子类在这里 setContentView + 初始化 */
    abstract fun onCreate()

    protected fun styleBadge(badge: TextView, text: String, tone: BadgeTone) {
        badge.text = text
        when (tone) {
            BadgeTone.OK -> {
                badge.setBackgroundResource(R.drawable.bg_badge_ok)
                badge.setTextColor(getColor(R.color.ok))
            }
            BadgeTone.WARN -> {
                badge.setBackgroundResource(R.drawable.bg_badge_warn)
                badge.setTextColor(getColor(R.color.warn))
            }
            BadgeTone.ACCENT -> {
                badge.setBackgroundResource(R.drawable.bg_badge_accent)
                badge.setTextColor(getColor(R.color.accent))
            }
            BadgeTone.NEUTRAL -> {
                badge.setBackgroundResource(R.drawable.bg_badge_neutral)
                badge.setTextColor(getColor(R.color.text_secondary))
            }
        }
    }

    private fun applySystemBarInsets() {
        val content = findViewById<ViewGroup>(android.R.id.content) ?: return
        val root: View = content.getChildAt(0) ?: return
        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom

        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(
                    baseLeft + bars.left,
                    baseTop + bars.top,
                    baseRight + bars.right,
                    baseBottom + bars.bottom,
                )
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    baseLeft + insets.systemWindowInsetLeft,
                    baseTop + insets.systemWindowInsetTop,
                    baseRight + insets.systemWindowInsetRight,
                    baseBottom + insets.systemWindowInsetBottom,
                )
            }
            insets
        }
        root.requestApplyInsets()
    }
}
