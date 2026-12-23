# Changelog

## v1.1.0（libxposed API 101 升级）

- **迁移至现代 `libxposed` API 101**：
  - 入口类 `WifiSwitchHook` 改继承 `io.github.libxposed.api.XposedModule`，使用 `onSystemServerStarting` 与 `ExceptionMode.PROTECTIVE` 拦截链，彻底消除 LSPosed 管理器对旧版 Xposed API 82 的废弃提示。
  - 配置通道由 `XSharedPreferences` / `MODE_WORLD_READABLE` 迁移至 `io.github.libxposed:service` 的 `RemotePreferences` + 变更监听器，实现真正零轮询即时热生效。
  - 新增 `META-INF/xposed/{module.prop,java_init.list,scope.list}`，移除旧版 `assets/xposed_init` 与清单 `xposed*` `<meta-data>`；新增轻量纯 Java 反射工具 `XposedReflect.java`。
  - `versionCode` 递增为 `6`（`versionName="1.1.0"`），支持从旧测试包直接覆盖升级。
  - 同步更新 `build.ps1` 与 GitHub Actions workflow 自动拉取官方 `libxposed` API 101 依赖。

## v1.0.0（首次公开发布）

- **Mainline APEX 适配**：动态捕获 `service-wifi.jar` 独立类加载器，兼容 Android 9 ~ 17 与 HyperOS 4；安装完 Wi-Fi Hook 后立即卸载启动探测 Hook，无常驻开销。
- **事件驱动极低功耗架构**：移除独立后台轮询线程，完全复用系统原生 `WifiScoreReport.calculateAndReportScore` 回调；信号良好或熄屏时零额外扫描；支持弱信号（上限 `60s`）与 2.4G 良好寻 5G（上限 `300s`）两级阶梯退避，移动时自动重置。
- **5GHz ↔ 2.4GHz 三级联动**：优先切换更强的 5GHz 网络；5G 信号弱且无好 5G 时平滑降级至 2.4GHz；回到 5G 覆盖区后自动升回 5GHz（内置至少 `6 dB` 迟滞带防乒乓）。
- **全网差自动切移动数据**：所有可用 Wi-Fi 信号均低于阈值时，通过 `WifiScoreReport` 降权（`score=40, exiting=true`）切至移动数据，信号恢复 `+6 dB` 后自动无感切回 Wi-Fi；兼容单/双卡环境（`TelephonyManager.isDataEnabled()` + `mobile_data` / `mobile_data0` / `mobile_data1` 兜底）。
- **澎湃OS 系统切换联动**：跟随系统“WLAN 助理”（`wifi_assistant`）开关与 `mAutoJoinEnabled` 状态，系统关闭自动切换时自动静默让位。
- **场景防误切与状态清理**：
  - 手动选网保护（Hook `prepareForForcedConnection`，默认保护 `180s`）；
  - 语音通话/VoIP（非极弱信号）、Wi-Fi P2P/投屏与局域网无外网外设防打断保护；
  - 切换失败/回弹自动退避 `120s`；
  - Hook `WifiScoreReport.reset()`，断开 Wi-Fi 时彻底复位跨连接状态。
- **高频缓存与并发安全**：`Config` 采用不可变快照 + `5s` `XSharedPreferences` 热同步节流；高频 `ScoringParams` Hook 零反射读内存缓存；系统设置与移动数据状态缓存 `15s`。
- **原生轻量设置界面**：零第三方依赖（APK 仅约 `37 KB`），深色模式适配，提供通用 **“添加当前 Wi-Fi”** 白名单快捷按钮与完整阈值滑块。
