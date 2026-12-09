# O2O · 华为穿戴 → OPPO 健康

> 应用显示名已改为 **O2O**（O 到 O 的桥接：一端 HarmonyOS 穿戴，一端 OPPO 健康）。

把华为手环 / 手表（重点适配 Band 9）的健康数据通过 BLE 直接读到本机，再借助 LSPosed 模块写入
OPPO 健康。**不需要华为运动健康在后台运行**，手环通知、天气、系统级采集与数据入表均由本机桥接完成。

### 3.4.0 更新不掉配对 / 权限与界面收尾（真机反馈）

真机反馈：更新后 App 显示「等待连接」，点连接却提示要蓝牙和定位权限（权限其实都给了）；OPPO 健康已正常连接并显示「华为手环 9」，但设备图仍不对；当前状态同时出现「已停止」和「正常」两个胶囊；桥接 ID 是 `miband11_18…`；更新后配对似乎掉了；图标里蓝色 O 与蓝色背景重叠。逐项定位与修复：

| 反馈 | 根因 | 修复 |
|---|---|---|
| 提示需要蓝牙 / 定位权限，但都给过了 | `checkPermissions()` 把 4 组权限一起当硬门槛；`BLUETOOTH_SCAN` 未声明 `neverForLocation`，Android 12+ 因此连带要求定位；失败文案写死「需要蓝牙与定位权限」，ColorOS 返回空 `grantResults` 时还静默失败 | `BLUETOOTH_SCAN` 加 `usesPermissionFlags="neverForLocation"`，定位权限降到 `maxSdkVersion=30`；连接只以 `BLUETOOTH_CONNECT` + `BLUETOOTH_SCAN` 为硬门槛，`POST_NOTIFICATIONS` 不再阻塞；以**实时授权状态**为准，缺失时显示精确权限名并提供「仍要连接」/「去设置」；环境诊断新增「运行权限」行 |
| 「当前状态」后面同时显示「已停止」和「正常」 | 标题右侧并排了 `status_chip` 与 `link_chip` 两个胶囊 | 移除 `link_chip`，只保留**一个**综合状态：已停止 / 需关注 / 运行中；链路阶段与错误保留在「环境诊断 → 数据链路」 |
| OPPO 侧桥接 ID 是 `miband11_18…`（小米手环字样） | 沿用上游小米手环桥接模块的 ID 前缀 | 全新安装改用中性 `o2o_hw_` 前缀，Hook 同时兼容新旧两种；**已绑定设备的 ID 原样保留**（改动会让 OPPO 健康当成新设备、丢历史数据）；App 界面只显示 `O2O-HW-XXXXXX` 别名，原始内部 ID 不再露出 |
| 更新软件后配对掉了 | **真正根因**：GitHub Actions 每次在新 runner 上生成随机 `~/.android/debug.keystore`，实测 v3.3.0 与 v3.4.0 的签名证书指纹不同 → 系统拒绝覆盖安装，只能先卸载 → 配对密钥、绑定 ID 全部清空；次要原因是更新杀进程后前台服务不会自动回来 | ① 仓库内置固定 `app/o2o-debug.keystore` 并在 `build.gradle` 配置 `signingConfigs.debug`，**此后每次构建签名一致，可直接覆盖安装**；② 新增 `BootReceiver` 监听 `MY_PACKAGE_REPLACED` / `BOOT_COMPLETED` 自动拉起服务，持久化「已启用」意图，`MainActivity.onResume()` 兜底恢复；③ 即使应用数据被清空，`seedBondedAddress()` 也会从系统蓝牙配对记录找回手环地址自动重连 |
| 设备图片仍不是华为手环 9 | 旧实现用私有文件 `content://`，依赖异步拷贝 + 跨进程 `openFile()` 校验；竞态或宿主缓存失效时会回退到 OPPO 自带默认图 | 内置 PNG 同时放进 `res/drawable-nodpi`，改用 `android.resource://` URI：Glide 直接加载、安装即生效、覆盖更新稳定；补齐 `icon2DUrl` / `mIcon2DUrl` 字段；服务启动时递增卡片 revision 强制宿主重新拉卡 |
| 图标里蓝色 O 与蓝色背景重叠 | 左节点填充色与背景同为 `#0A59F7` | 两个 O 改为**白色外环 + 品牌色内芯**（HarmonyOS 蓝 / OPPO 绿），白环把节点从蓝底上框出来 |

> 设备图仍是内置绘制的形态示意图（非华为官方产品照），替换 `app/src/main/assets/` 与
> `app/src/main/res/drawable-nodpi/` 下同名 PNG 即可换成官方渲染图。
> 权限说明：Android 12+ 起 BLE 扫描不再需要定位权限；`POST_NOTIFICATIONS` 只影响状态通知的可见性，
> 不授予也能正常桥接数据。

### 3.3.0 设备身份与系统风格（真机已验证数据面）

真机确认：运动数据、心率、血氧已同步到 OPPO 健康；手机通知与天气也已下发到手环。睡眠数据待手环重新产生记录后验证。本版解决「名称是代码、图片不对、界面不好看」：

| 诉求 | 处理 |
|---|---|
| OPPO 健康显示 `Kimi-B29FB` 代码 | `BandCatalog` 新增华为代号/型号 → 中文零售名映射（`Kimi`/`KIM-B19` → **华为手环 9**，另覆盖 Band 4–10、WATCH FIT、GT 2–5、WATCH 3/4、Ultimate 等）；`displayName()` 也能纠正**已存的历史代码名**，无需重新配对 |
| 设备图片不是华为手环 9 | `DeviceImageStore` 不再从「小米运动健康」联网下载小米手环图；改为内置绘制的 `huawei_band9.png`（手环）/ `huawei_watch.png`（手表），经 `DeviceCardProvider.openFile()` 离线提供给 OPPO 健康设备卡片，按真实型号自动选形态 |
| App 更名 | 应用名、标题、模块声明、通知渠道统一为 **O2O** |
| 状态 / 诊断是纯文字 | 「当前状态」改为可视化仪表盘：状态胶囊、设备行、桥接 ID、2×2 指标磁贴（样本 / 睡眠 / 待写入 / 最近数据）；「环境诊断」改为设置项风格的行（图标 + 标题 + 说明 + 状态胶囊 + 分隔线） |
| 按钮直角、配色不统一 | 连接控制改为圆角矩形按钮（主按钮品牌蓝 / 停止态红 / 次按钮浅色），全量配色收敛到 ColorOS 风格色板 |
| 顶部被中置摄像头挡住、看不到状态栏、副标题「桥」字占一行 | 沉浸式 edge-to-edge：透明状态栏 + 白色图标，蓝色品牌头延伸到状态栏，通过 `WindowInsets`（含 `displayCutout`）为标题加顶部避让；副标题改为单行「华为穿戴 → OPPO 健康」；移除顶部应用图标 |

> 设备图是内置绘制的示意图（非华为官方产品照），用于让设备卡片显示正确的穿戴形态；若需官方渲染图，替换 `app/src/main/assets/` 下两张 PNG 即可。

## 本版做了什么（2.0.0 重构）

上一版的问题不是「再调一调」就能修好的：协议栈只有空壳、HiChain 认证没实现、Xposed 元数据
放在了 AGP 不会打包的目录。这一版换成两套已经过真机验证的实现做底座：

| 层 | 来源 | 说明 |
|---|---|---|
| 华为 BLE 协议与认证 | `huawei-band-bridge`（移植自 Gadgetbridge，AGPL-3.0） | 完整实现 LinkParams / Normal / HiChain-Lite / 经典 HiChain（bind+reconnect），AES-GCM/HKDF、分片重组、分钟级步数/心率/血氧/TruSleep 解析 |
| OPPO 健康写入 Hook | `Miband-OPlusBridge-fly`（AGPL-3.0） | 反射写入 OPPO 健康表 1001（分钟明细）、1002（日汇总）、1008（心率）、1014（血氧）、睡眠表；首页缓存同步；设备空间卡片 |
| 模块注册 | 本项目修正 | 使用 libxposed API 102 的 `META-INF/xposed/{module.prop,java_init.list,scope.list}`，由 AGP 直接打包，不再做 APK 二次解包重签 |

## 参考实现研究（H2O / Miband-OPlusBridge 家族）

用户提供的 `H2OBridge.apk` 是 `io.github.miam1ku.mibandoplusbridge` 的一个成熟分支，教程验证组合为
一加 Ace 5 Pro / ColorOS 15 / HUAWEI WATCH GT 3。反编译与源码核对结论：

| 维度 | 参考实现 | 本项目 |
|---|---|---|
| 连接链路 | 系统蓝牙配对 + BR/EDR RFCOMM（手表）；认证后由前台服务续连 | BLE 私有通道 `FE86/FE01/FE02` + HiChain 认证 |
| 设备家族 | `GT_CLASSIC` / `WATCH_HARMONY` / `BAND_LITE` / `GENERIC`，按家族决定认证与能力位 | 按协议能力探测，型号表覆盖 Band 2–11、GT 2–7、Watch 3–6、FIT、Ultimate |
| 环境前提 | Android 15+、Root、LSPosed API 102、冻结/卸载华为运动健康、系统蓝牙配对后重启一次 | 同样需要独占 BLE；Android 8+ 可编译，实际 Hook 以 ColorOS 15 验证组合为准 |
| 写入 OPPO 健康 | Hook `com.heytap.health` / `com.heytap.mydevices`，设备空间与 OPPO 健康双卡片 | 同样的 Hook 层（来自 Miband-OPlusBridge-fly），写入步数/心率/血氧/睡眠 |
| 配对体验 | 列出系统已配对华为设备，手表端确认绑定 | 诊断区列出已配对设备与家族，并提示先在系统蓝牙配对 |

参考实现的源码仓库是 [MiaM1ku/Miband-OPlusBridge](https://github.com/MiaM1ku/Miband-OPlusBridge)（AGPL-3.0），
但公开主线只含小米穿戴；H2O 分支未公开源码，其华为 BR 协议栈通过 APK 反编译核对。

### 3.1.0 借鉴改进

- 设备目录改为华为命名/分类：GT/WATCH/Ultimate 走设备空间 WATCH 卡片，Band/FIT 走 WRISTBAND 卡片；
  OPPO 健康记录沿用参考实现已验证的 `Band` 类目。
- 新增设备家族识别（`HuaweiDeviceFamilies`），在界面显示家族与链路提示。
- 环境诊断新增「系统已配对华为穿戴」清单，并提供系统蓝牙设置快捷入口。
- LSPosed 作用域补充 `com.coloros.alarmclock`；模块声明 `autoHotReload=true`。
- 使用说明补充 Android 15 / Root / 系统蓝牙配对 / 首次重启等参考实现明确要求的前置条件。

> 说明：参考实现为手表提供 RFCOMM 链路；本项目继续使用已验证的 BLE 链路。Band 2–11 等 BLE 设备
> 走本 App；若你使用 GT/WATCH 系列且本 App 无法建链，请参考实现 APK 作为已验证方案。

### 3.2.0 数据面打通（真机反馈：已连接但 0 条数据 / 手环无天气）

真机（HUAWEI Band 9，设备型号 `Kimi-B29FB`）反馈：连接成功、LSPosed 已激活，但「已同步 0 条新记录」，心率/睡眠不进 OPPO 健康，手环也收不到天气与通知。逐层审查后定位并修复：

| 断点 | 根因 | 修复 |
|---|---|---|
| 写入 0 条 | `Measurement` 强制 `sourceFingerprint` 为 **64 位小写 hex**；原实现传明文字符串，且 `enqueue()` 把异常全部静默吞掉 | 改为 SHA-256 hex；失败原因、样本数、待写入数全部显示在状态栏 |
| Hook 不消费 | 直接写 SQLite 队列后没有 `notifyChange`，OPPO 健康的 ContentObserver 不会被唤醒 | 入队后通知 `HealthQueueProvider.URI` 与 `RECORDS_URI` |
| 天气请求被拒 | `ownership/mode` 默认 `OFFICIAL`，`WeatherSnapshotProvider.requestRefresh` 直接返回 `OFFICIAL_MODE` | 启动时置为 `NATIVE`；**不调用**会去禁用 `com.mi.health` 的 `OwnershipController.takeOver()` |
| 手环无天气 | `BandSyncService` 未实现 `Hooks.weather()` | 新增 `HuaweiWeatherSource`：请求 OPPO 健康刷新 → 读快照 → 转 Open-Meteo / WMO 格式交给 bandcore 的 `WeatherSync`；并监听快照更新即时下发 |
| 手环无通知 | 协议栈没有通知下发 API，App 也没有通知监听 | `BandSession.sendNotification()` + `BridgeNotificationListener`（用户需在系统设置开启「通知使用权」） |
| 手环未下发用户资料 | `Hooks.profile()` 未实现 | 下发中性默认资料以激活手环的卡路里/心率功能 |
| 无法定位问题 | 状态只显示「0 条」，异常全被吞 | 状态栏显示样本格数、睡眠晚数、待写入条数、最近数据时间、链路阶段与错误 |

> 桥接 ID 是 OPPO 健康绑定设备的**唯一键**：已绑定设备必须原样保留，改动会让 OPPO 健康当成一台新设备并中断历史数据（这也正是「更新不掉配对」的要求）。3.4.0 起全新安装改用中性的 `o2o_hw_` 前缀（`OHealthDeviceHook` 同时兼容 `miband11_` 与 `o2o_hw_`），App 界面只显示 `O2O-HW-XXXXXX` 别名，不再向上游用户暴露 `miband11_…` 字样。
> 天气图标使用 OPPO 天气码 → WMO 的近似映射（保留晴/多云/雨/雪/雷雨类别），非逐码精确对应。

## 环境要求（很重要）

- **LSPosed 2.2.0+（实现 libxposed API 102）或 Vector**。旧版 LSPosed 不认识 API 102 模块，
  表现就是「模块列表里找不到」——这是上一版最直接的原因。
- Root（KernelSU / Magisk），ColorOS 16/17 或兼容 ROM，`com.heytap.health` 已安装。
- **手环必须先从华为运动健康解绑**。华为手环同一时间只允许一个 App 连接。
- Android 8.0+（`minSdk 26`），构建用 `compileSdk 35` / JDK 17。

## 安装

1. 从 GitHub Actions 的最新构建下载 `huawei-band-oplus-bridge-debug` 工件中的 APK。
2. 安装 APK（debug 签名）。**3.4.0 是一次性的签名迁移**：3.3.0 及之前每个 CI 构建的
   debug 签名都不同，所以装 3.4.0 时若系统提示「签名冲突 / 应用未安装」，请先卸载旧版再装
   （**仅此一次**）。卸载会清空配对凭据，但 App 会自动从系统蓝牙配对记录找回手环地址，
   首次可能需要在手环上确认一次配对。
   **从 3.4.0 起签名固定**（仓库内置 `app/o2o-debug.keystore`），之后所有版本直接覆盖安装即可，
   配对密钥、OPPO 绑定 ID 与历史数据都会保留，`BootReceiver` 会自动恢复桥接，无需重新点连接。
   该 keystore 仅用于 debug 构建，切勿用于应用商店正式发布。
3. 在 LSPosed 中启用「O2O」，作用域勾选 `com.heytap.health`、`com.heytap.mydevices`
   和 `com.coloros.alarmclock`，然后重启手机并打开一次 OPPO 健康。
4. 打开 O2O，授予「附近的设备」权限，点「开始连接手环」。首次绑定时按手环屏幕提示确认。
5. 点「电池优化白名单」保持后台同步；点「通知使用权」授权后手机通知才会推送到手环。
6. 设备名在 OPPO 健康里显示为「华为手环 9」等中文名，图片为内置华为设备图。

## 数据流

```
华为手环 9 ──BLE 私有协议(HiChain 认证)──> bandcore
      ↓ 分钟级 步数/心率/血氧/静息心率/TruSleep
HealthBridge ──> 本地测量队列(SQLite) ──HealthQueueProvider──>
LSPosed Hook(com.heytap.health) ──反射──> OPPO 健康数据库 + 首页缓存
```

## 构建与自测

```bash
./gradlew :app:assembleDebug      # APK: app/build/outputs/apk/debug/app-debug.apk
bash ./selftest.sh                # 协议层离线自测，298 项，不需要手环 / Android SDK
```

GitHub Actions（`push`/`PR`/手动触发）会先跑离线自测，再编译 APK、校验 APK 内的 Xposed 元数据并上传工件。

## 验证边界（不夸大）

已经验证：
- 协议核心 298 项离线自测全部通过（TLV、帧、CRC、分片、时间换算、RRI、睡眠拼接）。
- 编译期检查：模块注册文件、Provider 声明、反射写入链均参与构建。
- 两个上游实现的协议/写入代码均来自有真机验证记录的项目（Band 10 完整验证，Band 7 用户反馈）。

**真机已验证（3.2.0 / 3.3.0）**：
- Band 9（`Kimi-B29FB`）在 ColorOS 上完成 HiChain 认证并独占 BLE 建链；
- 步数 / 心率 / 血氧写入 OPPO 健康并在界面显示；
- 手机通知推送到手环、天气在手环显示；
- LSPosed Hook 锚点在该机 ColorOS / OPPO 健康版本下命中。

**仍待验证**：
- 睡眠数据（手环重置后本地暂无记录，需产生一晚睡眠后确认 TruSleep 拉取与阶段映射）；
- 3.3.0 内置设备图在 OPPO 健康设备卡片上的实际渲染尺寸与裁切；
- 更多华为手表（GT/WATCH 依赖 RFCOMM，见上方边界说明）。

App 里「同步概览」磁贴与诊断行，以及 LSPosed 日志中的
`OHEALTH_HOOKS_READY`、`OHEALTH_IMPORT_HOOK_INSTALLED` 等标记，可用来定位卡在哪一环。

## 已知限制

- 手环需与华为运动健康解绑；一次只能被一个 App 连接。
- 手环记录粒度约 1 分钟，不是逐拍实时；逐拍流需按需开启。
- 手环本地保留：分钟数据约 10 天、科学睡眠约 60 晚、压力/情绪约 30 天。
- 固件升级可能改变私有协议，导致桥接失效。
- 本项目为非官方逆向实现，健康数据仅供参考，不作医疗诊断依据。

## 许可与致谢

AGPL-3.0-or-later。协议层移植自
[Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge) / `huawei-band-bridge`，
OPPO 写入层移植自 [Miband-OPlusBridge-fly](https://github.com/zhushao233/Miband-OPlusBridge-fly)；
来源与版权声明见 `NOTICE.md`。与华为、OPPO 无关，非官方项目。
