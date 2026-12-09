# Huawei Band OPlusBridge · 华为手环 → OPPO 健康

把华为手环（重点适配 Band 9）的健康数据通过 BLE 直接读到本机，再借助 LSPosed 模块写入
OPPO 健康。**不需要华为运动健康在后台运行**，手环通知、系统级采集与数据入表均由本机桥接完成。

## 本版做了什么（2.0.0 重构）

上一版的问题不是「再调一调」就能修好的：协议栈只有空壳、HiChain 认证没实现、Xposed 元数据
放在了 AGP 不会打包的目录。这一版换成两套已经过真机验证的实现做底座：

| 层 | 来源 | 说明 |
|---|---|---|
| 华为 BLE 协议与认证 | `huawei-band-bridge`（移植自 Gadgetbridge，AGPL-3.0） | 完整实现 LinkParams / Normal / HiChain-Lite / 经典 HiChain（bind+reconnect），AES-GCM/HKDF、分片重组、分钟级步数/心率/血氧/TruSleep 解析 |
| OPPO 健康写入 Hook | `Miband-OPlusBridge-fly`（AGPL-3.0） | 反射写入 OPPO 健康表 1001（分钟明细）、1002（日汇总）、1008（心率）、1014（血氧）、睡眠表；首页缓存同步；设备空间卡片 |
| 模块注册 | 本项目修正 | 使用 libxposed API 102 的 `META-INF/xposed/{module.prop,java_init.list,scope.list}`，由 AGP 直接打包，不再做 APK 二次解包重签 |

## 环境要求（很重要）

- **LSPosed 2.2.0+（实现 libxposed API 102）或 Vector**。旧版 LSPosed 不认识 API 102 模块，
  表现就是「模块列表里找不到」——这是上一版最直接的原因。
- Root（KernelSU / Magisk），ColorOS 16/17 或兼容 ROM，`com.heytap.health` 已安装。
- **手环必须先从华为运动健康解绑**。华为手环同一时间只允许一个 App 连接。
- Android 8.0+（`minSdk 26`），构建用 `compileSdk 35` / JDK 17。

## 安装

1. 从 GitHub Actions 的最新构建下载 `huawei-band-oplus-bridge-debug` 工件中的 APK。
2. 安装 APK（debug 签名；装过其它签名的旧版需先卸载）。
3. 在 LSPosed 中启用「华为手环桥接 OPPO 健康」，作用域勾选 `com.heytap.health`
   和 `com.heytap.mydevices`，然后强停这两个应用。
4. 打开本 App，授予「附近的设备」权限，点「开始连接手环」。首次绑定时按手环屏幕提示确认。
5. 点「电池优化白名单」，把本 App 设为不受电池优化限制。
6. 等待 OPPO 健康进程启动并自动采纳账户；之后每次同步会写入本地队列，由 Hook 落入健康数据库。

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

**未验证（必须在你的真机上确认，我无法在没有设备的情况下替你完成）**：
- Band 9 具体固件下 HiChain 分支的协商结果；
- 你的 ColorOS / OPPO 健康版本下反射锚点是否命中；
- 端到端写入后 OPPO 健康界面是否显示。

App 里「服务未运行 / 等待账户确认 / 同步 N 条」的状态文本，以及 LSPosed 日志中的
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
