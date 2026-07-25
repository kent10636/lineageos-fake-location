# FakeLocation — LineageOS 23.2 系统级 GPS 位置伪造

针对 **LineageOS 23.2（Android 16）**、真机 **Redmi K40（`alioth`）** 的系统级虚假位置方案。拦截发生在 framework / system 服务层——无需 Root 应用、无需「模拟位置」、无需按 App 配置。

> **已验证源码树：** LineageOS 23.2 / Android 16（SDK 36）/ `alioth`  
> **激活方式：** `Settings.Global["fake_location_coords"]`  
> **说明：** 最初在 Pixel 9 Pro XL（`komodo`）上开发；本仓库补丁已按本地 `alioth` 源码重新生成，可直接 `git apply`。

English: [README.md](README.md)

---

## 功能特性

- 向**所有 App**（含百度地图等强 LBS）稳定输出伪造 GPS
- 封堵旁路：GPS HAL、基站、Wi-Fi 扫描、GNSS 原始测量、NMEA、NetworkCapabilities 中的 WifiInfo
- 快捷设置磁贴，手机端独立开关/改坐标
- 仿真抖动（±2–5 m）与缓慢漂移
- 激活时关闭 Wi-Fi / BLE「始终扫描」，避免 SDK 把「扫描开着但 0 AP」判成模拟环境

---

## 架构概览

```
Settings.Global["fake_location_coords"] = "纬度,经度"
        │
        ▼
FakeLocationManager（单例，system_server）
        │
        ├─► LocationManagerService.getLastLocation()          [拦截]
        ├─► LocationProviderManager.onReportLocation()        [替换]
        ├─► GnssLocationProvider.handleReportLocation()       [HAL 边界替换]
        ├─► GnssLocationProvider.onSetRequest()               [主动注入循环]
        ├─► GnssNmeaProvider                                  [合成 NMEA]
        ├─► GnssMeasurementsProvider                          [静默]
        ├─► GnssNavigationMessageProvider                     [静默]
        ├─► ConnectivityService（WifiInfo）                   [脱敏]
        ├─► WifiServiceImpl.getScanResults() / startScan()    [压制]
        └─► PhoneInterfaceManager（基站相关接口）               [压制]
```

---

## 仓库内容

**不是**可独立编译的 App，而是补丁分发仓库：

| 路径 | 作用 |
|------|------|
| `0001-frameworks-base-FakeLocation.patch` | `frameworks/base`（核心 + SystemUI 磁贴） |
| `0002-Telephony-FakeLocation.patch` | `packages/services/Telephony` |
| `0003-Wifi-FakeLocation.patch` | `packages/modules/Wifi` |
| `0004-Connectivity-FakeLocation.patch` | `packages/modules/Connectivity` |
| `install_fake_location.sh` | 应用 / 检查 / 回滚四份 patch |
| `FakeLocationManager.java` 等 | 与 0001 同步的参考源文件 |

请优先用安装脚本或 `git apply`，不要只靠手拷 Java 文件（会漏改注入点）。

---

## 修改文件一览

### `frameworks/base`

| 文件 | 类型 |
|------|------|
| `.../location/FakeLocationManager.java` | **新增** |
| `LocationManagerService` / `LocationProviderManager` | 拦截定位 |
| `GnssLocationProvider` | HAL 替换 + 周期注入 |
| `GnssMeasurements` / `NavigationMessage` / `Nmea` | 压制或替换 |
| SystemUI `FakeLocationTile` + `LineageModule.kt` + 资源 | QS 磁贴 |

### 其它仓库

| 仓库 | 文件 | 作用 |
|------|------|------|
| Telephony | `PhoneInterfaceManager.java` | 基站/小区信息 |
| Wifi | `WifiServiceImpl.java` | 扫描结果 / startScan |
| Connectivity | `ConnectivityService.java` | WifiInfo 脱敏 |

---

## 应用补丁

### 前置条件

- 已 sync **LineageOS 23.2**，目标机 **`alioth`**（其它机型也可用同一套 framework 补丁）
- 构建环境就绪

### 方式 A：安装脚本（推荐）

```bash
# 默认源码根目录 ~/android/lineage
./install_fake_location.sh

# 指定目录
./install_fake_location.sh /path/to/lineage

# 仅检查能否 apply
./install_fake_location.sh --check

# 回滚
./install_fake_location.sh --reverse
```

### 方式 B：手动 git apply

```bash
cd $ANDROID_BUILD_TOP

cd frameworks/base && git apply /path/to/0001-frameworks-base-FakeLocation.patch
cd $ANDROID_BUILD_TOP/packages/services/Telephony && git apply /path/to/0002-Telephony-FakeLocation.patch
cd $ANDROID_BUILD_TOP/packages/modules/Wifi && git apply /path/to/0003-Wifi-FakeLocation.patch
cd $ANDROID_BUILD_TOP/packages/modules/Connectivity && git apply /path/to/0004-Connectivity-FakeLocation.patch
```

`repo sync` 后若 context 漂移：

```bash
git apply --reject --whitespace=fix /path/to/patch
# 手动处理 .rej
```

---

## 编译与刷机（alioth）

### 完整 ROM（推荐）

Wi-Fi（`com.android.wifi`）与 Connectivity（`com.android.tethering`）以 **APEX** 交付。要带上 0003/0004，请打完整包：

```bash
source build/envsetup.sh
breakfast alioth
mka bacon
# 或 brunch alioth
```

刷机包路径：

```text
out/target/product/alioth/lineage-*.zip
```

### 增量（仅部分模块）

适合只改 GPS / 磁贴时调试——**不会**更新 Wifi/Connectivity APEX：

```bash
mka services SystemUI TeleService

adb root && adb remount
adb push out/target/product/alioth/system/framework/services.jar /system/framework/services.jar
adb shell rm -f /system/framework/oat/arm64/services.{odex,vdex,art}
adb push out/target/product/alioth/system_ext/priv-app/SystemUI/SystemUI.apk \
  /system_ext/priv-app/SystemUI/SystemUI.apk
adb push out/target/product/alioth/system/priv-app/TeleService/TeleService.apk \
  /system/priv-app/TeleService/TeleService.apk
adb reboot
```

---

## 使用方法

### 快捷设置磁贴

1. 下拉两次 → **编辑**
2. 找到 **「伪造位置」** 拖入面板
3. **单击（关）** → 输入 `纬度,经度` → 确定
4. **单击（开）** → 关闭伪造
5. **长按** → 修改坐标（保持激活）

示例：`39.9042,116.4074`（天安门）

### ADB

```bash
adb shell settings put global fake_location_coords "39.9042,116.4074"
adb shell settings delete global fake_location_coords
adb logcat -s FakeLocation:D FakeLocationManager:D
```

### 注意

- 系统 **「位置」开关必须保持打开**。许多 App 在关闭位置服务时会直接拒绝定位；伪造激活时框架仍会替换真实数据。

---

## 泄漏路径封堵清单

| 路径 | 封堵位置 |
|------|----------|
| `getLastLocation()` | LocationManagerService |
| 持续更新 | LocationProviderManager + GNSS 注入循环 |
| GPS HAL | GnssLocationProvider |
| 室内无信号 | onSetRequest + Runnable |
| NMEA / 原始 GNSS | 对应 Provider |
| 基站 | PhoneInterfaceManager |
| Wi-Fi 扫描 | WifiServiceImpl + scan-always 开关 |
| WifiInfo | ConnectivityService |

---

## 关键设计说明

- **Settings.Global**：可重启保持、ContentObserver 即时生效、磁贴可写。
- **`isFakeActive()`**：避免 system_server 中 Context 为 null 导致压制逻辑不执行。
- **基站 + Wi-Fi**：云定位不依赖 GPS；`startScan()` 返回 false 避免「扫描成功但 0 AP」被判模拟。
- **机型**：补丁与机型无关；换机只改 `breakfast <codename>` 与 `out/target/product/<codename>/`。

---

## 故障排查

| 现象 | 处理 |
|------|------|
| 无磁贴 | config 是否含 `fake_location`；重编/推送 SystemUI |
| 「定位失败」 | 打开系统位置开关；logcat 是否有注入循环 |
| 仍是真实位置 | 确认 Telephony/Wifi/Connectivity 已打上；APEX 是否随完整 ROM 更新 |
| sync 后 apply 失败 | `--reject` 手修，或从工作树重新生成 diff |

---

## 维护者：重新生成 patch

在已改好的干净工作区对各 git 仓库执行 `git diff`（新文件需 `git add` / `git add -N`），覆盖四个 `000x-*.patch`，再执行：

```bash
./install_fake_location.sh --check $ANDROID_BUILD_TOP
```

当前补丁基于本地 **alioth / LineageOS 23.2 / Android 16** 源码树生成并验证。

---

## 许可与免责

改动文件沿用 AOSP/LineageOS 的 Apache 2.0 头。仅供个人学习与自用构建，风险自担。
