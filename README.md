# FineTrack SPOT Unlock

面向 Pixel / Android（已通过 Pixel 9 Pro / Android 17 / GMS `26.49.34` 实测验证）的 **LSPosed + KernelSU** 模块，用于解决在受限地区（如国内基站/运营商环境）下 Google Find Hub / Fast Pair SPOT 追踪器（如 UGREEN FineTrack G，Model ID `BE0463`）无法配对、或配对半屏最终提示“无法连接”的问题，并内置 **KernelSU WebUI** 状态诊断与 Pixel UWB SELinux 修复工具。

## 功能概览

### 1. LSPosed 门控解锁（覆盖 `com.google.android.gms` 与 `com.google.android.gms.ui`）
在 GMS `26.49.34` 中，Fast Pair 与 Find Hub SPOT 流程横跨主进程与半屏 UI 进程。模块会同时注入 `com.google.android.gms`、`com.google.android.gms.ui` 与 `com.google.android.gms.persistent`：
- 开启四个核心门控开关：
  - `kjia.b()`：`EnableFindMyDeviceModule__enable_fast_pair_accessories`
  - `klnm.N()`：`enable_fast_pair_spot_integration`（主进程 `DiscoveryService` 与 UI 进程 `HalfSheetActivity` 均依赖该开关）
  - `kjia.d()`：`enable_self_location_reporting`
  - `kjhz.k()`：`enable_spot_client_actions_handler`
- 在 GMS 内屏蔽 `cn.google.services` 系统特性检查，并阻止 GMS 自动禁用 `HalfSheetActivity` / `DiscoveryService` / `DevicesListActivity` 等 Fast Pair 组件；
- 仅在主进程通过 `cnvp` 客户端读取账号 Find Hub 网络设置，当 `networkMode != 2` 时自动提交正常的“所有位置”配置；
- 提供只读日志观测，输出 `ekdv.a`（`SpotApi` 可用性）、`elcs.h`（半屏状态流转）、`cncf.h/i`（`ProvisionInitiator`）与 `ekut.k` 配对结果。

### 2. KernelSU WebUI 控制台
在 KernelSU 管理器中点击模块卡片的 WebUI 按钮即可打开：
- **Fast Pair & Find Hub 状态**：查看 APK 版本、GMS 主进程与 UI 进程注入情况、`klnm.N` / `kjia.b` / `SpotApi` / `networkMode` 实时状态，支持一键安装或更新内置 APK、重启 GMS、打开 Find Hub；
- **Pixel UWB 硬件与地区限制诊断**：检测 `android.hardware.uwb`、`cmd uwb status`、国家码、`dumpsys ranging` 能力与 `/vendor/etc/uwb/regions.conf` 的 SELinux 标签，支持一键修复 SELinux 上下文并开启 UWB，以及临时切换测试国家码；
- **实时诊断日志**：切换查看并复制 LSPosed 模块日志与 UWB/HAL 系统日志。

### 3. Pixel UWB SELinux 自动修复（针对 `BypassRegionalPixel` + `hybrid_mount`）
若设备同时使用了 `BypassRegionalPixel` 等模块通过 OverlayFS 替换 `/vendor/etc/uwb/regions.conf`，部分挂载器会给覆盖文件分配 `u:object_r:system_file:s0`，导致 `android.hardware.qorvo.uwb-service` 被 SELinux 拒绝读取并关闭 UWB。
本模块的 `post-fs-data.sh` 与 `service.sh` 会在检测到 `/data/adb/modules/BypassRegionalPixel/vendor/etc/uwb` 时自动修正为 `u:object_r:vendor_configs_file:s0`，并在需要时实时恢复可用状态。

> 注：能否使用 UWB 精确指向查找取决于**追踪器硬件本身是否内置 UWB 芯片**。例如绿联 FineTrack G 硬件仅支持 BLE 蓝牙定位、响铃与近场信号强度估算，不支持 UWB 方向箭头；只有搭配支持 Google Find Hub UWB 的硬件标签（如 Motorola Moto Tag）时才会启用 UWB 精确查找。

### 4. Wi-Fi 定位 BSSID 过滤（v1.8 新增）
如果周围存在在 Google 无线定位库中被错位到海外/异地的路由器 BSSID，可通过 WebUI 的「Wi-Fi 定位 BSSID 过滤」卡片配置屏蔽前缀（写入 `Settings.Global` 键 `finetrack_spotunlock_blocked_bssids`，不硬编码任何个人设备 MAC）。
模块会在 GMS `com.google.android.gms`（及 `.persistent`）中拦截 `WifiScanner$ScanData.getResults`、`WifiScanner.getSingleScanResults`、`WifiManager.getScanResults` 与 `WifiInfo.getBSSID`，仅在网络定位输入侧过滤匹配前缀的热点，不影响正常 Wi-Fi 连接。

## 实测结果（v1.7 / v1.8）

在 Pixel 9 Pro（Android 17 / GMS `26.49.34`）+ UGREEN FineTrack G（固件 `1.3.5`）上实测通过完整配对与 Find Hub 绑定流程：

```text
[com.google.android.gms] enable_fast_pair_accessories (kjia.b) -> true
[com.google.android.gms] SpotApi available=true cached=true
[com.google.android.gms] account Find Hub settings ready=true ... networkMode=2 status=SUCCESS
[com.google.android.gms] pairing outcome args=true | ... UGREEN FineTrack G ... | true
[com.google.android.gms.ui] enable_fast_pair_spot_integration (klnm.N) -> true
[com.google.android.gms.ui] HalfSheet state=SPOT_READY_FOR_PROVISIONING
[com.google.android.gms.ui] ProvisionInitiator.h step=1
```

## 安装方法

1. 从 [Releases](../../releases) 下载最新的 `FineTrackSpotUnlock-KSU-v*.zip`；
2. 在 KernelSU 管理器中刷入模块 ZIP 并重启；
3. 打开 **LSPosed 管理器**，启用 **FineTrack SPOT Unlock** 模块，并确认作用域勾选 **Google Play 服务（`com.google.android.gms`）**；
4. 可在 KernelSU WebUI 中点击「重启 GMS 服务」确认双进程钩子生效。

## 本地构建

需要 Android SDK（Platform 36/37 与 Build-Tools 35/36）、JDK 17+，以及 `xposed-api-82.jar`（`de.robv.android.xposed:api:82`）。

```powershell
.\scripts\build.ps1 -SdkRoot "D:\DevEnv\Android\Sdk" -XposedApiJar "$env:TEMP\xposed-api-82.jar"
```

构建完成后将生成：
- `build/FineTrackSpotUnlock-v1.8.apk`
- `dist/FineTrackSpotUnlock-KSU-v1.8.zip`

## 免责声明与参考

- 当前硬编码的混淆类名与方法名针对 GMS `26.49.34 (260400-1044288524)`；若 Google Play 服务后续版本混淆映射变化，需要重新核对 `kjia`、`klnm`、`kjhz`、`cnvp`、`cnvm`、`ekdv`、`ekut`、`elcs`、`cncf`、`cncg` 等入口。
- SPOT 门控解锁与服务端网络设置思路参考了 [leowood2000/xiaomi-tag-find-hub-lsposed](https://github.com/leowood2000/xiaomi-tag-find-hub-lsposed)。
- 本项目按 MIT 协议开源，仅用于技术研究与自用设备兼容性调试。
