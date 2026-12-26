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

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.TextView
import android.widget.Toast
import app.hide.accessibility.BuildConfig
import app.hide.accessibility.R
import app.hide.accessibility.data.ConfigStore
import app.hide.accessibility.utils.Activation

/**
 * 「关于与环境信息」独立子页面：收纳版本与框架明细、项目仓库链接及 GPL-3.0 衍生署名。
 */
class AboutActivity : BaseActivity() {

    override fun onCreate() {
        setContentView(R.layout.activity_about)

        findViewById<TextView>(R.id.button_back).setOnClickListener { finish() }
        findViewById<TextView>(R.id.about_version).text =
            "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

        val svc = Activation.current()
        findViewById<TextView>(R.id.env_framework_value).text = if (svc == null) {
            applicationContext.getString(R.string.about_env_not_connected)
        } else {
            "${svc.frameworkName} ${svc.frameworkVersion} (API ${svc.apiVersion})"
        }
        findViewById<TextView>(R.id.env_android_value).text =
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        findViewById<TextView>(R.id.env_build_value).text = Build.DISPLAY
        findViewById<TextView>(R.id.env_channel_value).text = ConfigStore.channelState

        findViewById<View>(R.id.row_project_github).setOnClickListener {
            openUrl(PROJECT_URL)
        }
        findViewById<View>(R.id.row_upstream_github).setOnClickListener {
            openUrl(UPSTREAM_URL)
        }
    }

    private fun openUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(this, "cannot open browser", Toast.LENGTH_SHORT).show()
        }
    }

    private companion object {
        const val PROJECT_URL = "https://github.com/yuuki324/HideAccessibility"
        const val UPSTREAM_URL = "https://github.com/Nitsuya/DoNotTryAccessibility"
    }
}
