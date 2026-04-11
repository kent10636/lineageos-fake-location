# FakeLocation v3 — LineageOS 23.2 系统级 GPS 位置伪造

针对 **LineageOS 23.2（Android 14）** 的完整系统级虚假位置方案，在 Pixel 9 Pro XL（komodo）上开发并验证。所有拦截均在框架层实现——无需 Root 应用、无需开启"模拟位置"权限、无需对每个 App 单独配置。

> **测试环境：** LineageOS 23.2 / Android 14 / Pixel 9 Pro XL (komodo)  
> **激活方式：** `Settings.Global["fake_location_coords"]`

---

## 功能特性

- 向**所有 App**（包括百度地图）稳定输出伪造 GPS 坐标
- 封堵所有真实位置泄漏路径：GPS HAL、基站、Wi-Fi 扫描、GNSS 原始测量、NMEA
- 快捷设置（QS）磁贴，手机独立操控，无需连接电脑
- 仿真抖动（±2–5 m）与缓慢漂移，模拟自然移动轨迹
- 零残留——激活期间真实坐标不会到达用户空间

---

## 架构概览

```
Settings.Global["fake_location_coords"] = "纬度,经度"
        │
        ▼
FakeLocationManager（单例，运行于 system_server）
        │
        ├─► LocationManagerService.getLastLocation()          [拦截替换]
        ├─► LocationProviderManager.onReportLocation()        [拦截替换]
        ├─► GnssLocationProvider.handleReportLocation()       [HAL 边界替换]
        ├─► GnssLocationProvider.onSetRequest()               [主动注入循环]
        ├─► GnssManagerService（NMEA 分发）                    [合成 NMEA]
        ├─► GnssMeasurementsProvider                          [静默]
        ├─► GnssNavigationMessageProvider                     [静默]
        ├─► ConnectivityService（NetworkCapabilities/WifiInfo）[抹除]
        ├─► WifiServiceImpl.getScanResults()                  [压制]
        └─► PhoneInterfaceManager（getAllCellInfo 等）         [压制]
```

---

## 修改文件说明

### 仓库：`frameworks/base`

| 文件 | 类型 | 修改内容 |
|------|------|---------|
| `services/core/java/com/android/server/location/FakeLocationManager.java` | **新增** | 核心单例：从 `Settings.Global` 读取坐标，注册 `ContentObserver` 监听变更，生成 `Location` 对象和 NMEA 语句，实现抖动/漂移逻辑 |
| `services/core/java/com/android/server/location/LocationManagerService.java` | 修改 | `getLastLocation()` 激活时返回伪造位置 |
| `services/core/java/com/android/server/location/provider/LocationProviderManager.java` | 修改 | `onReportLocation()` 替换所有 provider（gps / network / passive）的定位结果 |
| `services/core/java/com/android/server/location/gnss/GnssLocationProvider.java` | 修改 | ① `handleReportLocation()` 在 HAL 边界替换真实 GPS fix；② `onSetRequest()` 管理周期注入循环的启停；③ 新增 `mFakeLocationRunnable` 字段 |
| `services/core/java/com/android/server/location/gnss/GnssMeasurementsProvider.java` | 修改 | 激活时压制原始 GNSS 测量回调；使用静态方法 `FakeLocationManager.isFakeActive()`（修复 system_server 中 Context 为 null 的 bug） |
| `services/core/java/com/android/server/location/gnss/GnssNavigationMessageProvider.java` | 修改 | 同上，压制导航电文回调 |
| `services/core/java/com/android/server/location/gnss/GnssManagerService.java` | 修改 | 将 NMEA 输出替换为 `FakeLocationManager` 生成的合成 `$GPGGA`/`$GPRMC` 语句 |
| `services/core/java/com/android/server/ConnectivityService.java` | 修改 | 抹除 `NetworkCapabilities` 中的 `WifiInfo` 字段（BSSID、SSID、MAC 地址） |
| `packages/SystemUI/src/com/android/systemui/qs/tiles/FakeLocationTile.java` | **新增** | 快捷设置磁贴：单击开关，长按修改坐标 |
| `packages/SystemUI/src/com/android/systemui/lineage/LineageModule.kt` | 修改 | `FakeLocationTile` 的 Dagger DI 绑定和 `QSTileConfig` 注册 |
| `packages/SystemUI/res/drawable/ic_fake_location.xml` | **新增** | 磁贴矢量图标 |
| `packages/SystemUI/res/values/strings.xml` | 修改 | 磁贴标签、对话框标题、错误提示等中文字符串 |
| `packages/SystemUI/res/values/config.xml` | 修改 | 将 `fake_location` 加入 `quick_settings_tiles_stock` 列表 |

### 仓库：`packages/services/Telephony`

| 文件 | 类型 | 修改内容 |
|------|------|---------|
| `src/com/android/phone/PhoneInterfaceManager.java` | 修改 | 压制 `getAllCellInfo()`、`getCachedCellInfo()`、`requestCellInfoUpdateInternal()` 三个接口——**根本原因修复**：百度地图会将基站扫描结果上传至百度云定位服务，即使不开 GPS 也能达到 <50 m 精度；即使没有 SIM 卡也可被利用 |

### 仓库：`packages/modules/Wifi`

| 文件 | 类型 | 修改内容 |
|------|------|---------|
| `service/java/com/android/server/wifi/WifiServiceImpl.java` | 修改 | 激活时向 App 返回空 Wi-Fi 扫描结果，阻止 AP 指纹上报 |

### 仓库：`packages/modules/Connectivity`

| 文件 | 类型 | 修改内容 |
|------|------|---------|
| `service/src/com/android/server/ConnectivityService.java` | 修改 | 激活时抹除 `NetworkCapabilities` 中的 `WifiInfo` 字段（BSSID、SSID、MAC 地址），阻止 App 通过 Wi-Fi AP 身份反查真实位置 |

---

## Patch 文件

本仓库提供四份 patch，分别对应四个 git 仓库：

```
0001-frameworks-base-FakeLocation-v3.patch     # frameworks/base（含新增文件）
0002-Telephony-FakeLocation-v3.patch           # packages/services/Telephony
0003-Wifi-FakeLocation-v3.patch                # packages/modules/Wifi
0004-Connectivity-FakeLocation-v3.patch        # packages/modules/Connectivity
```

---

## 在新源码树上应用

### 前置条件

- 已 `repo sync` LineageOS 23.2 源码（komodo 目标机型）
- Android 构建环境就绪（`envsetup.sh`、`breakfast komodo`）
- 本仓库的三份 `.patch` 文件

### 第一步：应用 patch

```bash
cd $ANDROID_BUILD_TOP

# frameworks/base
cd frameworks/base
git apply /path/to/0001-frameworks-base-FakeLocation-v3.patch
cd $ANDROID_BUILD_TOP

# Telephony
cd packages/services/Telephony
git apply /path/to/0002-Telephony-FakeLocation-v3.patch
cd $ANDROID_BUILD_TOP

# Wifi
cd packages/modules/Wifi
git apply /path/to/0003-Wifi-FakeLocation-v3.patch
cd $ANDROID_BUILD_TOP

# Connectivity
cd packages/modules/Connectivity
git apply /path/to/0004-Connectivity-FakeLocation-v3.patch
cd $ANDROID_BUILD_TOP
```

若因 LineageOS 版本差异导致 context 不匹配，可尝试：

```bash
git apply --reject --whitespace=fix /path/to/patch
# 然后手动处理 .rej 文件
```

### 第二步：编译

```bash
source build/envsetup.sh
breakfast komodo

# 方案 A：增量编译（仅编译修改模块，速度快）
mka services          # 生成 services.jar（frameworks/base 修改）
mka SystemUI          # 生成 SystemUI.apk（磁贴 UI 修改）
mka TeleService       # 生成 TeleService.apk（Telephony 修改）

# 方案 B：完整编译 ROM
mka bacon
```

### 第三步：推送到设备（无需完整 OTA）

```bash
adb root
adb remount

# 推送 services.jar，清除旧的 odex
adb push out/target/product/komodo/system/framework/services.jar /system/framework/services.jar
adb shell rm -f /system/framework/oat/arm64/services.{odex,vdex,art}

# 推送 SystemUI.apk，清除旧的 odex
adb push out/target/product/komodo/system_ext/priv-app/SystemUI/SystemUI.apk /system_ext/priv-app/SystemUI/SystemUI.apk
adb shell rm -f /system_ext/priv-app/SystemUI/oat/arm64/SystemUI.{odex,vdex}

# 推送 TeleService.apk（如 Telephony 有修改）
adb push out/target/product/komodo/system/priv-app/TeleService/TeleService.apk /system/priv-app/TeleService/TeleService.apk

adb reboot
```

---

## 使用方法

### 方式一：快捷设置磁贴（手机独立操控，无需电脑）

1. 从屏幕顶部下拉两次，展开完整快捷设置面板
2. 点击右下角**编辑（铅笔图标）**
3. 在"更多磁贴"中找到**"伪造位置"** → 长按拖到常用区域 → 保存
4. **单击磁贴**（灰色/关闭）→ 弹出输入框，填入坐标 → 确定 → 磁贴变蓝/激活
5. **单击磁贴**（蓝色/激活）→ 立即关闭，恢复真实位置
6. **长按磁贴** → 弹出输入框修改坐标（不中断激活状态）

> 坐标格式：`纬度,经度`，例如 `39.9042,116.4074`（天安门广场）

### 方式二：ADB 命令

```bash
# 激活
adb shell settings put global fake_location_coords "39.9042,116.4074"

# 关闭
adb shell settings delete global fake_location_coords
```

### 注意事项

- **设备的"位置/GPS"开关必须保持开启**。百度地图若检测到 GPS 关闭会直接拒绝提供定位服务。框架层会拦截所有真实数据，GPS 打开并不会泄漏真实位置。

---

## 关键设计决策

### 为什么使用 `Settings.Global` 而非文件？

v1/v2 版本使用 `/data/local/tmp/fake_location.txt` 文件作为触发器。迁移到 `Settings.Global` 的优势：
- `ContentObserver` 监听变更，缓存即时失效，切换无延迟
- 无需管理文件权限
- QS 磁贴无需 `WRITE_EXTERNAL_STORAGE` 即可写入

### 为什么要 `isFakeActive()` 静态方法？

`GnssMeasurementsProvider` 和 `GnssNavigationMessageProvider` 运行在 `system_server` 进程内。在该进程中 `ActivityThread.currentApplication()` 返回 `null`，导致原本的 `getInstance(ctx)` 模式永远拿不到 Context，拦截逻辑从未执行。静态方法直接访问已初始化的单例：

```java
public static boolean isFakeActive() {
    FakeLocationManager inst = sInstance;
    return inst != null && inst.isFakeLocationActive();
}
```

### 为什么要修改 `PhoneInterfaceManager`（基站接口）？

百度地图**不需要 GPS 信号**就能实现高精度定位。即使 GPS 数据已被伪造，百度仍会将基站扫描结果上传到百度云 LBS（Location Based Service）定位服务，通过基站指纹匹配精度可达 <50 m。**更关键的是，即使手机没有 SIM 卡**，设备也会被动扫描附近基站并上报。封堵这三个接口是让伪造位置最终稳定生效的根本所在。

### 为什么需要 `mFakeLocationRunnable` 主动注入循环？

`GnssLocationProvider.handleReportLocation()` 只在 GPS HAL 上报真实 fix 时触发——室内无卫星信号时永远不触发。如果没有注入循环，`requestLocationUpdates()` 的监听器（包括百度地图）将收不到任何回调，直接显示"定位失败"。注入循环每隔 `max(请求间隔, 1000)` ms 主动调用 `reportLocation()`，完整模拟真实 GPS 定位的推送行为。

---

## 泄漏路径完整封堵清单

| 路径 | 封堵组件 | 说明 |
|------|---------|------|
| `LocationManager.getLastLocation()` | `LocationManagerService` 补丁 | 首次位置请求 |
| `LocationManager.requestLocationUpdates()` | `LocationProviderManager` + 注入循环 | 持续位置更新 |
| GPS HAL fix | `GnssLocationProvider.handleReportLocation()` | HAL 边界替换 |
| 主动 GPS 注入 | `GnssLocationProvider.onSetRequest()` + Runnable | 室内无信号时也能推送 |
| NMEA 语句 | `GnssManagerService` 补丁 | `$GPGGA`/`$GPRMC` 替换为合成数据 |
| 原始 GNSS 测量 | `GnssMeasurementsProvider` 补丁 | 载波相位、伪距等 |
| GNSS 导航电文 | `GnssNavigationMessageProvider` 补丁 | 星历数据 |
| 基站扫描 | `PhoneInterfaceManager` 补丁 | **根本原因**：百度云 LBS 定位 |
| Wi-Fi AP 扫描 | `WifiServiceImpl` 补丁 | BSSID/信号指纹 |
| Wi-Fi BSSID（网络能力） | `ConnectivityService` 补丁（packages/modules/Connectivity） | NetworkCapabilities 中的 WifiInfo |

---

## 故障排查

**快捷设置编辑页看不到"伪造位置"磁贴**  
→ 检查 `SystemUI/res/values/config.xml` 中的 `quick_settings_tiles_stock` 是否包含 `fake_location`；重新编译并推送 `SystemUI.apk`。

**百度地图显示"定位失败"**  
→ 设备的"位置"开关未开启。请在系统设置中打开 GPS。

**百度地图仍定位到真实位置**  
→ 运行 `adb logcat -s FakeLocation:D` 检查日志：
- 没有 `fake loop started` → `onSetRequest` 补丁未生效
- 没有 `suppressing getAllCellInfo` → Telephony 补丁未生效
- 没有 `WifiInfo sanitized` → ConnectivityService 补丁未生效

**GNSS 原始测量未被压制**  
→ 确认 `GnssMeasurementsProvider` 使用的是 `FakeLocationManager.isFakeActive()`（静态方法），而非 `getInstance(ctx)`（ctx 在 system_server 中为 null）。

**`git apply` 报错"does not exist in index"**  
→ patch 生成时基于特定 commit，新源码行号可能偏移。改用 `git apply --reject` 后手动处理 `.rej` 文件，或参照本文档逐块手动添加代码。
