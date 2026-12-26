# HideAccessibility

Make selected apps believe accessibility is turned off on this device.

The module intercepts the accessibility-state read paths inside `system_server` and decides
whether to report a false state, based on the **Binder caller**: the system's own
accessibility features and any app you did not select are unaffected.

**English** | [简体中文](README.md)

[![Build](https://github.com/yuuki324/HideAccessibility/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/yuuki324/HideAccessibility/actions/workflows/build.yml)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

> **This is not the upstream project — it is a derivative work of it.** It is a libxposed
> API 102 port of [Nitsuya/DoNotTryAccessibility](https://github.com/Nitsuya/DoNotTryAccessibility):
> the package name, app name and version line are independent, the framework layer was moved
> from the legacy Xposed API + YukiHookAPI to libxposed API 102, and the UI and business logic
> were largely restructured.
>
> **Authorship and copyright**: the original author is **Nitsuya**. This project was written
> after reading the upstream source and adopts parts of its architecture, so under the
> upstream **GPL-3.0** license this project is released under GPL-3.0 as well. The upstream
> copyright and the scope of derivation are recorded in [`NOTICE`](NOTICE), and every source
> file keeps a dual copyright header.
>
> **Maintainer**: [@yuuki324](https://github.com/yuuki324).
>
> **Why the upstream author is not in the Contributors list**: this repository was created
> fresh rather than forked from upstream, so its git history contains none of the upstream
> commits and GitHub counts only this repository's committers. That is a difference in how
> history is recorded — it does **not** mean attribution is missing: the upstream copyright is
> stated in the source headers, `NOTICE` and above. Thanks to the original author for their work.

## Features

- **Per-app accessibility hiding.** When a selected app calls `AccessibilityManager.isEnabled()`,
  `isTouchExplorationEnabled()` or `getEnabledAccessibilityServiceList()`, or reads
  `Settings.Secure.ACCESSIBILITY_ENABLED`, `ENABLED_ACCESSIBILITY_SERVICES` or
  `TOUCH_EXPLORATION_ENABLED` (via `GET_secure`, `LIST_secure` or `ContentResolver.query`), it
  gets "accessibility is off".
- **Only external callers see a false state.** Decisions use the full `Binder.getCallingUid()`
  (supporting multi-user, Work Profile, dual apps / app cloners and Private Space) while
  short-circuiting `system_server`'s own internal calls.
- **Non-destructive dual-channel self-check & layered diagnostics UI.** The home screen shows a
  plain-language status verdict and three glanceable metrics, while the dedicated "Self-check &
  diagnostics" sub-page translates each interception layer into a human-readable checklist (with
  raw probe output collapsed by default and full `.txt` diagnostic report export) and pinpoints Zygisk
  hook conflicts (e.g. `HMA-OSS`).
- **Graded log levels (zero daily overhead).** Four live-synced log levels (`Off` / **`Errors only`
  [default]** / `Basic info` / `Verbose debug`) take effect in `system_server` immediately without
  a reboot. At the default level, hot paths incur zero string allocation, zero `logd` writes and
  zero Xposed IPC logging overhead.
- **API 102 hot reload & localised UI.** Supports hot reloading on compatible frameworks; UI in
  Simplified Chinese, Traditional Chinese and English, switchable in-app on Android 13+.

## Requirements

| | |
|---|---|
| Android | 8.1 (API 27) or newer |
| Framework | Any framework supporting **libxposed API 102**, e.g. LSPosed 2.x |

## Install and use

> ⚠️ **After enabling the module and ticking its scope, you must reboot the device.**
> LSPosed reads the configuration when a **process starts**, and `system_server` stays alive
> from boot — without a reboot the configuration never takes effect: the UI still reports
> "module is active" while nothing is actually intercepted.
> The module detects this from the APK's install time and shows a reminder on the main screen.

1. Install the APK → enable the module in your framework (LSPosed) → **tick the scope it recommends**.
   The scope's display name differs between frameworks and ROMs — commonly "System", sometimes
   "System Framework", or the literal `system`.
2. **Reboot the device.** Skip this and you land in the silently-broken state described above.
3. Open the module → "Manage hidden apps" → select the target apps.
4. Start (or restart) the target app. It will believe accessibility is off.

> **Verify it works:** opening the main screen runs a non-destructive self-check (using a
> separate auto-expiring window without touching your hidden list) across both
> `AccessibilityManager` and `Settings.Secure`. When the self-check fails or detects a conflict
> with another low-level module, the home status card tells you directly.
> You can also open the "Self-check & diagnostics" sub-page to inspect all four interception
> layers; ticking the module's **own** package in the hidden list turns its live readings to
> "Off (Not detected)", while unticking it restores the real device values.

## Conflict with `HMA-OSS` (Zygisk)

If you have **Zygisk-based `HMA-OSS`** installed on the same device, the two modules will conflict at the ART hook layer:

- **Why it conflicts (with zero errors in Xposed logs):**
  `HMA-OSS` already ships its own built-in accessibility-hiding implementation (`AccessibilityPreset`, `AccessibilityHook` and `ContentProviderHook`). During boot inside `system_server`, **even if you never enabled its Accessibility preset**, `HMA-OSS` unconditionally hooks the exact same framework methods (`AccessibilityManagerService#addClient`, `getEnabledAccessibilityServiceList` and `ContentProvider$Transport`) using its own standalone ART hooking engine (`AndroidVMTools` in `DIRECT` entrypoint-replacement mode).
  Because `HMA-OSS` installs its hooks after `PackageManagerService` becomes ready — later than LSPosed's `onSystemServerStarting` — it overwrites the trampolines LSPosed installed earlier. As a result, LSPosed shows the module as active and records no errors in Xposed logs, yet calls bypass our hooks.
- **Recommendation:**
  - **If you already use Zygisk `HMA-OSS`:** do not enable both modules together. Instead, enable `HMA-OSS`'s built-in **Accessibility** settings preset for your target apps and add your third-party accessibility tools to its hidden app list.
  - **If you do not use `HMA-OSS`:** use `HideAccessibility` on its own as normal. Starting from `v1.1.0`, the inner `SettingsProvider` fallback hook and live self-check automatically detect this class of hook override and alert you directly on the home screen.

## Language

The "Language" row switches between `跟随系统 / Follow system`, `简体中文`, `繁體中文` and
`English`. It uses Android 13+ per-app language (`LocaleManager`) and affects this app only.
On Android 12 and below the entry is greyed out rather than offering a switch that would not work.

Every option keeps a recognisable word in any UI language (`Language` / `Follow system`, or the
language's own name), so a user who lands in a language they cannot read can still find the way out.

## Reporting a problem

Logs go to logcat under the tag `HideAccessibility`:

```bash
adb logcat -s HideAccessibility:V HideAccessibility.Diagnostics:V HideAccessibility.Hooks:V
```

- `HideAccessibility.Diagnostics` — hook install result, config channel state, the active hidden list
- `HideAccessibility.Hooks` — the calling package, logged on the first hit

**Reading `system_server` logs requires root**; a non-root `adb shell` cannot see them.
Because the default log level is **Errors only** (zero daily runtime logging overhead), temporarily switch **Log level** on the home screen to **Verbose debug** and reproduce the issue once before capturing logs. When opening an Issue, please attach **both** the `.txt` report exported from "Self-check & diagnostics" and the log archive exported from LSPosed Manager.

## What this module can and cannot do

**Can:** make selected apps unable to read the accessibility state.

**Cannot:**

- hide the accessibility service process itself;
- stop an app from using **other channels** to detect accessibility — for example an app with
  root can mount `debugfs` and inspect the mount's SELinux label. That path is unrelated to
  this module;
- affect the system's own accessibility features.

> ⚠️ **The capability is dual-use.** This module cannot tell these two cases apart: stopping an
> app from prying into which accessibility services you have enabled (legitimate privacy), and
> hiding a **malicious app's own accessibility service** from detection (abuse).
> The hidden list is maintained by the user, so **ticking the wrong entry opens a hole for that app**.
> When distributing this, describe it honestly — do not market it as a harmless utility.

## License

**GPL-3.0** — see [`LICENSE`](LICENSE) (the upstream project's license, kept as-is) and
[`NOTICE`](NOTICE) (upstream copyright holder and the scope of derivation).

This project is a **derived work** of a GPL-3.0 project and is therefore released under
GPL-3.0 as well. That makes it **copyleft**: redistributing it, with or without changes,
requires passing on the same license and making the corresponding source available.
