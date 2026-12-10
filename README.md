# O2O · 华为穿戴 → OPPO 健康（1.2.0 正式版）

> **O2O** = O 到 O 的桥接：一端 HarmonyOS 穿戴（华为手环 / 手表），一端 OPPO 健康。

把华为手环 / 手表通过 BLE 私有协议直接读到本机，再借助 LSPosed 模块写入 OPPO 健康。**不需要华为运动健康在后台运行**，也**不需要系统蓝牙配对**：手环由 O2O 独占直连，健康数据、通知、天气、运动、压力、音乐与闹钟均由本机桥接完成。

> **AI 开发免责声明**：本项目由 AI 辅助开发与维护，非华为、OPPO 官方产品，也未获得任何厂商授权。代码按 AGPL-3.0-or-later 开源，不保证在所有机型 / 固件 / ColorOS 版本上可用；使用风险与数据备份由使用者自行承担，作者与贡献者不对任何损失负责。健康数据仅供参考，不作医疗诊断依据。

> **验证范围**：目前仅在 **华为手环 9（KIM-B19 / KIM-B29）** 真机完成主要链路验证。手环 6–8 / 10 / 11 与 WATCH GT / FIT / Ultimate / WATCH 系列的代号、中文名与内置模拟图属于协议兼容扩展，**尚未逐台真机确认**。1.2.0 起手表与手环共用同一套 BLE + HiChain 独占直连路径。

---

## 1.2.0 新增了什么

| 需求 | 本版处理 |
|---|---|
| 「测试找手机响铃」不停震动、没意义 | 彻底移除该按钮与 `FindPhoneBridge.start()` UI 入口；找手机只保留手环按键触发、通知里可停止 |
| 编辑手环闹钟不需要 | 删除 JSON 编辑器与 `btn_alarm_write`；闹钟改为完全跟随手机时钟 |
| 新建手机闹钟手环不响应 | 监听 `AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED`（`AlarmBridge.AlarmChangedReceiver` 动态注册在前台服务内），手机闹钟新建 / 修改 / 删除后 1 秒内强制写入手环 1 号槽；心跳去重从 15 分钟降到 60 秒，并用签名判断变化；重连也强制 `syncNow()`。另有「手机闹钟实时映射」开关 |
| 设备空间中没有手环 | 两处根因修复：`DeviceCardProvider` 的陈旧 `spaceYielded()` 不再无限隐藏卡片（只有 2 分钟内真实 SDK 卡才让位）；`EntryPoint` 为 `com.heytap.mydevices` 增加独立分支并 `nudgeDeviceCards()` 通知 Provider URI + 发 3 个刷新广播，不再被 `MI_PACKAGE` 门槛挡住。Root 页新增「刷新设备空间手环卡片」可执行操作 |
| 压力 / 脉搏波类功能需要软件端开启 | 研究 Gadgetbridge / joyofit 后拆成三个可持久化开关：自动压力检测 `0x20/0x09`、连续心率 / 自动血氧 / TruSleep `0x07/0x17,0x24,0x16`、脉搏波与心律失常能力清单（`feature_CN_device.txt` 含 `com.huawei.health.pwvdetection`、`com.huawei.watch.health.arrhythmia`）。每次连接按设置重发，模拟华为运动健康；UI 在「连接 → 健康检测能力」 |
| 手环端 7 天天气仍为空 | 按 GB / joyofit 的硬约束重建天气包：exactly **24 条 hourly + 8 条 daily**；hourly 不足用外推补齐；daily 时间戳改为 `observedAt + 24h*i` 而非当日零点；日出日落越界发 0（否则固件丢弃整包）；Open-Meteo 去掉 `forecast_hours=24`、改 `forecast_days=8` |
| 导航栏字太小 / 切换无动画 | 字号 10sp → 13sp 并加粗选中项；点击导航按左右方向做「旧页滑出 + 新页滑入」过渡动画 |
| 互联开关是三段文字 | 入睡联动、断连通知缓存、免打扰访问权限改为 `SwitchCompat` 的 ColorOS 开关行（蓝色 track + 白色 thumb） |
| 连接控制下的大块也是文字 | 电池白名单、通知使用权、Root 增强统一改为同一套 settings row；闹钟、健康能力同样用开关行 |
| 同步概况显示不全 | 「同步概览」整块可点，进入**时间线日志页**：左侧窄时间列、中间点线轴（每条日志一个点）、右侧宽内容列；新增本机 `SyncLog` 环形缓冲（最多 400 条，Probe 协议日志 + 服务状态 + 同步 / 天气 / 闹钟事件），可一键清空，不上传 |
| 顶部蓝块下部倒角 | `header_bg.xml` 上下四角全部改为 0dp，底边直角 |
| 上滑顶栏缩放 / 底栏隐藏 | 蓝色 Header 移出 ScrollView 变为固定栏；上滑时标题 34sp→20sp、副标题 14sp→11sp、色块左右各收 12dp、底部 padding 减 14dp，到阈值后**固定不动**；下滑时自动还原。底部导航上滑向下隐藏、下滑自动出现 |
| 手势横滑 / 预测性返回 | `GestureDetector` 识别横向 fling 切换四个主分区（竖向滚动不受影响）；`android:enableOnBackInvokedCallback="true"` + `OnBackPressedCallback` 实现预测性返回：子页 → 父分区 → 概览 → 退出 |
| 增加华为手表支持 | 与手环同一套支持：补齐 WATCH GT 2–7 / Pro、WATCH 3/4/5 / Pro、Ultimate / Ultimate 2、WATCH D/D2、WATCH FIT 1–4 的代号与中文名；`watchForm()` 覆盖 FIT 与手表硬件码；新增 3 张内置模拟图 `huawei_watch_gt / _fit / _ultimate`，`deviceImage()` 按系列取图；`DeviceImageStore` 提升 `PICK` 版本并按 asset 名校验，确保已注册设备换图 |
| Root 增强没有具体操作 | 改为**独立的二级页面**，8 个条目每个都真正执行一条命令并回显结果：一键授权、停用 / 卸载 / 恢复华为运动健康、重启 OPPO 健康、刷新设备空间卡片、压力校准、立即同步闹钟 |

1.1.0 已交付：华为 0x08 闹钟协议与手机闹钟镜像、WatchLink 可迁移的互联能力（免打扰静默 / 5 秒防轰炸 / 移除同步 / 断连缓存 / 找手机 / 双向低电量 / 入睡联动）、`0x20/0x09` 真实压力开关、Open-Meteo IP 定位兜底、底部液态玻璃导航与 About 页、Band 9–11 代号与模拟图、固定签名正式版。

---

## 与 WatchLink 的能力对照

WatchLink（[io.github.maimaiguanfan.watchlink](https://modules.lsposed.org/module/io.github.maimaiguanfan.watchlink)）依赖 **华为运动健康宿主进程 + 多个 ColorOS 宿主 Hook**，走「零后台、进程内直调原生协议」路线。O2O 为了摆脱华为运动健康，采用 **BLE 独占直连 + 前台服务**，所以无法直接复用它的宿主 Hook。已迁移与不可迁移的能力如下：

| WatchLink 能力 | O2O 1.1.0 | 说明 |
|---|---|---|
| 手机闹钟强提醒、表端停止 / 延后反控 | ⚠️ 部分 | 手机 → 手环镜像已实现；表端止闹 / 延后反控缺少公开报文，未实现 |
| 倒计时 / 实况窗 / 日历强提醒 / 游戏闪回 | ❌ | 依赖华为运动健康 5.55.2 / 5.2.1 宿主协议与 ColorOS 智慧服务 Hook |
| 通知静默策略、连发防轰炸、通知清理 | ✅ | 免打扰仅来电 / 短信、5 秒同应用冷却、移除同步 |
| 短时断连暂存 | ✅ | 60 秒内最多 5 条、每应用仅最新一条，重连补发 |
| 入睡联动 | ⚠️ 部分 | 暂停媒体 + 仅闹钟免打扰 + 9 小时恢复；停止短视频 / 直播未实现 |
| 充电与电量提醒 | ✅ | 手机充满 / 低电 → 手环，手环低电 → 手机 |
| 找手机 | ✅ | 手环触发手机响铃 + 震动 + 可停止通知；1.2.0 起移除 App 内手动测试按钮，避免误触一直震动 |
| 设备空间 / 控制中心磁贴 | ✅ | 通过 OPPO 健康设备卡 Hook 接入，图片内置 |
| Wi-Fi 同步 | ❌ | 依赖无线设置宿主 Hook 与华为运动健康下发 |
| 运动健康后台净化 | ❌ | O2O 直接卸载 / 停用华为运动健康，无需净化 |
| 音乐控制 / 天气 / 健康数据 | ✅ | O2O 原生能力，见下 |

---

## 环境要求

- **ColorOS 15+ / Android 12+**，`com.heytap.health`（OPPO 健康）已安装。
- **LSPosed 2.2+（libxposed API 102）或 Vector**。
- **Root**（KernelSU / Magisk）可选：没有 Root 也能正常桥接，只是无法用一键授权、卸载华为健康、重启 OPPO 健康等快捷操作。
- **直接卸载「华为运动健康」**：BLE 同一时间只允许一个 App 连手环，卸载后蓝牙不再被抢占。
- 构建用 `compileSdk 35` / JDK 17，运行 `minSdk 26`。

---

## 安装与升级

1. 下载 GitHub Actions 最新工件 **`o2o-1.2.0-release`** 中的 `app-release.apk`。
2. 从 3.4.0 / 1.0.0 / 1.0.1 / 1.1.0 **直接覆盖安装**即可：共用同一固定签名，配对密钥、OPPO 绑定 ID、历史数据全部保留，`BootReceiver` 会自动恢复桥接。
   - 来自 3.3.0 或更早（当时每次 CI 签名不同）需**仅卸载一次**旧版再装。
3. 在 LSPosed 启用「O2O」，作用域勾选 `com.heytap.health`、`com.heytap.mydevices`、`com.coloros.alarmclock`，重启手机，并打开一次 OPPO 健康让账户被采纳。
4. 打开 O2O → 「连接」页 → 授予「附近的设备」权限 → 点「开始连接手环」。首次连接按手环屏幕提示确认一次。
5. 到「连接 → Root 增强」二级页点「一键授权并优化」，并按需要执行「刷新设备空间手环卡片」。
6. 开启「通知使用权」：通知推送、通知清理、音乐读歌名都依赖它。
7. 手环刚重置时：先「Root 增强 → 压力校准」静坐 60 秒，再到「连接 → 健康检测能力」打开三个开关。
8. 「连接 → 互联开关」的三个开关按需要直接切换；免打扰访问权限需到系统设置授权。
9. 点「概览 → 同步概览」任一处可进入时间线同步日志，排查连接、天气、闹钟与写入事件。

> 系统蓝牙设置里看不到手环是正常的：O2O 走 `FE86/FE01/FE02` 私有通道 + HiChain 认证，不经过系统蓝牙配对。

---

## 界面导览

| 分区 | 内容 |
|---|---|
| 概览 | 单一状态胶囊、设备名 / 类型（手环 / 手表）、桥接通道别名、可点击的同步概览磁贴、使用说明；上滑时标题缩小、底栏隐藏 |
| 连接 | 开始 / 停止连接；ColorOS 开关行：电池白名单、通知使用权、Root 增强入口；闹钟实时映射 / 立即同步 / 只读读取；入睡联动、断连缓存、免打扰；健康检测能力三个开关 |
| 诊断 | LSPosed 模块、OPPO 健康、华为健康、蓝牙、权限、Root、多日天气、闹钟、健康开关、找手机、手环电量、免打扰、运动、压力、音乐、持久连接、通知和数据链路 |
| 关于 | 版本号、GitHub 地址、AI 开发免责声明、验证范围说明 |
| 同步日志（子页） | 时间线：左侧时间、点线轴、右侧日志正文；本机最多 400 条、可清空、不上传 |
| Root 增强（子页） | 8 个可执行的 Root 操作，每项回显命令结果；显示当前 Root 状态 |

四个主分区支持左右滑动切换、点击导航的方向性过渡动画与系统预测性返回手势；子页返回会回到进入前的分区。

---

## 功能说明

### 手环 → OPPO 健康

- 步数 / 心率 / 血氧：分钟级解析 → `HealthBridge` → 本地队列 → LSPosed 写入表 1001 / 1002 / 1008 / 1014。
- 压力：`rrisqi_data.bin` → 精确 60000 ms 连续窗口 → 表 1017。
- 睡眠：TruSleep 分期拼接 → 睡眠表。**用户已在华为手环 9 真机验证睡眠数据正常**。
- 运动：分钟步数 + 心率识别运动段 → `sport_session` → 表 1004；室内步行显示为「室内健走」，距离 / 卡路里为估算值。

### 手机 → 手环

- 天气：OPPO 健康快照 + 独立 Open-Meteo，当前 / **严格 24 条逐时 + 8 条每日**（今日 + 未来 7 天），城市名来自健康快照，缺失时用 IP 定位兜底；日出日落按本地日校验，越界发 0，避免整包被固件丢弃。
- 通知：免打扰策略、同应用冷却、移除同步、断连缓存与补发。
- 闹钟：ColorOS 时钟下一闹钟**实时**镜像到 1 号槽（`ACTION_NEXT_ALARM_CLOCK_CHANGED`），不提供编辑；可只读查看手环 5 个事件闹钟与智能闹钟。
- 音乐：歌名 / 歌手 / 播放态 → 0x25 音乐页；手环按键反控播放 / 切歌 / 音量。
- 电量：手机充满 / 低电提醒下发手环。
- 健康检测能力：`0x20/0x09` 自动压力开关、`0x07/0x17,0x24,0x16` 传感器开关、`feature_CN_device.txt` 脉搏波 / 心律失常能力清单，每次连接按 UI 开关重发。

### 手环 → 手机

- 找手机：响铃 + 震动 + 可停止通知。
- 手环低电：本地通知。
- 睡眠：暂停媒体 + 免打扰（需授权，9 小时后恢复）。
- 音乐按键：媒体键 / 音量控制。

### 持久连接

30 秒私有协议轮询 + 20 秒 `readRemoteRssi` 保活 + `CONNECTION_PRIORITY_BALANCED` + 2 秒快速重连 + 90 秒 giveup 回收 + 15 分钟看门狗。诊断页显示持续时长和累计重连次数。

---

## 构建与自测

```bash
bash ./selftest.sh                    # 协议层离线自测，298 项，无需手环 / Android SDK
./gradlew :app:assembleRelease        # APK: app/build/outputs/apk/release/app-release.apk
```

GitHub Actions 先跑离线自测，再编译 release，校验 Xposed 元数据、内置 Band 9/10/11 与 WATCH GT/FIT/Ultimate 共 7 张图片、ColorOS 开关与时间线日志资源、预测性返回配置、新增 Receiver 与固定签名证书，最后上传 `o2o-1.2.0-release`。

> `app/o2o-debug.keystore` 是仓库内提交的自分发密钥，debug 与 release 共用，保证覆盖升级不掉配对；**切勿用于应用商店正式发布**。

---

## 验证边界与已知限制

**已验证（华为手环 9）**：HiChain 认证与 BLE 独占建链；步数 / 心率 / 血氧 / 压力 / 睡眠 / 运动写入 OPPO 健康；通知、音乐控制、天气在手环显示；固定签名覆盖升级；298 项协议离线自测通过。

**待真机确认（1.2.0 新增 / 修复）**：手机闹钟实时广播在 ColorOS 上的实际触发与 1 号槽写入；压力 / 脉搏波能力清单下发后手环端入口是否出现；严格 24 + 8 天气包在手环「未来几天」页面的显示；设备空间卡片在 `com.heytap.mydevices` 刷新后是否稳定出现；折叠顶栏、横滑切页与预测性返回的手感；WATCH GT / FIT / Ultimate 各系列代号识别与专属模拟图。

**不可迁移 / 未实现**：表端止闹与延后反控、倒计时、实况窗、日历强提醒、游戏闪回、Wi-Fi 同步、运动健康后台净化、停止短视频 / 直播。原因见上方 WatchLink 对照表。

**其他限制**：一次只能有一个 App 连手环；运动段是推断；天气图标为近似映射；手表与手环共用 BLE 路径，但各型号固件对能力清单 / 天气包的兼容性尚未逐台验证；固件升级可能改变私有协议；设备图为内置示意图，非官方产品照。

---

## 许可与致谢

AGPL-3.0-or-later。协议层移植自 [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge) / `huawei-band-bridge`，OPPO 写入层移植自 [Miband-OPlusBridge-fly](https://github.com/zhushao233/Miband-OPlusBridge-fly)；参考实现研究包括 [WatchLink](https://github.com/maimaiguanfan/WatchLink)、[MiaM1ku/Miband-OPlusBridge](https://github.com/MiaM1ku/Miband-OPlusBridge) 与 H2O 分支。来源与版权声明见 `NOTICE.md`。与华为、OPPO 无关，非官方项目。
