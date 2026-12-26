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
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import app.hide.accessibility.R
import app.hide.accessibility.utils.Activation
import app.hide.accessibility.utils.Activation.SelfCheckVerdict
import app.hide.accessibility.utils.DiagnosticsSnapshot
import app.hide.accessibility.utils.DiagnosticsSnapshot.RebootReason
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「状态自检与故障诊断」独立子界面。
 *
 * 面向普通用户提供四项通俗易懂的环节体检表与实时无障碍读数；
 * 面向排障场景将原始技术探针数据默认折叠在底部，并提供导出完整诊断报告文件功能。
 */
class DiagnosticsActivity : BaseActivity() {

    private lateinit var verdictBadge: TextView
    private lateinit var verdictTitle: TextView
    private lateinit var verdictDesc: TextView

    private lateinit var check1Badge: TextView
    private lateinit var check1Desc: TextView
    private lateinit var check2Badge: TextView
    private lateinit var check2Desc: TextView
    private lateinit var check3Badge: TextView
    private lateinit var check3Desc: TextView
    private lateinit var check4Badge: TextView
    private lateinit var check4Desc: TextView

    private lateinit var liveAmValue: TextView
    private lateinit var liveSecureValue: TextView
    private lateinit var liveTouchValue: TextView

    private lateinit var textToggleRaw: TextView
    private lateinit var containerRaw: View
    private lateinit var rawAmText: TextView
    private lateinit var rawSettingsText: TextView
    private lateinit var rawProbeText: TextView
    private lateinit var buttonRecheck: TextView
    private lateinit var buttonExportDiag: Button

    private var rawExpanded = false
    private var lastSnapshot: DiagnosticsSnapshot? = null
    private var exportHintDialog: AlertDialog? = null

    @Volatile
    private var pendingExportText: String? = null

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ha-diag-page").apply { isDaemon = true }
    }
    private val checking = AtomicBoolean(false)

    override fun onCreate() {
        setContentView(R.layout.activity_diagnostics)

        findViewById<TextView>(R.id.button_back).setOnClickListener { finish() }
        buttonRecheck = findViewById(R.id.button_recheck)
        buttonRecheck.setOnClickListener { runFullCheck() }

        verdictBadge = findViewById(R.id.diag_verdict_badge)
        verdictTitle = findViewById(R.id.diag_verdict_title)
        verdictDesc = findViewById(R.id.diag_verdict_desc)

        check1Badge = findViewById(R.id.check1_badge)
        check1Desc = findViewById(R.id.check1_desc)
        check2Badge = findViewById(R.id.check2_badge)
        check2Desc = findViewById(R.id.check2_desc)
        check3Badge = findViewById(R.id.check3_badge)
        check3Desc = findViewById(R.id.check3_desc)
        check4Badge = findViewById(R.id.check4_badge)
        check4Desc = findViewById(R.id.check4_desc)

        liveAmValue = findViewById(R.id.live_am_value)
        liveSecureValue = findViewById(R.id.live_secure_value)
        liveTouchValue = findViewById(R.id.live_touch_value)

        textToggleRaw = findViewById(R.id.text_toggle_raw)
        containerRaw = findViewById(R.id.container_raw)
        rawAmText = findViewById(R.id.raw_am_text)
        rawSettingsText = findViewById(R.id.raw_settings_text)
        rawProbeText = findViewById(R.id.raw_probe_text)
        buttonExportDiag = findViewById(R.id.button_export_diag)

        findViewById<View>(R.id.row_toggle_raw).setOnClickListener {
            rawExpanded = !rawExpanded
            containerRaw.visibility = if (rawExpanded) View.VISIBLE else View.GONE
            textToggleRaw.text = applicationContext.getString(
                if (rawExpanded) R.string.diag_collapse_raw else R.string.diag_expand_raw,
            )
        }
        buttonExportDiag.setOnClickListener { startExportReport() }

        runFullCheck()
    }

    override fun onDestroy() {
        exportHintDialog?.dismiss()
        exportHintDialog = null
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun runFullCheck() {
        if (!checking.compareAndSet(false, true)) return
        val app = applicationContext
        styleBadge(verdictBadge, app.getString(R.string.badge_checking), BadgeTone.NEUTRAL)
        verdictTitle.text = app.getString(R.string.status_checking)
        verdictDesc.text = app.getString(R.string.summary_checking)
        buttonRecheck.isEnabled = false
        buttonRecheck.alpha = 0.5f

        executor.execute {
            try {
                val verdict = Activation.runSelfCheck(app)
                val snap = DiagnosticsSnapshot.collect(app, verdict)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    lastSnapshot = snap
                    render(snap)
                    buttonRecheck.isEnabled = true
                    buttonRecheck.alpha = 1f
                }
            } finally {
                checking.set(false)
            }
        }
    }

    private fun render(snap: DiagnosticsSnapshot) {
        val app = applicationContext
        val probe = snap.probe

        // 1. 顶部总体结论
        when {
            !snap.isOverallHealthy -> {
                styleBadge(verdictBadge, app.getString(R.string.badge_attention), BadgeTone.WARN)
                verdictTitle.text = app.getString(R.string.diag_verdict_warn_title)
                verdictDesc.text = app.getString(R.string.diag_verdict_warn_desc)
            }
            snap.rebootReason == RebootReason.CODE_UPDATED -> {
                styleBadge(verdictBadge, app.getString(R.string.badge_attention), BadgeTone.WARN)
                verdictTitle.text = app.getString(R.string.reboot_dialog_title)
                verdictDesc.text = app.getString(R.string.warning_need_reboot_loaded)
            }
            snap.verdict == SelfCheckVerdict.EFFECTIVE -> {
                styleBadge(verdictBadge, app.getString(R.string.badge_healthy), BadgeTone.OK)
                verdictTitle.text = app.getString(R.string.diag_verdict_ok_title)
                verdictDesc.text = app.getString(R.string.diag_verdict_ok_desc)
            }
            else -> {
                styleBadge(verdictBadge, app.getString(R.string.badge_ready), BadgeTone.OK)
                verdictTitle.text = app.getString(R.string.diag_verdict_standby_title)
                verdictDesc.text = app.getString(R.string.diag_verdict_standby_desc)
            }
        }

        // 2. Check 1: 系统服务注入
        when {
            probe.answered -> {
                styleBadge(check1Badge, app.getString(R.string.diag_state_ok), BadgeTone.OK)
                check1Desc.text = app.getString(R.string.diag_check1_ok, probe.pid ?: -1)
            }
            snap.systemTarget.found -> {
                styleBadge(check1Badge, app.getString(R.string.diag_state_warn), BadgeTone.WARN)
                check1Desc.text = app.getString(R.string.diag_check1_injected_no_probe, snap.systemTarget.pid ?: -1)
            }
            else -> {
                styleBadge(check1Badge, app.getString(R.string.diag_state_error), BadgeTone.WARN)
                check1Desc.text = app.getString(R.string.diag_check1_fail)
            }
        }

        // 3. Check 2: 应用接口拦截 (AccessibilityManager)
        val amsHooksOk = probe.answered &&
            probe.addClientStatus == "ok" &&
            probe.serviceListStatus == "ok"
        when {
            amsHooksOk && snap.verdict != SelfCheckVerdict.PARTIAL_AMS_EXPOSED &&
                snap.verdict != SelfCheckVerdict.NOT_EFFECTIVE -> {
                styleBadge(check2Badge, app.getString(R.string.diag_state_ok), BadgeTone.OK)
                check2Desc.text = app.getString(R.string.diag_check2_ok)
            }
            amsHooksOk -> {
                styleBadge(check2Badge, app.getString(R.string.diag_state_warn), BadgeTone.WARN)
                check2Desc.text = app.getString(R.string.diag_check2_conflict)
            }
            else -> {
                styleBadge(check2Badge, app.getString(R.string.diag_state_error), BadgeTone.WARN)
                val detail = if (!probe.answered) "no response"
                else "addClient=${probe.addClientStatus ?: "?"}, list=${probe.serviceListStatus ?: "?"}"
                check2Desc.text = app.getString(R.string.diag_check2_fail, detail)
            }
        }

        // 4. Check 3: 系统设置拦截 (Settings.Secure 双层)
        val transportInstalled = probe.transportStatus?.let {
            it.startsWith("call(") || it.startsWith("query(") || it == "ok"
        } == true
        val providerInstalled = probe.settingsProviderStatus?.let {
            it.startsWith("call(") || it.startsWith("query(") || it == "ok"
        } == true
        when {
            probe.answered && probe.transportOverridden &&
                snap.verdict != SelfCheckVerdict.PARTIAL_SETTINGS_EXPOSED &&
                snap.verdict != SelfCheckVerdict.NOT_EFFECTIVE -> {
                styleBadge(check3Badge, app.getString(R.string.diag_state_warn), BadgeTone.WARN)
                check3Desc.text = app.getString(R.string.diag_check3_fallback)
            }
            probe.answered && (transportInstalled || providerInstalled) &&
                snap.verdict != SelfCheckVerdict.PARTIAL_SETTINGS_EXPOSED &&
                snap.verdict != SelfCheckVerdict.NOT_EFFECTIVE -> {
                styleBadge(check3Badge, app.getString(R.string.diag_state_ok), BadgeTone.OK)
                check3Desc.text = app.getString(R.string.diag_check3_ok)
            }
            else -> {
                styleBadge(check3Badge, app.getString(R.string.diag_state_error), BadgeTone.WARN)
                val detail = if (!probe.answered) "no response" else (probe.transportStatus ?: "?")
                check3Desc.text = app.getString(R.string.diag_check3_fail, detail)
            }
        }

        // 5. Check 4: 应用身份识别与名单同步
        val serverCount = probe.blockedCount
        val resolverBroken = probe.resolver == "UNAVAILABLE"
        when {
            !probe.answered || serverCount == null -> {
                styleBadge(check4Badge, app.getString(R.string.diag_state_error), BadgeTone.WARN)
                check4Desc.text = app.getString(R.string.diag_check4_fail)
            }
            resolverBroken || serverCount != snap.appSideBlockedCount -> {
                styleBadge(check4Badge, app.getString(R.string.diag_state_warn), BadgeTone.WARN)
                check4Desc.text = app.getString(
                    R.string.diag_check4_out_of_sync,
                    snap.appSideBlockedCount,
                    serverCount,
                )
            }
            else -> {
                styleBadge(check4Badge, app.getString(R.string.diag_state_ok), BadgeTone.OK)
                check4Desc.text = app.getString(
                    R.string.diag_check4_ok,
                    serverCount,
                    probe.queries ?: 0L,
                    probe.hits ?: 0L,
                )
            }
        }

        // 6. 本机实时无障碍读数（人话）
        if (snap.amEnabled || snap.amServiceCount > 0) {
            liveAmValue.text = app.getString(R.string.diag_val_on_count, snap.amServiceCount)
            liveAmValue.setTextColor(getColor(R.color.warn))
        } else {
            liveAmValue.text = app.getString(R.string.diag_val_off)
            liveAmValue.setTextColor(getColor(R.color.ok))
        }

        if (snap.secureAccessibilityEnabled) {
            liveSecureValue.text = app.getString(R.string.diag_val_on_count, snap.secureServicesCount)
            liveSecureValue.setTextColor(getColor(R.color.warn))
        } else {
            liveSecureValue.text = app.getString(R.string.diag_val_off)
            liveSecureValue.setTextColor(getColor(R.color.ok))
        }

        if (snap.touchExplorationEnabled) {
            liveTouchValue.text = app.getString(R.string.diag_val_on)
            liveTouchValue.setTextColor(getColor(R.color.warn))
        } else {
            liveTouchValue.text = app.getString(R.string.diag_val_off)
            liveTouchValue.setTextColor(getColor(R.color.ok))
        }

        // 7. 折叠区的底层原始文本
        rawAmText.text = snap.rawManagerText
        rawSettingsText.text = snap.rawSecureText
        rawProbeText.text = probe.raw ?: "<NO ANSWER>"
    }

    private fun startExportReport() {
        val app = applicationContext
        val snap = lastSnapshot
        if (snap == null) {
            Toast.makeText(this, app.getString(R.string.status_checking), Toast.LENGTH_SHORT).show()
            return
        }
        pendingExportText = DiagnosticsSnapshot.buildDiagnosticReport(app, snap)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, "hideaccessibility-diagnostics-$stamp.txt")
        }
        runCatching {
            startActivityForResult(intent, REQUEST_EXPORT_DIAG)
        }.onFailure { err ->
            Toast.makeText(
                this,
                app.getString(R.string.diag_export_failed, err.message ?: "picker unavailable"),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    @Deprecated("framework Activity 没有 ActivityResult API，这里必须用 onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_EXPORT_DIAG || resultCode != Activity.RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val app = applicationContext
        val content = pendingExportText
            ?: lastSnapshot?.let { DiagnosticsSnapshot.buildDiagnosticReport(app, it) }
            ?: return
        executor.execute {
            val error = runCatching {
                val stream = runCatching { contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                    ?: contentResolver.openOutputStream(uri)
                    ?: error("output stream unavailable")
                stream.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                null
            }.getOrElse { it.message ?: it.javaClass.simpleName }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (error == null) {
                    exportHintDialog?.dismiss()
                    exportHintDialog = AlertDialog.Builder(this)
                        .setTitle(app.getString(R.string.diag_export_dialog_title))
                        .setMessage(app.getString(R.string.diag_export_dialog_message))
                        .setPositiveButton(app.getString(R.string.ok_got_it), null)
                        .show()
                } else {
                    Toast.makeText(
                        this,
                        app.getString(R.string.diag_export_failed, error),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    companion object {
        private const val REQUEST_EXPORT_DIAG = 2001
    }
}
