# O2O · 华为穿戴 → OPPO 健康（1.0.0 正式版）

> **O2O** = O 到 O 的桥接：一端 HarmonyOS 穿戴（华为手环 / 手表），一端 OPPO 健康。

把华为手环 / 手表（重点适配 **华为手环 9 / Band 9**）的健康数据通过 BLE 私有协议直接读到本机，再借助 LSPosed 模块写入 OPPO 健康。**不需要华为运动健康在后台运行**，也**不需要系统蓝牙配对**：手环由 O2O 独占直连，通知、天气、运动记录与数据入表全部由本机桥接完成。

本版为 **1.0.0 正式版**，使用仓库内置的固定签名密钥构建（`assembleRelease`）。与 3.4.0 共用同一证书，**直接覆盖安装即可，不会掉配对**。

---

## 1.0.0 解决了什么（真机 11 项反馈）

| 反馈 | 根因 | 本版处理 |
|---|---|---|
| OPPO 健康「设备偏好设置」点进去提示「已与设备断开连接」，实际已连接 | 宿主页读自己的连接管理器 / 缓存快照，而不是我们注入的设备卡；静默超时还会被判为断开 | 新增受控的通用连接状态 Hook、扩展误导 Toast 文案拦截；服务每 20 秒刷新 `band-state.connected/lastUpdateMs` 心跳；连接就绪立即推送一次状态；Root 增强里提供「重启 OPPO 健康并刷新设备卡」 |
| 微信运动添加设备提示「没有可用设备」 | 同上，宿主设备列表缓存未重建 | 同上；重启 OPPO 健康后按最新快照重建设备卡 |
| 手环天气只有当前数据，未来几天不显示 | OPPO 健康天气快照的 `daily/hourly` 可能为空；`WeatherSync` 的能力位应答会跳过预报字段 | 新增独立天气源 `OpenMeteoWeather`（当前 / 24 小时 / 未来 7 天，联网后自动缓存），重写 `HuaweiWeatherSource` 合并逻辑，并强制 `WeatherSync` 关键 support bits 确保多日数据真正下发；环境诊断新增「多日天气」行显示缓存与城市 |
| 手环室内步行运动没同步到 OPPO 健康 | bandcore 未移植华为原生 workout 文件协议；现成 `OHealthSportWriter` 需要 `sport_session` 记录 | 新增 `WorkoutDetector`，按分钟步数 + 心率识别运动段（室内步行 → 室内健走 `19` / 室内跑步 `10`），在 `HealthBridge` 生成 `sport_session` 并走已有表 1004 写入链路；同步概览与诊断行显示识别段数 |
| 「系统蓝牙设置」按钮不知道有什么用，已连接时系统设置也发现不了设备 | 独占 BLE 直连**不经过系统蓝牙配对**，该入口本身就是误导 | 删除该按钮；使用说明与诊断明确说明无需系统蓝牙配对 |
| 环境诊断里「已配对华为穿戴」没有意义 | 同上：系统配对列表里永远不会有 bridge-owned 手环 | 删除该诊断行，改为「Root 权限 / 多日天气 / 运动记录」三项真实状态；蓝牙行只显示适配器开关 |
| 同步概况看不懂是计数还是数值 | 缺少类型说明 | 「同步概览」加总类型提示行，四个磁贴各加子文案（心率/血氧/步数、深睡/浅睡/REM、队列/运动/睡眠、分钟前更新） |
| Root 环境下可以用 Root 把上述问题一次性解决 | 之前没有 Root 能力入口 | 新增「Root 增强」按钮 + 对话框：一键授权并优化、停用/卸载/恢复华为运动健康、重启 OPPO 健康；卸载需二次确认，执行结果逐条显示；环境诊断新增 Root 状态行 |
| 使用说明应直接卸载华为运动健康 | 旧教程仍保留「先断开 / 关闭权限 / 系统蓝牙配对」等分支 | App 内使用说明与本文档统一为**唯一路径：直接卸载华为运动健康** |
| 教程和 README 过时 | 仍是 3.x 历史主线 | 本文档重写为 1.0.0 正式版 |
| 构建正式版，后续签名保证一致 | 之前是 `assembleDebug` + 仅 debug 固定签名 | `versionCode 8` / `versionName 1.0.0`、`module.prop` 同步、release 与 debug 共用 `o2o` signingConfig、CI 改为 `assembleRelease`、工件 `o2o-1.0.0-release` |

---

## 环境要求

- **Root**（KernelSU / Magisk）+ **LSPosed 2.2+（libxposed API 102）或 Vector**。
- **ColorOS 15+ / Android 12+**，`com.heytap.health`（OPPO 健康）已安装。
- 华为手环 / 手表；已适配 Band 9（`Kimi-B29FB`）等 BLE 设备。
- **直接卸载「华为运动健康」**：手环同一时间只允许一个 App 连接，卸载后蓝牙不再被抢占。
- Android 8.0+（`minSdk 26`），构建用 `compileSdk 35` / JDK 17。

> Root 是可选的：没有 Root 也能正常桥接，只是无法使用「Root 增强」里的一键授权、卸载华为健康、重启 OPPO 健康等快捷操作。

---

## 安装与升级

1. 从 GitHub Actions 最新构建下载工件 **`o2o-1.0.0-release`** 中的 `app-release.apk`。
2. 安装。**从 3.4.0 覆盖安装即可**——3.4.0 与本版共用同一固定签名，配对密钥、OPPO 绑定 ID、历史数据全部保留，`BootReceiver` 会自动恢复桥接，无需重新点「开始连接手环」。
   - 若你来自 **3.3.0 或更早**（那时每次 CI 生成的 debug 签名都不同），安装时可能提示「签名冲突 / 应用未安装」，**仅需卸载一次旧版再装**。卸载后 App 会从系统蓝牙配对记录找回手环地址自动重连，首次可能需在手环上确认一次。
   - 从 3.4.0 起签名固定，之后所有版本直接覆盖安装。
3. 在 LSPosed 启用「O2O」，作用域勾选 `com.heytap.health`、`com.heytap.mydevices`、`com.coloros.alarmclock`，**重启手机**，并打开一次 OPPO 健康让账户被采纳。
4. 打开 O2O，授予「附近的设备」权限，点「开始连接手环」。首次连接按手环屏幕提示确认一次。
5. 建议点「Root 增强 → 一键授权并优化」：自动授予运行时权限、开启通知使用权、允许自启动 / 关联启动、加入电池白名单。
6. 点「通知使用权」授权后，手机通知才会推送到手环；点「电池优化白名单」保持后台持续同步。

> **为什么不需要系统蓝牙设置？** 本 App 走 BLE 私有通道（`FE86/FE01/FE02`）+ HiChain 认证独占直连，不经过系统蓝牙配对。因此系统蓝牙设置里看不到这台手环是正常的，App 也不再提供该入口。

---

## 功能说明

### 数据同步（手环 → OPPO 健康）

| 数据 | 链路 |
|---|---|
| 步数 / 心率 / 血氧 | bandcore 分钟级解析 → `HealthBridge` 生成 `Measurement` → 本地队列 → LSPosed 反射写入 OPPO 健康表 1001 / 1002 / 1008 / 1014 |
| 睡眠 | TruSleep 分期拼接后写入睡眠表（**待真机产生一晚记录后最终确认**） |
| 运动记录 | `WorkoutDetector` 由分钟步数 + 心率推断运动段 → `sport_session` → `OHealthSportWriter` 写入表 1004 |

> 华为原生 workout 文件协议未移植：运动段是**推断**的。步数、心率、时长来自真实手环数据，距离与卡路里为估算值；室内步行显示为「室内健走」。详见「已知限制」。

### 天气（手机 → 手环）

- 当前天气 + 24 小时逐时 + 未来 7 天预报。
- 两路数据源：OPPO 健康天气快照 + 内置独立天气源 `OpenMeteoWeather`（Open-Meteo，联网后自动缓存，城市名取自健康快照）。
- 服务启动预热、每 30 分钟刷新，并强制 `WeatherSync` 关键能力位，避免预报字段被跳过。

### 通知（手机 → 手环）

`BridgeNotificationListener` 监听通知 → `BandSession.sendNotification()` 下发。需开启「通知使用权」。

### OPPO 健康里的设备显示

设备名显示中文零售名「华为手环 9」等，设备图使用内置 PNG（`android.resource://` URI，离线生效）。图为内置绘制的形态示意图，非华为官方产品照。

### Root 增强（可选）

| 操作 | 作用 |
|---|---|
| 一键授权并优化 | `pm grant` 蓝牙/通知权限、`cmd notification allow_listener`、`cmd deviceidle whitelist`、后台运行、`app_process` 开启 ColorOS 自启动 / 关联启动 |
| 停用华为运动健康（可逆） | `pm disable-user --user 0 com.huawei.health`，可用「恢复」还原 |
| 卸载华为运动健康（保留数据） | `pm uninstall -k`，**需二次确认**；卸载后手环蓝牙由 O2O 独占 |
| 恢复华为运动健康 | `pm enable com.huawei.health` |
| 重启 OPPO 健康并刷新设备卡 | `am force-stop com.heytap.health` + 通知 `bandDisplay` 变更，让设备卡 / 偏好设置 / 微信运动按最新状态重建 |

所有命令均由固定常量拼装，不接受用户输入；无 Root 或 `su` 被拒时全部 best-effort，不影响正常桥接。

---

## 常见问题

**Q：设备偏好设置 / 微信运动仍提示「已断开」或「无可用设备」？**
这些页面读的是 OPPO 健康自己的连接管理器缓存，不是我们注入的设备卡。请点「Root 增强 → 重启 OPPO 健康并刷新设备卡」，再重新打开一次 OPPO 健康。本版已加入连接状态 Hook 与 20 秒心跳来减少这类误判，但宿主不同版本的锚点仍需真机确认。

**Q：手环天气还是只有当天？**
看「环境诊断 → 多日天气」：显示「等待首次联网获取」说明 App 还没拿到城市或没联网。联网并让 OPPO 健康刷新一次天气快照后会自动补齐。

**Q：运动记录没出现？**
看「环境诊断 → 运动记录」的识别段数。运动段由分钟步数与心率推断，短时 / 低强度活动可能不被识别；阈值需要按真机数据调整。

**Q：更新后会不会又要重新配对？**
不会。1.0.0 与 3.4.0 起使用固定签名，覆盖安装不卸载，配对密钥与绑定 ID 保留；`BootReceiver` + `onResume` 兜底会自动恢复服务。

---

## 数据流

```
华为手环 9 ──BLE 私有协议(HiChain 认证)──> bandcore
      ↓ 分钟级 步数 / 心率 / 血氧 / 静息心率 / TruSleep / 运动段推断
HealthBridge ──> 本地测量队列(SQLite) ──HealthQueueProvider──>
LSPosed Hook(com.heytap.health) ──反射──> OPPO 健康数据库 + 首页缓存

OPPO 健康天气快照 + OpenMeteoWeather ──> HuaweiWeatherSource ──> WeatherSync ──> 手环
手机通知 ──> BridgeNotificationListener ──> BandSession.sendNotification() ──> 手环
```

---

## 构建与自测

```bash
bash ./selftest.sh                    # 协议层离线自测，298 项，不需要手环 / Android SDK
./gradlew :app:assembleRelease        # APK: app/build/outputs/apk/release/app-release.apk
./gradlew :app:assembleDebug          # 调试版，与 release 共用同一签名证书
```

GitHub Actions（`push` / `PR` / 手动触发）先跑离线自测，再编译 release APK，校验包内 Xposed 元数据、内置设备图与固定签名证书，最后上传工件 `o2o-1.0.0-release`。

> `app/o2o-debug.keystore` 是仓库内提交的自分发密钥，仅用于本项目自用构建，**切勿用于应用商店正式发布**。正因为 debug 与 release 共用它，用户才能从 3.4.0 无缝覆盖升级。

---

## 验证边界（不夸大）

已验证：

- 协议核心 298 项离线自测全部通过（TLV、帧、CRC、分片、时间换算、RRI、睡眠拼接）。
- 真机（HUAWEI Band 9 / `Kimi-B29FB`，ColorOS）：HiChain 认证并独占 BLE 建链；步数 / 心率 / 血氧写入 OPPO 健康；手机通知推送到手环、天气在手环显示；LSPosed Hook 锚点在该机版本下命中。
- 编译期检查：模块注册文件、Provider 声明、反射写入链均参与构建。
- 固定签名证书指纹一致性（下载产物后校验）。

仍待真机确认：

- 睡眠数据（手环重置后本地暂无记录，需产生一晚睡眠后确认 TruSleep 拉取与阶段映射）。
- 多日天气在手环端的实际展示条数、运动段识别准确性与 `sport_session` 写入表 1004 的最终结果。
- 新增连接状态 Hook 在不同 ColorOS / OPPO 健康版本下的锚点命中情况。
- 更多华为手表（GT / WATCH 依赖 RFCOMM 链路，BLE 建链可能不适用）。

App 里「同步概览」磁贴、环境诊断行，以及 LSPosed 日志中的 `OHEALTH_HOOKS_READY`、`OHEALTH_IMPORT_HOOK_INSTALLED` 等标记，可用来定位卡在哪一环。

---

## 已知限制

- 手环需卸载 / 停用华为运动健康；一次只能被一个 App 连接。
- 运动段为推断结果，非华为原生 workout 数据；距离与卡路里是估算值。
- 天气图标使用 OPPO 天气码 → WMO 的近似映射，非逐码精确对应。
- 手环记录粒度约 1 分钟，不是逐拍实时；逐拍流需按需开启。
- 手环本地保留：分钟数据约 10 天、科学睡眠约 60 晚、压力 / 情绪约 30 天。
- 固件升级可能改变私有协议，导致桥接失效。
- 设备图为内置绘制示意图；如需官方渲染图，替换 `app/src/main/assets/` 与 `app/src/main/res/drawable-nodpi/` 下同名 PNG。
- 本项目为非官方逆向实现，健康数据仅供参考，不作医疗诊断依据。

---

## 许可与致谢

AGPL-3.0-or-later。协议层移植自
[Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge) / `huawei-band-bridge`，
OPPO 写入层移植自 [Miband-OPlusBridge-fly](https://github.com/zhushao233/Miband-OPlusBridge-fly)；
参考实现研究包括 [MiaM1ku/Miband-OPlusBridge](https://github.com/MiaM1ku/Miband-OPlusBridge) 与 H2O 分支。
来源与版权声明见 `NOTICE.md`。与华为、OPPO 无关，非官方项目。
