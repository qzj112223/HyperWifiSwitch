# HyperWifiSwitch

[![Release](https://img.shields.io/github/v/release/qzj112223/HyperWifiSwitch?style=flat-square)](https://github.com/qzj112223/HyperWifiSwitch/releases/latest)
[![Build APK](https://img.shields.io/github/actions/workflow/status/qzj112223/HyperWifiSwitch/build.yml?branch=main&style=flat-square&label=CI%20Build)](https://github.com/qzj112223/HyperWifiSwitch/actions/workflows/build.yml)
[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg?style=flat-square)](LICENSE)
[![Platform](https://img.shields.io/badge/Android-9~17%20%7C%20HyperOS-green.svg?style=flat-square)](#-适用环境与兼容性)
[![LSPosed](https://img.shields.io/badge/LSPosed-v1.9%2B%20%7C%20v2.x-purple.svg?style=flat-square)](#-适用环境与兼容性)

面向 **小米澎湃OS（HyperOS）/ Android** 的轻量级 **LSPosed 模块**，专门解决多路由器、跨房间、非 Mesh 环境下的 Wi-Fi 粘连痛点，以极低功耗实现 **5GHz ↔ 2.4GHz ↔ 移动数据** 三级顺畅自动切换。

> 无需修改系统分区、零第三方依赖、APK 仅约 **`37 KB`**。在 LSPosed 中关闭模块并重启系统框架即可 100% 还原。

---

## 目录

- [背景与痛点](#-背景与痛点)
- [核心工作原理](#-核心工作原理)
- [低功耗与系统友好设计](#-低功耗与系统友好设计)
- [适用环境与兼容性](#-适用环境与兼容性)
- [安装与启用指南](#-安装与启用指南)
- [配置项详解与推荐参数](#-配置项详解与推荐参数)
- [日志查看与排障指南](#-日志查看与排障指南)
- [从源码构建](#-从源码构建)
- [常见问题 FAQ](#-常见问题-faq)
- [安全、隐私与免责声明](#-安全隐私与免责声明)
- [开源协议](#-开源协议)

---

## 🧐 背景与痛点

在多路由器家庭网络（例如客厅一台、卧室一台，不同品牌或不同 SSID，无法组成统一 Mesh）中，即使开启了系统自带的“自动 Wi-Fi 切换 / WLAN 助理”，仍经常遇到**“人都走到另一台路由器跟前了，手机还死赖着弱信号不切”**的情况。

在 **Redmi K80 Pro / HyperOS 4（Android 17）** 上的实测分析显示，核心原因通常有三点：

1. **系统“足够好”阈值过于宽松**：原生 `ScoringParams` 5GHz 默认配置为 `rssi5 = -80:-77:-70:-57`（`EXIT:ENTRY:SUFFICIENT:GOOD`）。只要当前连接仍高于 **`-70 dBm`**，系统就认为“网络足够好”，压根不会评估切换到旁边 `-35 dBm` 的路由器。
2. **后台扫描过于保守**：已连接状态下系统长时间不主动触发扫描（扫描缓存年龄经常超过 `1000` 秒），手机走进另一房间时根本不知道附近已有满格 Wi-Fi。
3. **历史手动选网粘连（`connect choice`）**：用户只要手动点过一次某个 Wi-Fi，系统就会记录 `connect choice`，后续自动选网时 `overrideCandidateWithUserConnectChoice` 会反复把结果强行拉回旧网络。

**HyperWifiSwitch** 直接在 `system_server` 内精准修复上述三点，同时补齐 **5G ↔ 2.4G 双频联动**、**全网弱自动切移动数据** 以及完整的 **功耗与防误切保护**。

---

## ⚙️ 核心工作原理

### 切换决策流程图

```mermaid
flowchart TD
    A["WifiScoreReport.calculateAndReportScore<br/>(复用系统原生回调，无独立轮询线程)"] --> B{"模块已启用 & 在白名单内?"}
    B -- 否 --> Z["恢复 Wi-Fi 评分 (若曾降权)<br/>清零退避，静默让位"]
    B -- 是 --> C{"系统 WLAN 助理 / mAutoJoinEnabled<br/>允许自动切换?"}
    C -- 否 --> Z
    C -- 是 --> D{"手动选网保护 / 投屏 P2P /<br/>局域网外设 / 通话保护?"}
    D -- 是 --> Z
    D -- 否 --> E["更新全网弱切移动状态机"]
    E --> F{"当前 RSSI <= 切移动阈值<br/>且无更好 Wi-Fi 候选 (防抖 2 次)?"}
    F -- 是 --> G["sendNetworkScore(40, true)<br/>平滑切至移动数据"]
    F -- 否 --> H{"此前已切移动 &<br/>RSSI >= 阈值 + 6 dB (防抖 2 次)?"}
    H -- 是 --> I["sendNetworkScore(60, false)<br/>自动切回 Wi-Fi"]
    H -- 否 --> J{"亮屏 & 需要找更好网络?"}
    G --> J
    I --> J
    J -- "5G 信号好 / 熄屏" --> K["零额外扫描"]
    J -- "弱信号 / 2.4G 寻 5G" --> L["阶梯退避触发 forceConnectivityScan"]
    L --> M["WifiNetworkSelector.selectNetwork"]
    M --> N{"当前频段?"}
    N -- "当前为 5GHz" --> O["① 优先强 >=10 dB 且 >=-64 dBm 的 5G<br/>② 否则 <=-72 dBm 时降级至 >=-65 dBm 的 2.4G"]
    N -- "当前为 2.4GHz" --> P["① 有 >=-64 dBm 的好 5G 时直接升回 5G<br/>② 否则 <=-65 dBm 时切至更强的 2.4G"]
```

### 核心 Hook 点一览

| 目标类 | 方法 | 作用 |
| --- | --- | --- |
| `SystemServiceManager` / `PathClassLoader` | `startService` / `startBootPhase` / `<init>` | 捕获 Mainline APEX `service-wifi.jar` 独立类加载器；**安装完毕后立即 `unhook()`**，零常驻开销 |
| `ScoringParams` | `getSufficientRssi` / `getGoodRssi` / `getCurrentNetworkBonusMin` / `getCurrentNetworkBonusPercent` | 抬高足够好/良好信号门槛、压低旧网络粘连加分（基于内存缓存零反射检查白名单） |
| `WifiNetworkSelector` | `overrideCandidateWithUserConnectChoice` | 可选忽略历史手动选网 `connect choice` 粘连 |
| `WifiNetworkSelector` | `isNetworkSufficient` / `hasSufficientLinkQuality` / `isNetworkSelectionNeededForCmm` | 当前信号低于阈值或 2.4G 寻 5G 时放行重新选网 |
| `WifiNetworkSelector` | `selectNetwork(boolean, List<Candidate>, boolean)` | 直接读取 `WifiCandidates$Candidate` 实现 **5G → 5G / 5G → 2.4G / 2.4G → 5G** 三级决策与防乒乓冷却 |
| `WifiConnectivityManager` | `prepareForForcedConnection(int)` | 识别用户手动点选 Wi-Fi，进入手动保护期（默认 `180s`）并清除旧退避 |
| `WifiConnectivityManager` | `getScheduledSingleScanIntervalMs(int)` | 亮屏弱信号时按当前退避阶梯缩短系统周期扫描间隔 |
| `WifiScoreReport` | `calculateAndReportScore` | 事件驱动主入口（无额外线程），驱动阶梯退避扫描与移动数据状态机 |
| `WifiScoreReport` | `sendNetworkScore` / `getNetworkScore` | 处于全网弱切移动状态时持续保持 `score=40, exiting=true`，防止原生打分把分数刷回 `60` 引起乒乓 |
| `WifiScoreReport` | `reset()` | 断开 Wi-Fi 时彻底复位跨连接状态与缓存 |

---

## 🔋 低功耗与系统友好设计

- **零独立轮询线程**：不创建后台 Service、`AlarmManager` 或独立 `Handler` 定时器，完全挂载在系统原生 `WifiScoreReport.calculateAndReportScore` 上。
- **两级自适应阶梯退避扫描**：
  - 信号良好（5G `> rssi5Trigger`）或熄屏时：**零额外扫描**；
  - 弱信号找网：`10s → 20s → 40s → 60s`（上限 `60s`）；
  - 2.4G 信号良好仅寻找 5G：`10s → 20s → 40s → 120s → 300s`（上限 `5` 分钟）；
  - 一旦 RSSI 变化 **`>= 4 dB`**（说明人正在走动），立刻重置退避回初始间隔。
- **高频调用零反射 + IPC 节流**：
  - `ScoringParams` 4 个高频 Hook 仅读取 `sCachedSsid` 内存缓存，零反射、零对象分配；
  - `XSharedPreferences` 使用**不可变配置快照**原子替换（避免多线程脏读），刷新节流为 **`5` 秒**；
  - 系统设置（`wifi_assistant` / `Wifip2p_connect_state` / `airplane_mode_on`）与移动数据状态缓存 **`15` 秒**，且仅在弱网接近切移动时才查询移动数据状态。
- **严格隔离保护**：
  - 仅作用于主 Wi-Fi 接口（`isPrimary()`），不影响热点、双 Wi-Fi、P2P 直连；
  - 跟随澎湃OS **“WLAN 助理”** 开关及系统 `mAutoJoinEnabled`，系统关闭自动切换时自动让位；
  - **手动选网保护**：手动点选网络后 `180s` 内不自动切走（极弱 `<= -82 dBm` 除外）；
  - **场景防打断**：语音通话 / VoIP（`> -78 dBm`）、Wi-Fi P2P/投屏、局域网无外网外设（如相机、打印机）连接期间不主动切网；
  - **失败退避**：自动切换后 `8~30s` 内若仍停留在原网络，自动对目标 SSID 退避 `120s`，避免死循环重试；
  - **迟滞带防呆**：配置加载时自动保证 `min5gTargetRssi >= rssi5Fallback2g + 6`，防止用户滑块拉反导致 5G/2.4G 疯狂互跳。

---

## 📱 适用环境与兼容性

- **Android 版本**：Android 9+（`minSdk 28`，`targetSdk 35`），已在 **Redmi K80 Pro / 澎湃OS 4（`OS4.0.4.0.XOMCNXM` / Android 17, API 37）** 上完整实测通过；
- **Root / 框架**：KernelSU / Magisk / APatch + **LSPosed**（推荐支持 `xposedsharedprefs=true` 的 `v1.9+` / `v2.x` 版本，作用域仅需勾选 **系统框架 `android`**）。
- **单/双卡兼容性**：移动数据检测优先调用 `TelephonyManager.isDataEnabled()`，并兜底检查 `Settings.Global` 的 `mobile_data`、`mobile_data0`、`mobile_data1`（适配澎湃OS 双卡键值差异）。

---

## 🚀 安装与启用指南

1. 从 [Releases](https://github.com/qzj112223/HyperWifiSwitch/releases/latest) 下载最新的 `HyperWifiSwitch-v1.0.0.apk`。
2. 安装 APK：
   - 可直接在手机上安装；
   - **Android 17 / HyperOS 4 使用 ADB 安装时，务必加上 `--no-incremental` 参数**（防止 IncFS 增量安装导致开机早期 `lspd` 读不到 `base.apk`）：
     ```bash
     adb install --no-incremental -r -g HyperWifiSwitch-v1.0.0.apk
     ```
3. 打开 **LSPosed 管理器** → **模块** → 启用 **HyperWifiSwitch**，确认作用域已勾选 **系统框架（`android`）**。
4. **重启手机**（或在 LSPosed 中软重启系统框架）。
5. 打开桌面上的 **HyperWifiSwitch** 设置页：
   - 若顶部显示 **“LSPosed 共享配置：已就绪（保存后约 5 秒内热生效）”** 即表示正常工作；
   - **强烈建议设置白名单**：填入需要参与联动的 Wi-Fi 名称（英文逗号分隔），或直接连上目标 Wi-Fi 后点击 **“添加当前 Wi-Fi”** 快捷追加；
   - 点击 **保存设置**，约 `5` 秒内自动热生效，无需再次重启。

---

## 🎛️ 配置项详解与推荐参数

### 全部配置项

| 配置项 | 范围 | 默认值 | 说明 |
| --- | --- | --- | --- |
| 启用增强切换 | 开/关 | 开 | 模块总开关 |
| 跟随澎湃OS WLAN助理开关 | 开/关 | 开 | 系统关闭 `wifi_assistant` 或自动连接时自动静默 |
| 通话/投屏/外设防打断保护 | 开/关 | 开 | 通话（`> -78 dBm`）、P2P 投屏、局域网外设期间不切网 |
| 优先 5 GHz 频段 | 开/关 | 开 | 连 2.4G 时检测到满足门槛的 5G 自动升回 |
| 5G 信号差时自动切 2.4GHz | 开/关 | 开 | 无好 5G 且当前 5G 低于降级阈值时切到 2.4G |
| 所有 Wi-Fi 都差时自动切移动数据 | 开/关 | 开 | 全网弱于阈值时降权切移动，高于 `+6 dB` 自动切回 |
| 忽略历史手动选网粘连 | 开/关 | 开 | 屏蔽 Android `connect choice` 粘连 |
| 仅亮屏时积极扫描 | 开/关 | 开 | 熄屏零额外扫描 |
| 记录详细决策日志 | 开/关 | 关 | 排查切换时机时可打开，日常建议关闭以减少 I/O |
| 5GHz 找更好 5G 触发阈值 | `-85 ~ -45` | `-62 dBm` | 当前 5G 低于此值开始积极找更强 5G |
| 5GHz 降级切 2.4G 阈值 | `-85 ~ -55` | `-72 dBm` | 无好 5G 且低于此值才降级到 2.4G |
| 5GHz 目标最低信号 | `-80 ~ -40` | `-64 dBm` | 兼作 2.4G 升回 5G 门槛（自动强制 `>= 降级阈值 + 6 dB`） |
| 2.4GHz 触发切换阈值 | `-88 ~ -45` | `-65 dBm` | 当前 2.4G 低于此值寻找更强 2.4G |
| 2.4GHz 目标最低信号 | `-85 ~ -40` | `-65 dBm` | 候选 2.4G 最低信号门槛 |
| 切换信号差值门槛 | `3 ~ 30` | `10 dB` | 目标需比当前强多少 dB（防边界来回跳） |
| 全网差切移动数据阈值 | `-85 ~ -60` | `-74 dBm` | 约 2~3 格信号，恢复至 `阈值 + 6 dB` 后自动切回 |
| 手动选网保护时长 | `0 ~ 600` | `180 秒` | 手动切网后此时间内不自动切走（极弱 `<= -82 dBm` 除外） |
| 切换冷却时间 | `5 ~ 120` | `25 秒` | 每次自动切换后的防乒乓冷却期 |
| 弱信号初始扫描间隔 | `5 ~ 60` | `10 秒` | 无更好网络时自动阶梯退避 |
| Wi-Fi 白名单 | 文本 | 留空 | 留空=全部已保存 Wi-Fi；建议填家里 5G+2.4G 名称 |

### 常见场景推荐参数

| 场景 | 5G 触发 | 5G→2.4G | 5G 目标 | 差值门槛 | 切移动 | 扫描间隔 |
| --- | --- | --- | --- | --- | --- | --- |
| **家庭双路由（默认推荐）** | `-62 dBm` | `-72 dBm` | `-64 dBm` | `10 dB` | `-74 dBm` | `10s` |
| **极度省电 / 偏稳定** | `-66 dBm` | `-75 dBm` | `-65 dBm` | `12 dB` | `-78 dBm` | `15s` |
| **跨房间激进秒切** | `-58 dBm` | `-68 dBm` | `-60 dBm` | `8 dB` | `-72 dBm` | `8s` |

---

## 🔍 日志查看与排障指南

在 LSPosed 管理器 → **日志** 中搜索 `[HyperWifiSwitch]`（或通过 ADB 查看 `/data/adb/lspd/log/modules_*.log`）：

- **正常启动标志**：
  - `Loaded v1.0.0 in system_server (android)`
  - `Unhooked bootstrap probes (zero permanent overhead)`
  - `Captured Context & system services from WifiConnectivityManager`
- **切换决策日志**：
  - `SWITCH [5G->5G]` / `SWITCH [5G->2.4G]` / `SWITCH [2.4G->5G]`：模块成功触发切换
  - `CELLULAR FALLBACK` / `WIFI RECOVER`：全网弱切移动数据 / 信号恢复切回 Wi-Fi
  - `Manual Wi-Fi selection detected`：检测到手动切换并进入保护期
  - `Switch to xxx did not stick; backing off for 120s`：切换未成功并进入 2 分钟退避
- 打开 **“记录详细决策日志”** 后，还可看到 `HOLD:`（未满足差值门槛的原因）与每次阶梯退避扫描间隔。

---

## 🛠️ 从源码构建

### 方式一：GitHub Actions 自动构建（推荐）
本仓库自带 [.github/workflows/build.yml](.github/workflows/build.yml)：
- 推送到 `main` 或发起 PR 时自动编译签名 APK 并上传至 **Actions Artifacts**；
- 推送 `v*` 标签（如 `v1.0.0`）时自动发布 **GitHub Release** 并附带 APK。

### 方式二：本地 Windows PowerShell 构建（无需 Android Studio / Gradle）
仅需准备好 **JDK 17** 与 **Android SDK**（含 `build-tools` 与 `platforms`），在项目根目录执行：

```powershell
# 自动探测 JAVA_HOME 与 ANDROID_HOME（首次会自动下载 Xposed api-82.jar）
.\build.ps1

# 或显式指定工具链路径
.\build.ps1 -JdkPath "C:\path\to\jdk17" -SdkPath "C:\path\to\android-sdk" -XposedApiJar "C:\path\to\api-82.jar"
```

构建产物输出至 `build/HyperWifiSwitch-v1.0.0.apk`。

---

## ❓ 常见问题 FAQ

**Q：点击“添加当前 Wi-Fi”提示无法读取当前 Wi-Fi 名称？**
Android 10+ 规定普通 App 读取当前 SSID 需要定位权限，且系统定位开关需开启。你可以临时授予位置权限，或者直接手动在输入框里输入 Wi-Fi 名称（英文逗号分隔）。

**Q：会不会和澎湃OS 自带的“自动 Wi-Fi 切换 / WLAN 助理”冲突？**
不会。本模块开启了“跟随澎湃OS WLAN助理开关”，并复用系统原生的选网与评分接口；当你在系统设置里关闭 WLAN 助理时，模块也会自动静默让位。

**Q：为什么我走出房间了，手机还是没有切到移动数据？**
请确认：1）移动数据开关已开启且非飞行模式；2）当前 Wi-Fi 在白名单内（或白名单留空）；3）没有处于“手动选网保护期”或通话/投屏/局域网外设保护状态；4）打开“记录详细决策日志”查看是否满足 `<= cellular_rssi_threshold` 且连续两次打分确认无更好 Wi-Fi。

**Q：如何彻底卸载并恢复系统原样？**
在 LSPosed 管理器中关闭 **HyperWifiSwitch**（或直接卸载 App）后重启手机即可。本模块不修改任何系统分区文件，不写入持久的系统设置键。

---

## 🛡️ 安全、隐私与免责声明

- 本模块**无网络权限**（未申请 `INTERNET`）、不上传任何数据、不包含任何统计/广告 SDK，源码全部公开可审计。
- 仅通过 LSPosed 在内存中 Hook Wi-Fi 框架评分与选网逻辑，所有 Hook 均包含独立异常捕获，避免单个方法签名变更影响 `system_server` 稳定性。
- 请在充分了解 Root 与 LSPosed 风险的前提下使用；作者不对因不当配置或第三方 ROM 差异造成的任何问题承担责任。

---

## 📄 开源协议

本项目基于 [GNU General Public License v3.0 (GPL-3.0)](LICENSE) 开源。
