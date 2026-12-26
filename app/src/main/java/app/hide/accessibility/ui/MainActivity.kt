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

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import app.hide.accessibility.BuildConfig
import app.hide.accessibility.Const
import app.hide.accessibility.R
import app.hide.accessibility.data.ConfigStore
import app.hide.accessibility.data.LogLevel
import app.hide.accessibility.utils.Activation
import app.hide.accessibility.utils.Activation.ScopeRequestOutcome
import app.hide.accessibility.utils.Activation.SelfCheckVerdict
import app.hide.accessibility.utils.DiagnosticsSnapshot
import app.hide.accessibility.utils.DiagnosticsSnapshot.RebootReason
import app.hide.accessibility.utils.LocaleHelper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主页：只展示普通用户一眼能看懂的运行状态、三项核心指标、子页面导航与常用设置。
 *
 * 详细自检体检表与底层技术探针收进独立的 [DiagnosticsActivity]；环境信息与许可声明收进 [AboutActivity]。
 */
class MainActivity : BaseActivity() {

    private lateinit var homeTitle: TextView
    private lateinit var homeSubtitle: TextView
    private lateinit var statusBadge: TextView
    private lateinit var statusTitle: TextView
    private lateinit var statusSummary: TextView
    private lateinit var warningReboot: TextView

    private lateinit var metricBlockedValue: TextView
    private lateinit var metricBlockedLabel: TextView
    private lateinit var metricHitsValue: TextView
    private lateinit var metricHitsLabel: TextView
    private lateinit var metricHealthValue: TextView
    private lateinit var metricHealthLabel: TextView

    private lateinit var sectionFeatures: TextView
    private lateinit var titleManageApps: TextView
    private lateinit var descManageApps: TextView
    private lateinit var badgeManageApps: TextView
    private lateinit var titleDiagnostics: TextView
    private lateinit var descDiagnostics: TextView
    private lateinit var badgeDiagnostics: TextView

    private lateinit var sectionSettings: TextView
    private lateinit var labelLogLevel: TextView
    private lateinit var descLogLevel: TextView
    private lateinit var textLogLevelValue: TextView
    private lateinit var labelHideIcon: TextView
    private lateinit var descHideIcon: TextView
    private lateinit var switchHideIcon: Switch
    private lateinit var labelLanguageRow: TextView
    private lateinit var descLanguage: TextView
    private lateinit var textLanguageValue: TextView

    private lateinit var sectionMore: TextView
    private lateinit var titleAbout: TextView
    private lateinit var descAbout: TextView
    private lateinit var textAboutVersion: TextView

    private val statusHandler = Handler(Looper.getMainLooper())
    private val diagExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ha-home-refresh").apply { isDaemon = true }
    }
    private val selfCheckRunning = AtomicBoolean(false)
    private val scopeRequestInFlight = AtomicBoolean(false)
    private var unsubscribeActivation: (() -> Unit)? = null
    private var activeDialog: AlertDialog? = null

    @Volatile
    private var scopePromptPending = false

    @Volatile
    private var lastVerdict: SelfCheckVerdict = SelfCheckVerdict.INCONCLUSIVE

    @Volatile
    private var lastSnapshot: DiagnosticsSnapshot? = null

    override fun onCreate() {
        setContentView(R.layout.activity_main)

        homeTitle = findViewById(R.id.home_title)
        homeSubtitle = findViewById(R.id.home_subtitle)
        statusBadge = findViewById(R.id.status_badge)
        statusTitle = findViewById(R.id.status_title)
        statusSummary = findViewById(R.id.status_summary)
        warningReboot = findViewById(R.id.warning_reboot)

        metricBlockedValue = findViewById(R.id.metric_blocked_value)
        metricBlockedLabel = findViewById(R.id.metric_blocked_label)
        metricHitsValue = findViewById(R.id.metric_hits_value)
        metricHitsLabel = findViewById(R.id.metric_hits_label)
        metricHealthValue = findViewById(R.id.metric_health_value)
        metricHealthLabel = findViewById(R.id.metric_health_label)

        sectionFeatures = findViewById(R.id.section_features)
        titleManageApps = findViewById(R.id.title_manage_apps)
        descManageApps = findViewById(R.id.desc_manage_apps)
        badgeManageApps = findViewById(R.id.badge_manage_apps)
        titleDiagnostics = findViewById(R.id.title_diagnostics)
        descDiagnostics = findViewById(R.id.desc_diagnostics)
        badgeDiagnostics = findViewById(R.id.badge_diagnostics)

        sectionSettings = findViewById(R.id.section_settings)
        labelLogLevel = findViewById(R.id.label_log_level)
        descLogLevel = findViewById(R.id.desc_log_level)
        textLogLevelValue = findViewById(R.id.text_log_level_value)
        labelHideIcon = findViewById(R.id.label_hide_icon)
        descHideIcon = findViewById(R.id.desc_hide_icon)
        switchHideIcon = findViewById(R.id.switch_hide_icon)
        labelLanguageRow = findViewById(R.id.label_language_row)
        descLanguage = findViewById(R.id.desc_language)
        textLanguageValue = findViewById(R.id.text_language_value)

        sectionMore = findViewById(R.id.section_more)
        titleAbout = findViewById(R.id.title_about)
        descAbout = findViewById(R.id.desc_about)
        textAboutVersion = findViewById(R.id.text_about_version)

        renderStaticTexts()
        renderLogLevel()
        renderLanguage()

        // 导航入口
        findViewById<View>(R.id.card_status).setOnClickListener { onStatusCardClicked() }
        findViewById<View>(R.id.row_manage_apps).setOnClickListener { openApps() }
        findViewById<View>(R.id.tile_blocked).setOnClickListener { openApps() }
        findViewById<View>(R.id.row_diagnostics).setOnClickListener { openDiagnostics() }
        findViewById<View>(R.id.tile_hits).setOnClickListener { openDiagnostics() }
        findViewById<View>(R.id.tile_health).setOnClickListener { openDiagnostics() }
        findViewById<View>(R.id.row_about).setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }

        // 偏好设置
        findViewById<View>(R.id.row_log_level).setOnClickListener { showLogLevelDialog() }
        findViewById<View>(R.id.row_language).setOnClickListener { showLanguageDialog() }

        switchHideIcon.isChecked = isLauncherIconShown().not()
        switchHideIcon.setOnCheckedChangeListener { _, checked ->
            setLauncherIcon(shown = !checked)
        }
        findViewById<View>(R.id.row_hide_icon).setOnClickListener {
            switchHideIcon.isChecked = !switchHideIcon.isChecked
        }

        unsubscribeActivation = Activation.observe { service ->
            if (service != null) {
                Activation.tryHotReloadIfStale(service) { reloaded ->
                    if (reloaded) scheduleRefresh(runSelfCheck = true)
                }
            }
            scheduleRefresh(runSelfCheck = service != null)
        }
    }

    override fun onResume() {
        super.onResume()
        renderStaticTexts()
        renderLogLevel()
        renderLanguage()
        switchHideIcon.isChecked = isLauncherIconShown().not()

        statusHandler.removeCallbacksAndMessages(TIMEOUT_TOKEN)
        statusHandler.postAtTime(
            { scheduleRefresh(runSelfCheck = false) },
            TIMEOUT_TOKEN,
            SystemClock.uptimeMillis() + UNKNOWN_TIMEOUT_MS,
        )
        scheduleRefresh(runSelfCheck = true)
    }

    override fun onPause() {
        statusHandler.removeCallbacksAndMessages(TIMEOUT_TOKEN)
        super.onPause()
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        unsubscribeActivation?.invoke()
        unsubscribeActivation = null
        statusHandler.removeCallbacksAndMessages(null)
        diagExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun scheduleRefresh(runSelfCheck: Boolean) {
        if (isFinishing || isDestroyed) return
        runCatching {
            diagExecutor.execute {
                val quickSnap = DiagnosticsSnapshot.collect(applicationContext, lastVerdict)
                lastSnapshot = quickSnap
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        renderSnapshot(quickSnap)
                        maybeAutoRequestScope(quickSnap)
                    }
                }
                if (runSelfCheck && selfCheckRunning.compareAndSet(false, true)) {
                    try {
                        val verdict = Activation.runSelfCheck(applicationContext)
                        lastVerdict = verdict
                        val finalSnap = DiagnosticsSnapshot.collect(applicationContext, verdict)
                        lastSnapshot = finalSnap
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                renderSnapshot(finalSnap)
                                maybeAutoRequestScope(finalSnap)
                                maybeShowRebootReminderDialog(finalSnap)
                            }
                        }
                    } finally {
                        selfCheckRunning.set(false)
                    }
                }
            }
        }
    }

    private fun renderStaticTexts() {
        val app = applicationContext
        homeTitle.text = app.getString(R.string.app_name)
        homeSubtitle.text = app.getString(R.string.home_subtitle)

        metricBlockedLabel.text = app.getString(R.string.metric_hidden_apps)
        metricHitsLabel.text = app.getString(R.string.metric_masked_calls)
        metricHealthLabel.text = app.getString(R.string.metric_self_check)

        sectionFeatures.text = app.getString(R.string.section_core_features)
        titleManageApps.text = app.getString(R.string.button_manage_apps)
        descManageApps.text = app.getString(R.string.desc_manage_apps)
        titleDiagnostics.text = app.getString(R.string.title_diagnostics_entry)
        descDiagnostics.text = app.getString(R.string.desc_diagnostics_entry)

        sectionSettings.text = app.getString(R.string.section_preferences)
        labelLogLevel.text = app.getString(R.string.label_log_level)
        descLogLevel.text = app.getString(R.string.desc_log_level)
        labelHideIcon.text = app.getString(R.string.switch_hide_icon)
        descHideIcon.text = app.getString(R.string.desc_hide_icon)
        labelLanguageRow.text = app.getString(R.string.label_language)
        descLanguage.text = app.getString(R.string.desc_language)

        sectionMore.text = app.getString(R.string.section_more)
        titleAbout.text = app.getString(R.string.title_about_entry)
        descAbout.text = app.getString(R.string.desc_about_entry)
        textAboutVersion.text = "v${BuildConfig.VERSION_NAME}"
    }

    private fun renderSnapshot(snap: DiagnosticsSnapshot) {
        val app = applicationContext
        val blockedCount = snap.probe.blockedCount ?: snap.appSideBlockedCount

        // 1. 顶部状态卡片的人话结论
        when (snap.activationState) {
            Activation.State.UNKNOWN -> {
                styleBadge(statusBadge, app.getString(R.string.badge_checking), BadgeTone.NEUTRAL)
                statusTitle.text = app.getString(R.string.status_checking)
                statusTitle.setTextColor(getColor(R.color.text_primary))
                statusSummary.text = app.getString(R.string.summary_checking)
            }
            Activation.State.INACTIVE -> {
                styleBadge(statusBadge, app.getString(R.string.badge_inactive), BadgeTone.WARN)
                statusTitle.text = app.getString(R.string.status_not_activated)
                statusTitle.setTextColor(getColor(R.color.warn))
                statusSummary.text = app.getString(R.string.summary_not_activated)
            }
            Activation.State.ACTIVE -> when {
                !snap.hasScope -> {
                    styleBadge(statusBadge, app.getString(R.string.badge_attention), BadgeTone.WARN)
                    statusTitle.text = app.getString(R.string.status_scope_missing)
                    statusTitle.setTextColor(getColor(R.color.warn))
                    statusSummary.text = app.getString(
                        if (scopePromptPending) R.string.summary_scope_requesting
                        else R.string.summary_scope_missing,
                    )
                }
                snap.configChannelError -> {
                    styleBadge(statusBadge, app.getString(R.string.badge_attention), BadgeTone.WARN)
                    statusTitle.text = app.getString(R.string.status_config_error)
                    statusTitle.setTextColor(getColor(R.color.warn))
                    statusSummary.text = app.getString(R.string.summary_config_error)
                }
                !snap.probe.answered && snap.systemTarget.found -> {
                    styleBadge(statusBadge, app.getString(R.string.badge_attention), BadgeTone.WARN)
                    statusTitle.text = app.getString(R.string.status_hook_intercepted)
                    statusTitle.setTextColor(getColor(R.color.warn))
                    statusSummary.text = app.getString(R.string.summary_hook_intercepted)
                }
                !snap.probe.answered -> {
                    styleBadge(statusBadge, app.getString(R.string.badge_attention), BadgeTone.WARN)
                    statusTitle.text = app.getString(R.string.status_server_unreachable)
                    statusTitle.setTextColor(getColor(R.color.warn))
                    statusSummary.text = app.getString(R.string.summary_server_unreachable)
                }
                !snap.probe.hookHealthy -> {
                    styleBadge(statusBadge, app.getString(R.string.badge_attention), BadgeTone.WARN)
                    statusTitle.text = app.getString(R.string.status_hook_failed)
                    statusTitle.setTextColor(getColor(R.color.warn))
                    statusSummary.text = app.getString(R.string.summary_hook_failed)
                }
                snap.verdict == SelfCheckVerdict.PARTIAL_AMS_EXPOSED ||
                    (snap.probe.transportOverridden && snap.verdict != SelfCheckVerdict.EFFECTIVE) -> {
                    styleBadge(statusBadge, app.getString(R.string.badge_attention), BadgeTone.WARN)
                    statusTitle.text = app.getString(R.string.status_partial_conflict)
                    statusTitle.setTextColor(getColor(R.color.warn))
                    statusSummary.text = app.getString(R.string.summary_partial_conflict)
                }
                snap.verdict == SelfCheckVerdict.PARTIAL_SETTINGS_EXPOSED ||
                    snap.verdict == SelfCheckVerdict.NOT_EFFECTIVE -> {
                    styleBadge(statusBadge, app.getString(R.string.badge_attention), BadgeTone.WARN)
                    statusTitle.text = app.getString(R.string.status_self_check_failed)
                    statusTitle.setTextColor(getColor(R.color.warn))
                    statusSummary.text = app.getString(R.string.summary_self_check_failed)
                }
                else -> {
                    val hasApps = blockedCount > 0
                    styleBadge(
                        statusBadge,
                        app.getString(if (hasApps) R.string.badge_healthy else R.string.badge_ready),
                        BadgeTone.OK,
                    )
                    statusTitle.text = app.getString(R.string.status_activated)
                    statusTitle.setTextColor(getColor(R.color.text_primary))
                    statusSummary.text = if (hasApps) {
                        app.getString(R.string.summary_activated_with_apps, blockedCount)
                    } else {
                        app.getString(R.string.summary_activated_empty)
                    }
                }
            }
        }

        // 2. 未重启提醒横幅（覆盖安装更新未重启 / 首次激活或授权作用域尚未重启）
        warningReboot.visibility = if (snap.needRebootWarning) View.VISIBLE else View.GONE
        if (snap.needRebootWarning) {
            warningReboot.text = app.getString(
                if (snap.rebootReason == RebootReason.CODE_UPDATED) {
                    R.string.warning_need_reboot_loaded
                } else {
                    R.string.warning_need_reboot
                },
            )
        }

        // 3. 三格直观指标
        metricBlockedValue.text = snap.appSideBlockedCount.toString()
        metricHitsValue.text = if (snap.probe.answered) (snap.probe.hits ?: 0L).toString() else "-"
        when {
            snap.activationState == Activation.State.UNKNOWN -> {
                metricHealthValue.text = "…"
                metricHealthValue.setTextColor(getColor(R.color.text_secondary))
            }
            !snap.isOverallHealthy -> {
                metricHealthValue.text = app.getString(R.string.metric_val_issue)
                metricHealthValue.setTextColor(getColor(R.color.warn))
            }
            snap.verdict == SelfCheckVerdict.EFFECTIVE -> {
                metricHealthValue.text = app.getString(R.string.metric_val_passed)
                metricHealthValue.setTextColor(getColor(R.color.ok))
            }
            else -> {
                metricHealthValue.text = app.getString(R.string.metric_val_standby)
                metricHealthValue.setTextColor(getColor(R.color.ok))
            }
        }

        // 4. 功能入口右侧角标
        styleBadge(
            badgeManageApps,
            app.getString(R.string.badge_apps_count, snap.appSideBlockedCount),
            BadgeTone.ACCENT,
        )
        when {
            snap.activationState == Activation.State.UNKNOWN -> {
                styleBadge(badgeDiagnostics, app.getString(R.string.badge_checking), BadgeTone.NEUTRAL)
            }
            snap.isOverallHealthy -> {
                styleBadge(badgeDiagnostics, app.getString(R.string.badge_diag_ok), BadgeTone.OK)
            }
            else -> {
                styleBadge(badgeDiagnostics, app.getString(R.string.badge_diag_warn), BadgeTone.WARN)
            }
        }
    }

    private fun onStatusCardClicked() {
        val snap = lastSnapshot ?: return
        if (snap.activationState == Activation.State.ACTIVE && !snap.hasScope) {
            triggerScopeRequest(manual = true)
        } else if (!snap.isOverallHealthy) {
            openDiagnostics()
        }
    }

    private fun openApps() {
        val service = Activation.current()
        val serverLoaded = lastSnapshot?.let { it.probe.answered || it.systemTarget.found } == true
        when {
            service == null -> toast(applicationContext.getString(R.string.status_not_activated))
            !Activation.hasSystemScope(service, serverAlreadyLoaded = serverLoaded) -> {
                triggerScopeRequest(manual = true)
            }
            else -> startActivity(Intent(this, AppsActivity::class.java))
        }
    }

    private fun maybeAutoRequestScope(snap: DiagnosticsSnapshot) {
        if (snap.activationState != Activation.State.ACTIVE || snap.hasScope) return
        if (!autoScopeRequestedThisProcess.compareAndSet(false, true)) return
        triggerScopeRequest(manual = false)
    }

    private fun triggerScopeRequest(manual: Boolean) {
        val service = Activation.current() ?: return
        if (!scopeRequestInFlight.compareAndSet(false, true)) {
            if (manual) {
                toast(applicationContext.getString(R.string.scope_request_posted_toast))
            }
            return
        }
        val app = applicationContext
        Activation.requestSystemScope(
            service = service,
            onPromptPosted = {
                scopePromptPending = true
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        lastSnapshot?.let { renderSnapshot(it) }
                        toast(app.getString(R.string.scope_request_posted_toast))
                    }
                }
            },
            onResult = { outcome, detail ->
                scopeRequestInFlight.set(false)
                scopePromptPending = false
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when (outcome) {
                        ScopeRequestOutcome.ALREADY_GRANTED -> {
                            scheduleRefresh(runSelfCheck = true)
                        }
                        ScopeRequestOutcome.APPROVED -> {
                            // 授权成功后系统服务尚未注入，避免紧接着弹第二次重启提示框
                            lastPromptedRebootReason = RebootReason.FIRST_LOAD_PENDING
                            scheduleRefresh(runSelfCheck = false)
                            showInfoDialog(
                                title = app.getString(R.string.scope_approved_dialog_title),
                                message = app.getString(R.string.scope_approved_dialog_message),
                            )
                        }
                        ScopeRequestOutcome.NEEDS_MANUAL_IN_MANAGER -> {
                            scheduleRefresh(runSelfCheck = false)
                            showInfoDialog(
                                title = app.getString(R.string.scope_manual_dialog_title),
                                message = app.getString(
                                    R.string.scope_manual_dialog_message,
                                    detail ?: "system",
                                ),
                            )
                        }
                        ScopeRequestOutcome.DENIED_OR_DISMISSED -> {
                            scheduleRefresh(runSelfCheck = false)
                            toast(app.getString(R.string.scope_denied_toast))
                        }
                    }
                }
            },
        )
    }

    private fun maybeShowRebootReminderDialog(snap: DiagnosticsSnapshot) {
        val reason = snap.rebootReason
        if (reason == RebootReason.NONE) {
            lastPromptedRebootReason = RebootReason.NONE
            return
        }
        if (reason == lastPromptedRebootReason) return
        lastPromptedRebootReason = reason

        val app = applicationContext
        val message = when (reason) {
            RebootReason.FIRST_LOAD_PENDING -> app.getString(R.string.reboot_dialog_first_load)
            RebootReason.CODE_UPDATED -> app.getString(R.string.reboot_dialog_code_updated)
            RebootReason.NONE -> return
        }
        showInfoDialog(
            title = app.getString(R.string.reboot_dialog_title),
            message = message,
        )
    }

    private fun showInfoDialog(title: String, message: String) {
        if (isFinishing || isDestroyed) return
        activeDialog?.dismiss()
        activeDialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(applicationContext.getString(R.string.ok_got_it), null)
            .show()
    }

    private fun openDiagnostics() {
        startActivity(Intent(this, DiagnosticsActivity::class.java))
    }

    // ------------------------------------------------------------------ 日志等级

    private fun renderLogLevel() {
        val level = ConfigStore.readLogLevel(applicationContext)
        textLogLevelValue.text = shortLogLevelLabel(level)
    }

    private fun shortLogLevelLabel(level: LogLevel): String {
        val app = applicationContext
        return when (level) {
            LogLevel.OFF -> app.getString(R.string.log_level_short_off)
            LogLevel.ERROR -> app.getString(R.string.log_level_short_error)
            LogLevel.INFO -> app.getString(R.string.log_level_short_info)
            LogLevel.DEBUG -> app.getString(R.string.log_level_short_debug)
        }
    }

    private fun fullLogLevelLabel(level: LogLevel): String {
        val app = applicationContext
        return when (level) {
            LogLevel.OFF -> app.getString(R.string.log_level_off)
            LogLevel.ERROR -> app.getString(R.string.log_level_error)
            LogLevel.INFO -> app.getString(R.string.log_level_info)
            LogLevel.DEBUG -> app.getString(R.string.log_level_debug)
        }
    }

    private fun showLogLevelDialog() {
        val app = applicationContext
        val levels = listOf(LogLevel.ERROR, LogLevel.OFF, LogLevel.INFO, LogLevel.DEBUG)
        val labels = levels.map { fullLogLevelLabel(it) }.toTypedArray()
        val current = levels.indexOf(ConfigStore.readLogLevel(app)).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle(app.getString(R.string.label_log_level))
            .setSingleChoiceItems(labels, current) { dialog, which ->
                dialog.dismiss()
                val chosen = levels[which]
                diagExecutor.execute {
                    val synced = ConfigStore.writeLogLevel(app, chosen)
                    if (synced) {
                        // 立刻催促 system_server 按新日志等级生效，无需重启
                        Activation.probeSystemSide(app)
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        renderLogLevel()
                        toast(app.getString(R.string.log_level_updated_toast, shortLogLevelLabel(chosen)))
                    }
                }
            }
            .setNegativeButton(app.getString(R.string.cancel), null)
            .show()
    }

    // ------------------------------------------------------------------ 桌面图标

    private val launcherComponent: ComponentName
        get() = ComponentName(Const.MODULE_PACKAGE, "${Const.MODULE_PACKAGE}.Launcher")

    private fun isLauncherIconShown(): Boolean = runCatching {
        packageManager.getComponentEnabledSetting(launcherComponent) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }.getOrDefault(true)

    private fun setLauncherIcon(shown: Boolean) {
        if (isLauncherIconShown() == shown) return
        runCatching {
            packageManager.setComponentEnabledSetting(
                launcherComponent,
                if (shown) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }.onFailure { toast("cannot change launcher icon: ${it.message}") }
    }

    // ------------------------------------------------------------------ 语言

    private fun renderLanguage() {
        textLanguageValue.text = LocaleHelper.labelOf(applicationContext, LocaleHelper.currentTag(this))
        textLanguageValue.alpha = if (LocaleHelper.isSupported) 1f else 0.5f
    }

    private fun showLanguageDialog() {
        if (!LocaleHelper.isSupported) {
            toast(applicationContext.getString(R.string.language_unsupported))
            return
        }
        val app = applicationContext
        val tags = LocaleHelper.options
        val labels = tags.map { LocaleHelper.labelOf(app, it) }.toTypedArray()
        val current = tags.indexOf(LocaleHelper.currentTag(this)).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(app.getString(R.string.label_language))
            .setSingleChoiceItems(labels, current) { dialog, which ->
                dialog.dismiss()
                LocaleHelper.apply(this, tags[which])
                renderAfterLocaleChange()
            }
            .setNegativeButton(app.getString(R.string.cancel), null)
            .show()
    }

    private fun renderAfterLocaleChange() {
        renderStaticTexts()
        renderLogLevel()
        renderLanguage()
        scheduleRefresh(runSelfCheck = false)
        statusHandler.removeCallbacksAndMessages(LOCALE_REFRESH_TOKEN)
        statusHandler.postAtTime(
            {
                renderStaticTexts()
                renderLogLevel()
                renderLanguage()
                scheduleRefresh(runSelfCheck = false)
            },
            LOCALE_REFRESH_TOKEN,
            SystemClock.uptimeMillis() + LOCALE_REFRESH_DELAY_MS,
        )
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private companion object {
        const val UNKNOWN_TIMEOUT_MS = 1_500L
        const val LOCALE_REFRESH_DELAY_MS = 300L
        val LOCALE_REFRESH_TOKEN = Any()
        val TIMEOUT_TOKEN = Any()

        /** 每个应用进程会话自动申请一次缺失作用域，避免界面往返时重复刷通知栏 */
        val autoScopeRequestedThisProcess = AtomicBoolean(false)

        /** 记录本次进程会话内已弹窗提示过的重启原因，避免每次返回主页重复打断操作 */
        @Volatile
        var lastPromptedRebootReason: RebootReason = RebootReason.NONE
    }
}
