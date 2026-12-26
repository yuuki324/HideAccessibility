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

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import app.hide.accessibility.BuildConfig
import app.hide.accessibility.Const
import app.hide.accessibility.R
import app.hide.accessibility.data.ConfigStore
import app.hide.accessibility.utils.Activation
import app.hide.accessibility.utils.Activation.SelfCheckVerdict
import app.hide.accessibility.utils.LocaleHelper
import io.github.libxposed.service.HookedTarget
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主界面：激活状态、系统自检、入口。
 *
 * 所有跨进程诊断与自检读取均在后台单线程执行器（[diagExecutor]）中运行，避免阻塞主线程造成掉帧或 ANR。
 */
class MainActivity : BaseActivity() {

    private lateinit var statusTitle: TextView
    private lateinit var statusFramework: TextView
    private lateinit var statusModule: TextView
    private lateinit var statusSystem: TextView
    private lateinit var statusServer: TextView
    private lateinit var switchHideIcon: Switch
    private lateinit var languageRow: TextView

    private lateinit var buttonApps: Button
    private lateinit var buttonCopyDiag: Button
    private lateinit var linkProject: TextView
    private lateinit var textAttribution: TextView
    private lateinit var labelSelfCheck: TextView
    private lateinit var labelAccessibility: TextView
    private lateinit var labelSettings: TextView
    private lateinit var labelProbe: TextView
    private lateinit var labelHideIcon: TextView
    private lateinit var labelLanguageRow: TextView
    private lateinit var warningReboot: TextView

    private val statusHandler = Handler(Looper.getMainLooper())
    private val diagExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ha-diagnostics").apply { isDaemon = true }
    }
    private val selfCheckRunning = AtomicBoolean(false)
    private var unsubscribeActivation: (() -> Unit)? = null

    private var lastProbe: Activation.ProbeReport? = null
    private var lastSystemTarget: Activation.SystemTargetInfo? = null
    private var lastVerdict: SelfCheckVerdict = SelfCheckVerdict.INCONCLUSIVE

    private data class SelfCheckPanelSnapshot(
        val probe: Activation.ProbeReport,
        val systemTarget: Activation.SystemTargetInfo,
        val installedAfterBoot: Boolean,
        val appSideBlockedCount: Int,
        val managerText: String,
        val secureText: String,
    )

    override fun onCreate() {
        setContentView(R.layout.activity_main)

        statusTitle = findViewById(R.id.status_title)
        statusFramework = findViewById(R.id.status_framework)
        statusModule = findViewById(R.id.status_module)
        statusSystem = findViewById(R.id.status_system)
        statusServer = findViewById(R.id.status_server)
        switchHideIcon = findViewById(R.id.switch_hide_icon)

        buttonApps = findViewById(R.id.button_apps)
        buttonCopyDiag = findViewById(R.id.button_copy_diag)
        linkProject = findViewById(R.id.link_project)
        textAttribution = findViewById(R.id.text_attribution)
        labelSelfCheck = findViewById(R.id.label_self_check)
        labelAccessibility = findViewById(R.id.label_accessibility)
        labelSettings = findViewById(R.id.label_settings)
        labelProbe = findViewById(R.id.label_probe)
        labelHideIcon = findViewById(R.id.label_hide_icon)
        labelLanguageRow = findViewById(R.id.label_language_row)
        warningReboot = findViewById(R.id.warning_reboot)

        renderTexts()

        buttonApps.setOnClickListener { openApps() }
        buttonCopyDiag.setOnClickListener { copyDiagnostics() }
        linkProject.setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PROJECT_URL))) }
                .onFailure { toast("cannot open browser") }
        }
        languageRow = findViewById(R.id.text_language_value)
        renderLanguage()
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
                    if (reloaded) scheduleDiagnosticsRefresh(runSelfCheck = true)
                }
            }
            scheduleDiagnosticsRefresh(runSelfCheck = service != null)
        }
    }

    override fun onResume() {
        super.onResume()
        renderTexts()
        switchHideIcon.isChecked = isLauncherIconShown().not()

        statusHandler.removeCallbacksAndMessages(TIMEOUT_TOKEN)
        statusHandler.postAtTime(
            { scheduleDiagnosticsRefresh(runSelfCheck = false) },
            TIMEOUT_TOKEN,
            SystemClock.uptimeMillis() + UNKNOWN_TIMEOUT_MS,
        )
        scheduleDiagnosticsRefresh(runSelfCheck = true)
    }

    override fun onPause() {
        statusHandler.removeCallbacksAndMessages(TIMEOUT_TOKEN)
        super.onPause()
    }

    override fun onDestroy() {
        unsubscribeActivation?.invoke()
        unsubscribeActivation = null
        statusHandler.removeCallbacksAndMessages(null)
        diagExecutor.shutdownNow()
        super.onDestroy()
    }

    /**
     * 在后台线程采集探针、系统目标进程与实测无障碍读数，可选顺带执行端到端自检。
     */
    private fun scheduleDiagnosticsRefresh(runSelfCheck: Boolean) {
        if (isFinishing || isDestroyed) return
        runCatching {
            diagExecutor.execute {
                val snapshot = collectPanelSnapshot()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    applySnapshot(snapshot)
                }

                if (runSelfCheck && selfCheckRunning.compareAndSet(false, true)) {
                    try {
                        val verdict = Activation.runSelfCheck(applicationContext)
                        val afterSnapshot = collectPanelSnapshot()
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            lastVerdict = verdict
                            applySnapshot(afterSnapshot)
                        }
                    } finally {
                        selfCheckRunning.set(false)
                    }
                }
            }
        }
    }

    private fun collectPanelSnapshot(): SelfCheckPanelSnapshot {
        val ctx = applicationContext
        val svc = Activation.current()
        val probe = Activation.probeReport(ctx)
        val sysTarget = Activation.querySystemServerTarget(svc)
        val installedAfterBoot = Activation.installedAfterBoot(ctx)
        val appBlockedCount = ConfigStore.read(ctx).size

        val am = Activation.freshAccessibilityManager(ctx)
        val managerText = if (am == null) {
            "AccessibilityManager unavailable"
        } else {
            buildString {
                append("isEnabled: ").append(am.isEnabled).append('\n')
                val list = runCatching {
                    am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                }.getOrDefault(emptyList())
                list.map { it.id }
                    .sorted()
                    .forEach { append("service: ").append(it).append('\n') }
                append("touchExplorationEnabled: ").append(am.isTouchExplorationEnabled)
            }
        }

        val secureText = buildString {
            append("accessibility_enabled: ")
            append(Activation.readSecureDirect(ctx, Settings.Secure.ACCESSIBILITY_ENABLED) ?: "<null>")
            append('\n')
            append("touch_exploration_enabled: ")
            append(Activation.readSecureDirect(ctx, Settings.Secure.TOUCH_EXPLORATION_ENABLED) ?: "<null>")
            append('\n')
            append("enabled_accessibility_services:\n")
            val services = Activation.readSecureDirect(ctx, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            if (services.isNullOrEmpty()) {
                append("  <empty>")
            } else {
                services.split(':')
                    .filter { it.isNotBlank() }
                    .sorted()
                    .joinTo(this, separator = "\n") { "  $it" }
            }
        }

        return SelfCheckPanelSnapshot(
            probe = probe,
            systemTarget = sysTarget,
            installedAfterBoot = installedAfterBoot,
            appSideBlockedCount = appBlockedCount,
            managerText = managerText,
            secureText = secureText,
        )
    }

    private fun applySnapshot(snapshot: SelfCheckPanelSnapshot) {
        lastProbe = snapshot.probe
        lastSystemTarget = snapshot.systemTarget

        val svc = Activation.current()
        val hasScope = svc != null && Activation.hasSystemScope(svc)
        renderStatus(Activation.state, hasScope, snapshot.probe, snapshot.systemTarget)

        // 若热重载已将 system_server 更新到当前版本，不再误弹“需重启手机”横幅
        val serverUpToDate = (snapshot.probe.answered && snapshot.probe.versionCode == BuildConfig.VERSION_CODE) ||
            (snapshot.systemTarget.found &&
                snapshot.systemTarget.state == HookedTarget.State.UP_TO_DATE &&
                snapshot.systemTarget.loadedVersionCode == BuildConfig.VERSION_CODE.toLong())

        val needRebootWarning = snapshot.installedAfterBoot && !serverUpToDate
        warningReboot.visibility = if (needRebootWarning) View.VISIBLE else View.GONE
        if (needRebootWarning) {
            warningReboot.text = applicationContext.getString(
                if (snapshot.probe.answered || snapshot.systemTarget.found) {
                    R.string.warning_need_reboot_loaded
                } else {
                    R.string.warning_need_reboot
                },
            )
        }

        findViewById<TextView>(R.id.check_accessibility).text = snapshot.managerText
        findViewById<TextView>(R.id.check_settings).text = snapshot.secureText
        findViewById<TextView>(R.id.check_probe).text = describeProbe(
            snapshot.probe,
            snapshot.systemTarget,
            snapshot.appSideBlockedCount,
        )
    }

    private fun renderTexts() {
        val app = applicationContext
        buttonApps.text = app.getString(R.string.button_manage_apps)
        buttonCopyDiag.text = app.getString(R.string.button_copy_diagnostics)
        linkProject.text = app.getString(R.string.link_project)
        textAttribution.text = app.getString(R.string.about_attribution)
        labelSelfCheck.text = app.getString(R.string.group_self_check)
        labelAccessibility.text = app.getString(R.string.label_accessibility_state)
        labelSettings.text = app.getString(R.string.label_settings_secure)
        labelProbe.text = app.getString(R.string.label_system_server_side)
        labelHideIcon.text = app.getString(R.string.switch_hide_icon)
        labelLanguageRow.text = app.getString(R.string.label_language)

        statusModule.text = app.getString(R.string.status_module, BuildConfig.VERSION_NAME)
        statusSystem.text = app.getString(
            R.string.status_system,
            "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) ${Build.DISPLAY}",
        )
    }

    private fun renderStatus(
        state: Activation.State,
        hasScope: Boolean,
        probe: Activation.ProbeReport,
        sysTarget: Activation.SystemTargetInfo,
    ) {
        val service = Activation.current()
        val app = applicationContext
        when (state) {
            Activation.State.UNKNOWN -> {
                statusTitle.text = app.getString(R.string.status_checking)
                statusTitle.setTextColor(getColor(R.color.text_secondary))
            }
            Activation.State.ACTIVE -> when {
                !hasScope -> {
                    statusTitle.text = app.getString(R.string.status_scope_missing)
                    statusTitle.setTextColor(getColor(R.color.warn))
                }
                !probe.answered && sysTarget.found -> {
                    // 框架明确报告模块已注入 system_server，但探针却收不到回应：说明 Settings 钩子被其他底层模块覆盖或定制系统改道
                    statusTitle.text = app.getString(R.string.status_hook_intercepted)
                    statusTitle.setTextColor(getColor(R.color.warn))
                }
                !probe.answered -> {
                    statusTitle.text = app.getString(R.string.status_server_unreachable)
                    statusTitle.setTextColor(getColor(R.color.warn))
                }
                !probe.hookHealthy -> {
                    statusTitle.text = app.getString(R.string.status_hook_failed)
                    statusTitle.setTextColor(getColor(R.color.warn))
                }
                lastVerdict == SelfCheckVerdict.PARTIAL_AMS_EXPOSED ||
                    (probe.transportOverridden && lastVerdict != SelfCheckVerdict.EFFECTIVE) -> {
                    statusTitle.text = app.getString(R.string.status_partial_conflict)
                    statusTitle.setTextColor(getColor(R.color.warn))
                }
                lastVerdict == SelfCheckVerdict.PARTIAL_SETTINGS_EXPOSED ||
                    lastVerdict == SelfCheckVerdict.NOT_EFFECTIVE -> {
                    statusTitle.text = app.getString(R.string.status_self_check_failed)
                    statusTitle.setTextColor(getColor(R.color.warn))
                }
                else -> {
                    statusTitle.text = app.getString(R.string.status_activated)
                    statusTitle.setTextColor(getColor(R.color.ok))
                }
            }
            Activation.State.INACTIVE -> {
                statusTitle.text = app.getString(R.string.status_not_activated)
                statusTitle.setTextColor(getColor(R.color.warn))
            }
        }

        statusFramework.text = if (service == null) {
            app.getString(R.string.status_framework, "-", "-", 0)
        } else {
            app.getString(R.string.status_framework, service.frameworkName, service.frameworkVersion, service.apiVersion)
        }

        statusServer.text = when {
            probe.answered -> app.getString(
                R.string.label_server_state,
                app.getString(R.string.server_loaded, probe.pid ?: -1),
            )
            sysTarget.found -> app.getString(
                R.string.label_server_state,
                app.getString(R.string.server_injected_no_probe, sysTarget.pid ?: -1),
            )
            else -> app.getString(
                R.string.label_server_state,
                app.getString(R.string.server_not_loaded),
            )
        }
    }

    private fun describeProbe(
        probe: Activation.ProbeReport,
        sysTarget: Activation.SystemTargetInfo,
        appSideCount: Int,
    ): String {
        val app = applicationContext
        if (!probe.answered) {
            return if (sysTarget.found) {
                app.getString(
                    R.string.probe_injected_but_no_answer,
                    sysTarget.pid ?: -1,
                    sysTarget.state?.name ?: "-",
                )
            } else {
                app.getString(R.string.probe_no_answer)
            }
        }

        return buildString {
            val divider = "\n$DIVIDER\n"

            var hookLines = 0
            probe.addClientStatus?.let {
                append(app.getString(R.string.probe_hook_add_client, hookStatusText(it))).append('\n')
                hookLines++
            }
            probe.serviceListStatus?.let {
                append(app.getString(R.string.probe_hook_service_list, hookStatusText(it))).append('\n')
                hookLines++
            }
            probe.transportStatus?.let {
                append(app.getString(R.string.probe_hook_transport, hookStatusText(it))).append('\n')
                hookLines++
            }
            probe.settingsProviderStatus?.let {
                append(app.getString(R.string.probe_hook_settings_provider, hookStatusText(it))).append('\n')
                hookLines++
            }
            if (probe.transportOverridden) {
                append(app.getString(R.string.probe_transport_overridden)).append('\n')
                hookLines++
            }

            val status = buildString {
                probe.pid?.let {
                    append(app.getString(R.string.probe_pid, it)).append('\n')
                }
                probe.blockedCount?.let {
                    append(app.getString(R.string.probe_blocked, it)).append('\n')
                    append(app.getString(R.string.probe_list_compare, appSideCount, it)).append('\n')
                    if (appSideCount != it) {
                        append(app.getString(R.string.probe_list_out_of_sync)).append('\n')
                    }
                }
                if (probe.queries != null || probe.hits != null) {
                    append(app.getString(R.string.probe_counters, probe.queries ?: 0L, probe.hits ?: 0L)).append('\n')
                }
                probe.resolver?.takeIf { it.isNotBlank() }?.let {
                    append(app.getString(R.string.probe_resolver, it)).append('\n')
                }
                probe.resolverError?.takeIf { it.isNotBlank() }?.let {
                    append("resolverError: ").append(it).append('\n')
                }
            }
            if (hookLines > 0 && status.isNotEmpty()) append(divider)
            append(status)
            if (status.isNotEmpty()) append(divider)

            append(app.getString(R.string.probe_line_raw)).append('\n')
            append(probe.raw ?: "")
        }
    }

    private fun hookStatusText(status: String): String {
        val app = applicationContext
        return when {
            status == "ok" -> app.getString(R.string.hook_status_ok)
            status == "pending" -> app.getString(R.string.hook_status_unknown)
            status.startsWith("call(") || status.startsWith("query(") -> app.getString(R.string.hook_status_ok)
            status.contains("MISSING") -> app.getString(R.string.hook_status_missing)
            status.contains("FAILED") -> app.getString(R.string.hook_status_failed)
            status.contains("not found") -> app.getString(R.string.hook_status_class_missing)
            status.contains("not installed") -> app.getString(R.string.hook_status_failed)
            else -> status
        }
    }

    private fun copyDiagnostics() {
        val app = applicationContext
        val service = Activation.current()
        val probe = lastProbe ?: Activation.probeReport(this)
        val sysTarget = lastSystemTarget ?: Activation.querySystemServerTarget(service)
        lastProbe = probe
        lastSystemTarget = sysTarget

        val uptimeSeconds = SystemClock.elapsedRealtime() / 1000
        val text = buildString {
            append("HideAccessibility ").append(BuildConfig.VERSION_NAME)
            append(" (versionCode ").append(BuildConfig.VERSION_CODE).append(")\n")
            append("Android ").append(Build.VERSION.RELEASE)
            append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("Build: ").append(Build.DISPLAY).append('\n')
            append("Fingerprint: ").append(Build.FINGERPRINT).append('\n')
            append("Framework: ")
            if (service == null) {
                append("not connected")
            } else {
                append(service.frameworkName).append(' ')
                    .append(service.frameworkVersion).append(" (API ").append(service.apiVersion).append(')')
            }
            append('\n')
            append("Scope system/android: ")
                .append(service != null && Activation.hasSystemScope(service)).append('\n')
            append("Config channel: ").append(ConfigStore.channelState).append('\n')
            append("Framework target (system_server): ")
            if (!sysTarget.queried) {
                append("not queried\n")
            } else if (!sysTarget.found) {
                append("NOT IN RUNNING TARGETS\n")
            } else {
                append("found (proc=").append(sysTarget.processName ?: "?")
                    .append(", pid=").append(sysTarget.pid ?: -1)
                    .append(", state=").append(sysTarget.state?.name ?: "?")
                    .append(", loadedVersion=").append(sysTarget.loadedVersionCode ?: -1L)
                    .append(")\n")
            }
            append("Uptime: ").append(uptimeSeconds / 3600).append("h ")
                .append(uptimeSeconds % 3600 / 60).append("m\n")
            append("Installed after boot: ").append(Activation.installedAfterBoot(this@MainActivity)).append('\n')
            append("Hidden list (app side): ").append(ConfigStore.read(this@MainActivity).size)
                .append(" package(s)\n")
            append("system_server probe: ").append(if (probe.answered) "answered" else "NO ANSWER").append('\n')
            if (probe.answered) {
                append("  probeVia=").append(probe.probeVia ?: "-").append('\n')
                append("  serverVersionCode=").append(probe.versionCode ?: -1).append('\n')
                append("  hook=").append(probe.hook ?: "-").append('\n')
                append("  pid=").append(probe.pid ?: -1).append('\n')
                append("  blockedCount=").append(probe.blockedCount ?: 0).append('\n')
                append("  blockedSelf=").append(if (probe.blockedSelf) 1 else 0).append('\n')
                append("  queries=").append(probe.queries ?: 0L)
                    .append(" hits=").append(probe.hits ?: 0L).append('\n')
                append("  resolver=").append(probe.resolver ?: "-").append('\n')
                probe.resolverError?.let { append("  resolverError=").append(it).append('\n') }
            } else {
                append("  (Settings probe did not answer; check Framework target above for injection vs hook conflict)\n")
            }
            append("self-check verdict: ").append(lastVerdict.name).append('\n')
        }

        val clipboard = getSystemService(ClipboardManager::class.java)
        if (clipboard == null) {
            toast(app.getString(R.string.diag_copy_failed, "clipboard unavailable"))
            return
        }
        runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText("HideAccessibility diagnostics", text))
        }.onSuccess {
            toast(app.getString(R.string.diag_copied))
        }.onFailure {
            toast(app.getString(R.string.diag_copy_failed, it.message ?: ""))
        }
    }

    private fun openApps() {
        val service = Activation.current()
        when {
            service == null -> toast(getString(R.string.status_not_activated))
            !Activation.hasSystemScope(service) -> toast(getString(R.string.status_scope_missing))
            else -> startActivity(Intent(this, AppsActivity::class.java))
        }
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
        languageRow.text = LocaleHelper.labelOf(applicationContext, LocaleHelper.currentTag(this))
        languageRow.alpha = if (LocaleHelper.isSupported) 1f else 0.5f
    }

    private fun showLanguageDialog() {
        if (!LocaleHelper.isSupported) {
            toast(getString(R.string.language_unsupported))
            return
        }
        val app = applicationContext
        val tags = LocaleHelper.options
        val labels = tags.map { LocaleHelper.labelOf(app, it) }.toTypedArray()
        val current = tags.indexOf(LocaleHelper.currentTag(this)).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.label_language)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                dialog.dismiss()
                LocaleHelper.apply(this, tags[which])
                renderAfterLocaleChange()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun renderAfterLocaleChange() {
        renderTexts()
        renderLanguage()
        scheduleDiagnosticsRefresh(runSelfCheck = false)
        statusHandler.removeCallbacksAndMessages(LOCALE_REFRESH_TOKEN)
        statusHandler.postAtTime(
            {
                renderTexts()
                renderLanguage()
                scheduleDiagnosticsRefresh(runSelfCheck = false)
            },
            LOCALE_REFRESH_TOKEN,
            SystemClock.uptimeMillis() + LOCALE_REFRESH_DELAY_MS,
        )
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private companion object {
        const val PROJECT_URL = "https://github.com/yuuki324/HideAccessibility"
        val DIVIDER = "—".repeat(28)
        const val UNKNOWN_TIMEOUT_MS = 1_500L
        const val LOCALE_REFRESH_DELAY_MS = 300L
        val LOCALE_REFRESH_TOKEN = Any()
        val TIMEOUT_TOKEN = Any()
    }
}
