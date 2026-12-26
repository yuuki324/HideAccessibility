# HideAccessibility

让选定的应用以为本机没有开启无障碍服务。

模块在 `system_server` 里拦截无障碍状态的读取路径，按 **Binder 调用方**判断该不该返回虚假状态：
系统自己的无障碍功能、以及未被选中的应用完全不受影响。

**简体中文** | [English](README.en.md)

[![Build](https://github.com/yuuki324/HideAccessibility/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/yuuki324/HideAccessibility/actions/workflows/build.yml)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

> **这不是上游的官方版本，而是它的衍生作品（Derivative Work）。**
> 本仓库是 [Nitsuya/DoNotTryAccessibility](https://github.com/Nitsuya/DoNotTryAccessibility)
> 的 libxposed API 102 移植版：包名、应用名、版本线都独立，框架层从 legacy Xposed API +
> YukiHookAPI 换成了 libxposed API 102，UI 与业务逻辑做了大量重构与重写。
>
> **作者与版权**：原作者 **Nitsuya**。本项目在查看原项目代码、采用其部分架构设计的基础上
> 完成，依据上游的 **GPL-3.0** 许可，本项目同样以 GPL-3.0 发布。上游版权与衍生范围见
> [`NOTICE`](NOTICE)，源文件头部也保留了双版权声明。
>
> **当前维护者**：[@yuuki324](https://github.com/yuuki324)。
>
> **为什么 Contributors 列表里没有原作者**：本仓库采用全新初始化的 Git 仓库，而非从上游
> fork，因此提交历史中不包含原作者的提交，GitHub 的 Contributors 只统计本仓库的提交者。
> 这是历史记录形式上的差异，**不代表来源声明缺失**——原作者的版权已在源文件头部、
> `NOTICE` 与本段中明确声明。特别感谢原作者的贡献。

## 功能

- **按应用隐藏无障碍状态**：勾选的应用调用 `AccessibilityManager.isEnabled()`、
  `isTouchExplorationEnabled()`、`getEnabledAccessibilityServiceList()`，或通过 `GET_secure` /
  `LIST_secure` / `ContentResolver.query` 读取 `Settings.Secure.ACCESSIBILITY_ENABLED`、
  `ENABLED_ACCESSIBILITY_SERVICES`、`TOUCH_EXPLORATION_ENABLED` 时，拿到的是"无障碍没开"。
- **只对外部调用方返回虚假状态**：判断依据是完整 `Binder.getCallingUid()`（原生兼容多用户、工作资料、应用分身与隐私空间），并对 `system_server` 自身内部调用快速短路放行。
- **非破坏式双通道自检与分层诊断界面**：主页只展示直观的运行健康结论与三项核心概览指标；独立的「状态自检与故障诊断」子页面以通俗体检清单展示各拦截层状态（底层技术原始探针默认折叠，支持导出完整诊断报告 `.txt` 文件），并结合 API 102 `runningTargets` 与 `SettingsProvider` 双层钩子定位 `HMA-OSS` 等底层 Zygisk 冲突。
- **分级日志控制（日常零开销）**：内置四档日志等级（关闭 / **仅错误〔默认〕** / 常规信息 / 详细调试），通过配置通道免重启实时同步到 `system_server`。默认档位下运行期热路径零字符串拼接、零 `logd` 写入、零 Xposed IPC 日志开销。
- **支持 API 102 热重载与多语言**：支持在兼容热重载的框架上免重启更新钩子；提供简体中文 / 繁體中文 / English，Android 13+ 可在应用内切换。

## 环境要求

| 项目 | 要求 |
|---|---|
| Android | 8.1（API 27）及以上 |
| 框架 | 支持 **libxposed API 102** 的框架，如 LSPosed 2.x |

## 安装与使用

> ⚠️ **启用模块并勾选作用域之后，必须重启手机。**
> LSPosed 只在**进程启动时**读取配置，而 `system_server` 是开机后常驻的进程——
> 不重启的话配置不会生效：界面照样显示「模块已激活」，实际什么都拦不住。
> 模块会按 APK 的安装时间自行判断这一点，需要重启时会在主界面给出提示。

1. 安装 APK → 在框架（LSPosed）中启用本模块 → **勾选它推荐的作用域**。
   作用域的显示名随框架/ROM 不同，常见为「系统」，也可能叫「系统框架」或直接显示 `system`。
2. **重启手机。** 漏了这一步，就会落到上面那种"显示已激活但不起作用"的状态。
3. 打开模块 →「管理被隐藏的应用」→ 勾选目标应用。
4. 启动（或重启）目标应用，它会认为无障碍未开启。

> **验证是否生效**：进入主界面会自动执行一次非破坏式自检（开启独立临时自检窗口，绝不改动用户的隐藏列表），
> 同时检测 `AccessibilityManager` 与 `Settings.Secure` 两条通道是否均返回"未启用"。
> 自检未通过或检测到与其他底层模块冲突时，主页状态卡片会直接给出针对性提示。
> 也可以进入「状态自检与故障诊断」子页面查看四项通俗体检清单；若在应用列表里把本模块**自己**也勾上，该页面的实时读数会全部变为"未开启"，取消勾选则恢复显示设备真值。

## 与 `HMA-OSS`（Zygisk 版隐藏应用列表）的冲突说明

如果你手机里同时安装了 **Zygisk 版的 `HMA-OSS`**，两者会产生底层 Hook 冲突：

- **为什么会冲突（且 Xposed 日志完全无报错）**：
  `HMA-OSS` 自身已经内置了隐藏无障碍的功能（`AccessibilityPreset` + `AccessibilityHook` + `ContentProviderHook`）。它在开机进入 `system_server` 后，**无论你有没有在里面开启无障碍预设**，都会使用它自带的独立 ART Hook 引擎（`AndroidVMTools` `DIRECT` 入口替换模式）无条件挂载与本模块完全相同的系统方法（`AccessibilityManagerService#addClient`、`getEnabledAccessibilityServiceList` 及 `ContentProvider$Transport`）。
  由于 `HMA-OSS` 在等待 `PackageManagerService` 就绪后才挂钩（时机晚于 LSPosed 的 `onSystemServerStarting`），它会直接把 LSPosed 先装好的跳板覆盖掉——因此在 LSPosed 管理器和 Xposed 日志里一切看似正常、没有任何报错，但实际请求已走不到本模块。
- **使用建议**：
  - **已安装 Zygisk 版 `HMA-OSS` 的用户**：不建议两个模块同时开启。请直接在 `HMA-OSS` 的目标应用配置中启用其内置的「**无障碍（Accessibility）**」设置预设，并将第三方无障碍工具加入应用隐藏名单；
  - **未安装 `HMA-OSS` 的用户**：正常单独使用本模块即可。自 `v1.1.0` 起，本模块内置了内层 `SettingsProvider` 兜底钩子与覆盖检测，一旦遇到类似的底层模块抢占入口，主页会直接醒目提示冲突原因。

## 语言

主界面「语言」一行可切换：`跟随系统 / Follow system`、`简体中文`、`繁體中文`、`English`。
走 Android 13+ 的 per-app language（`LocaleManager`），只影响本应用。
系统低于 Android 13 时该入口置灰，不做假开关。

每个选项在任何界面语言下都保留一个能认出来的词（`Language` / `Follow system` 或语言名本身），
这样即使界面落到看不懂的语言，也能找到出口切回来。

## 遇到问题

日志 TAG 为 `HideAccessibility`：

```bash
adb logcat -s HideAccessibility:V HideAccessibility.Diagnostics:V HideAccessibility.Hooks:V
```

- `HideAccessibility.Diagnostics` —— hook 安装结果、配置通道状态、当前生效的隐藏列表；
- `HideAccessibility.Hooks` —— 首次命中时记录调用方包名。

**读 `system_server` 的日志需要 root**，非 root 的 `adb shell` 拿不到。
由于默认日志等级为「**仅错误**」（日常运行零日志开销），排查问题前建议先在主页将「日志等级」临时切为「**详细调试**」并复现一次，然后在反馈 Issue 时**同时附上「状态自检与故障诊断」页导出的诊断报告（`.txt`）以及 LSPosed 管理器导出的日志压缩包**。

## 这个模块能做什么、不能做什么

**能**：让选定应用读不到无障碍状态。

**不能**：

- 不隐藏无障碍服务进程本身；
- 不阻止应用用**其他信道**判断无障碍是否开启（例如带 root 的应用可以挂载 `debugfs`
  并检查挂载点的 SELinux label，这条路径与本模块无关）；
- 不影响系统自己的无障碍功能。

> ⚠️ **能力是双用的。** 本模块无法区分下面两种用途：不允许应用窥探你开启了哪些无障碍服务
> （正当的隐私保护），以及把**恶意应用自己注册的无障碍服务**从检测里藏起来（滥用）。
> 勾选名单由使用者自己维护，**勾错等于给对应应用开了口子**。
> 分发时请如实描述它是什么，不要包装成无害小工具。

## 许可

**GPL-3.0** —— 见 [`LICENSE`](LICENSE)（上游项目的许可证，原样保留）与
[`NOTICE`](NOTICE)（上游版权人与衍生范围声明）。

本项目是上游 GPL-3.0 项目的**衍生作品**，因此同样以 GPL-3.0 发布。这意味着它是
**传染性许可（copyleft）**：再分发（无论是否修改）都必须沿用同一许可，并提供对应源码。
