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

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import app.hide.accessibility.BuildConfig
import app.hide.accessibility.data.ConfigStore
import app.hide.accessibility.utils.Activation.SelfCheckVerdict
import io.github.libxposed.service.HookedTarget

/**
 * 主页与「状态自检与故障诊断」子页面共享的状态快照模型与诊断文本生成器。
 */
data class DiagnosticsSnapshot(
    val activationState: Activation.State,
    val hasScope: Boolean,
    val configChannelError: Boolean,
    val probe: Activation.ProbeReport,
    val systemTarget: Activation.SystemTargetInfo,
    val installedAfterBoot: Boolean,
    val apkLastUpdateTimeMs: Long,
    val appSideBlockedCount: Int,
    val verdict: SelfCheckVerdict,
    val amEnabled: Boolean,
    val amServiceCount: Int,
    val touchExplorationEnabled: Boolean,
    val secureAccessibilityEnabled: Boolean,
    val secureServicesCount: Int,
    val rawManagerText: String,
    val rawSecureText: String,
) {
    enum class RebootReason {
        /** 无需重启 */
        NONE,
        /** 模块已启用并具备系统作用域，但 system_server 尚未加载（首次激活或开机后才勾选/授权作用域） */
        FIRST_LOAD_PENDING,
        /** 模块在开机后安装或覆盖更新过（含同 versionCode 覆盖包），且 system_server 内仍是旧代码 */
        CODE_UPDATED,
    }

    /** `system_server` 内运行的代码是否落后于当前已安装 APK */
    val isServerCodeOutdated: Boolean
        get() {
            if (systemTarget.found && (
                    systemTarget.state == HookedTarget.State.STALE ||
                        systemTarget.state == HookedTarget.State.FAILED ||
                        (systemTarget.loadedVersionCode != null &&
                            systemTarget.loadedVersionCode != BuildConfig.VERSION_CODE.toLong())
                    )
            ) {
                return true
            }
            if (probe.answered) {
                if (probe.versionCode != null && probe.versionCode != BuildConfig.VERSION_CODE) return true
                if (probe.versionName != null && probe.versionName != BuildConfig.VERSION_NAME) return true
                val loadedAt = probe.loadedAtMs
                if (loadedAt != null && apkLastUpdateTimeMs > loadedAt + 2_000L) {
                    return true
                }
                if (loadedAt == null && installedAfterBoot) {
                    return true
                }
            } else if (installedAfterBoot) {
                return true
            }
            return false
        }

    /** 当前是否需要提醒用户重启手机及具体原因 */
    val rebootReason: RebootReason
        get() {
            if (activationState != Activation.State.ACTIVE || !hasScope) return RebootReason.NONE
            val serverLoaded = probe.answered || systemTarget.found
            if (!serverLoaded) return RebootReason.FIRST_LOAD_PENDING
            if (isServerCodeOutdated) return RebootReason.CODE_UPDATED
            return RebootReason.NONE
        }

    /** 是否需要展示重启提示横幅 */
    val needRebootWarning: Boolean
        get() = rebootReason != RebootReason.NONE

    /** 全部核心链路是否健康就绪 */
    val isOverallHealthy: Boolean
        get() {
            if (activationState != Activation.State.ACTIVE || !hasScope) return false
            if (configChannelError) return false
            if (!probe.answered || !probe.hookHealthy) return false
            if (verdict == SelfCheckVerdict.PARTIAL_AMS_EXPOSED ||
                verdict == SelfCheckVerdict.PARTIAL_SETTINGS_EXPOSED ||
                verdict == SelfCheckVerdict.NOT_EFFECTIVE
            ) {
                return false
            }
            if (probe.transportOverridden && verdict != SelfCheckVerdict.EFFECTIVE) return false
            return true
        }

    companion object {

        fun collect(context: Context, verdict: SelfCheckVerdict): DiagnosticsSnapshot {
            val appCtx = context.applicationContext
            val svc = Activation.current()
            val state = Activation.state
            val probe = Activation.probeReport(appCtx)
            val sysTarget = Activation.querySystemServerTarget(svc)
            val hasScope = svc != null &&
                Activation.hasSystemScope(svc, serverAlreadyLoaded = probe.answered || sysTarget.found)
            val installedAfterBoot = Activation.installedAfterBoot(appCtx)
            val apkUpdatedAt = Activation.apkLastUpdateTimeMs(appCtx)
            val appBlockedCount = ConfigStore.read(appCtx).size

            val am = Activation.freshAccessibilityManager(appCtx)
            var amEnabled = false
            var amServiceCount = 0
            var touchEnabled = false
            val rawManagerText = if (am == null) {
                "AccessibilityManager unavailable"
            } else {
                amEnabled = am.isEnabled
                touchEnabled = am.isTouchExplorationEnabled
                val list = runCatching {
                    am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                }.getOrDefault(emptyList())
                amServiceCount = list.size
                buildString {
                    append("isEnabled: ").append(amEnabled).append('\n')
                    list.map { it.id }
                        .sorted()
                        .forEach { append("service: ").append(it).append('\n') }
                    append("touchExplorationEnabled: ").append(touchEnabled)
                }
            }

            val rawEnabled = Activation.readSecureDirect(appCtx, Settings.Secure.ACCESSIBILITY_ENABLED)
            val rawTouch = Activation.readSecureDirect(appCtx, Settings.Secure.TOUCH_EXPLORATION_ENABLED)
            val rawServices = Activation.readSecureDirect(appCtx, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            val serviceItems = rawServices?.split(':')?.filter { it.isNotBlank() }?.sorted().orEmpty()
            val secureEnabled = rawEnabled == "1" || serviceItems.isNotEmpty()
            if (rawTouch == "1") touchEnabled = true

            val rawSecureText = buildString {
                append("accessibility_enabled: ").append(rawEnabled ?: "<null>").append('\n')
                append("touch_exploration_enabled: ").append(rawTouch ?: "<null>").append('\n')
                append("enabled_accessibility_services:\n")
                if (serviceItems.isEmpty()) {
                    append("  <empty>")
                } else {
                    serviceItems.joinTo(this, separator = "\n") { "  $it" }
                }
            }

            return DiagnosticsSnapshot(
                activationState = state,
                hasScope = hasScope,
                configChannelError = state == Activation.State.ACTIVE && ConfigStore.hasChannelError,
                probe = probe,
                systemTarget = sysTarget,
                installedAfterBoot = installedAfterBoot,
                apkLastUpdateTimeMs = apkUpdatedAt,
                appSideBlockedCount = appBlockedCount,
                verdict = verdict,
                amEnabled = amEnabled,
                amServiceCount = amServiceCount,
                touchExplorationEnabled = touchEnabled,
                secureAccessibilityEnabled = secureEnabled,
                secureServicesCount = serviceItems.size,
                rawManagerText = rawManagerText,
                rawSecureText = rawSecureText,
            )
        }

        fun buildDiagnosticReport(context: Context, snap: DiagnosticsSnapshot): String {
            val service = Activation.current()
            val uptimeSeconds = SystemClock.elapsedRealtime() / 1000
            val exportedAt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", java.util.Locale.US)
                .format(java.util.Date())
            return buildString {
                append("HideAccessibility ").append(BuildConfig.VERSION_NAME)
                append(" (versionCode ").append(BuildConfig.VERSION_CODE).append(")\n")
                append("Exported at: ").append(exportedAt).append('\n')
                append("Android ").append(Build.VERSION.RELEASE)
                append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
                append("Build: ").append(Build.DISPLAY).append('\n')
                append("Fingerprint: ").append(Build.FINGERPRINT).append('\n')
                append("Framework: ")
                if (service == null) {
                    append("not connected")
                } else {
                    append(service.frameworkName).append(' ')
                        .append(service.frameworkVersion)
                        .append(" (API ").append(service.apiVersion).append(')')
                }
                append('\n')
                append("Scope system/android: ").append(snap.hasScope).append('\n')
                append("Config channel: ").append(ConfigStore.channelState).append('\n')
                append("Log level (app): ").append(ConfigStore.readLogLevel(context).name).append('\n')
                append("Framework target (system_server): ")
                if (!snap.systemTarget.queried) {
                    append("not queried\n")
                } else if (!snap.systemTarget.found) {
                    append("NOT IN RUNNING TARGETS\n")
                } else {
                    append("found (proc=").append(snap.systemTarget.processName ?: "?")
                        .append(", pid=").append(snap.systemTarget.pid ?: -1)
                        .append(", state=").append(snap.systemTarget.state?.name ?: "?")
                        .append(", loadedVersion=").append(snap.systemTarget.loadedVersionCode ?: -1L)
                        .append(")\n")
                }
                append("Uptime: ").append(uptimeSeconds / 3600).append("h ")
                    .append(uptimeSeconds % 3600 / 60).append("m\n")
                append("Installed after boot: ").append(snap.installedAfterBoot).append('\n')
                append("Reboot reason: ").append(snap.rebootReason.name).append('\n')
                append("Hidden list (app side): ").append(snap.appSideBlockedCount).append(" package(s)\n")
                append("system_server probe: ").append(if (snap.probe.answered) "answered" else "NO ANSWER").append('\n')
                if (snap.probe.answered) {
                    append("  probeVia=").append(snap.probe.probeVia ?: "-").append('\n')
                    append("  serverVersionCode=").append(snap.probe.versionCode ?: -1).append('\n')
                    append("  serverVersionName=").append(snap.probe.versionName ?: "-").append('\n')
                    append("  serverLoadedAt=").append(snap.probe.loadedAtMs ?: 0L).append('\n')
                    append("  logLevel=").append(snap.probe.logLevel ?: "-").append('\n')
                    append("  hook=").append(snap.probe.hook ?: "-").append('\n')
                    append("  pid=").append(snap.probe.pid ?: -1).append('\n')
                    append("  blockedCount=").append(snap.probe.blockedCount ?: 0).append('\n')
                    append("  blockedSelf=").append(if (snap.probe.blockedSelf) 1 else 0).append('\n')
                    append("  queries=").append(snap.probe.queries ?: 0L)
                        .append(" hits=").append(snap.probe.hits ?: 0L).append('\n')
                    append("  resolver=").append(snap.probe.resolver ?: "-").append('\n')
                    snap.probe.resolverError?.let { append("  resolverError=").append(it).append('\n') }
                }
                append("self-check verdict: ").append(snap.verdict.name).append('\n')
                append("\n--- AccessibilityManager (current app view) ---\n")
                append(snap.rawManagerText).append('\n')
                append("\n--- Settings.Secure (current app view) ---\n")
                append(snap.rawSecureText).append('\n')
            }
        }
    }
}
