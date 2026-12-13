# Huawei Band OPlusBridge

> ⚠️ **尚未可用 / NOT READY FOR USE**
>
> 本项目为早期开发版本，华为手环 9 BLE 协议的认证流程（HiChain/HiChainLite）尚未完全实现，
> 数据采集与 OPPO 健康写入链路尚未经过真机验证。当前仅作为开发中代码托管，
> **不建议安装到日常使用设备**。后续版本将逐步完善并标记可用状态。

华为手环 9 健康数据桥接到 OPPO 健康的 LSPosed 模块。

无需运行华为运动健康 App，直接通过 BLE 协议读取华为手环数据，写入 OPPO 健康数据库。

## 功能目标

- 步数数据同步（分钟级明细 + 日汇总）
- 心率数据同步（连续心率）
- 睡眠数据同步
- 血氧饱和度同步
- 表盘管理（安装 .hwtzip 表盘文件、激活、列表查看）
- 华为运动健康 **不运行** 状态下独立工作

## 当前状态

| 模块 | 状态 | 说明 |
|------|------|------|
| BLE 连接 | ✅ 框架完成 | GATT 连接 FE86 服务，写 FE01 / 通知 FE02 |
| 包帧解析 | ✅ 框架完成 | 0x5A 魔数 + TLV + CRC16 |
| 认证加密 | ⚠️ 部分完成 | HMAC-SHA256 challenge 框架，AES-GCM 加解密；HiChain/HiChainLite 握手待实现 |
| 步数解析 | ⚠️ 框架完成 | TLV 解析逻辑待真机校准 |
| 心率解析 | ⚠️ 框架完成 | 连续心率数据格式待真机校准 |
| 睡眠解析 | ⚠️ 框架完成 | TruSleep 解析待真机校准 |
| OPPO 步数写入 | ✅ 框架完成 | 反射写入表 1001/1002，待真机验证 |
| OPPO 心率写入 | ✅ 框架完成 | 反射写入表 1008，待真机验证 |
| OPPO 睡眠写入 | ❌ 未实现 | 待开发 |
| OPPO 血氧写入 | ✅ 框架完成 | 反射写入表 1014，待真机验证 |
| 表盘管理 | ✅ 框架完成 | Service 0x27 表盘操作 + Service 0x28 文件上传，待真机验证 |

## 与小米→OPPO 插件的区别

| 维度 | Mi Band OPlusBridge | 本项目 |
|------|---------------------|--------|
| 手环品牌 | 小米/红米 | 华为 |
| BLE 服务 UUID | FEE0/FEE1/FEE2 | FE86/FE01/FE02 |
| 传输方式 | SPP / BLE V1 / BLE V2 | 纯 BLE |
| 包帧格式 | Protobuf + 加密 | 0x5A + TLV + CRC16 |
| 认证方式 | WearAuthV2 / SPP 密钥 | HMAC-SHA256 + AES-GCM |
| 数据来源 | 小米运动健康 DB 读取密钥 | 直接 BLE 连接手环读取 |

## 构建

```bash
./gradlew :app:assembleDebug
```

产出 APK：`app/build/outputs/apk/debug/app-debug.apk`

GitHub Actions CI 已配置，push 到 main/master 自动构建。

## 使用教程（待可用后）

### 前置条件

1. OPPO/一加手机，ColorOS 12+ 
2. 已 root，已安装 LSPosed 框架
3. 华为手环 9，已与手机蓝牙配对过

### 安装步骤

1. **安装 APK**
   - 安装 `app-debug.apk` 到手机
   - 或从 GitHub Actions 下载构建产物

2. **启用 LSPosed 模块**
   - 打开 LSPosed Manager
   - 在「模块」页面找到「华为手环桥接 OPPO 健康」
   - 启用模块

3. **配置作用域**
   - 在模块详情页，勾选以下应用：
     - `com.heytap.health`（OPPO 健康）
     - `com.heytap.mydevices`（OPPO 设备中心）
   - 重启手机或强制停止上述应用

4. **授予权限**
   - 打开「华为手环桥接」App
   - 点击「开始连接手环」
   - 系统会请求蓝牙权限，全部允许

5. **连接手环**
   - App 自动搜索华为手环 9
   - 找到后自动连接并开始数据同步
   - 通知栏显示连接状态

6. **电池白名单**
   - 点击「电池优化白名单」按钮
   - 将本 App 加入不受电池优化限制

### 数据流

```
华为手环 9 (BLE)
    ↓ Service FE86 / Write FE01 / Notify FE02
    ↓ 0x5A + TLV + CRC16 包帧
    ↓ AES-GCM 解密
桥接 App (前台服务)
    ↓ 本地 SQLite 存储
    ↓ ContentProvider 通知
LSPosed Hook (com.heytap.health)
    ↓ 反射 SportHealthDataAPI
    ↓ 写入表 1001/1002 (步数)
    ↓ 写入表 1008 (心率)
    ↓ 写入表 1014 (血氧)
OPPO 健康 App
```

## 技术架构

### BLE 协议层

- 服务 UUID: `0000FE86-0000-1000-8000-00805F9B34FB`
- 写特征: `0000FE01-0000-1000-8000-00805F9B34FB`
- 通知特征: `0000FE02-0000-1000-8000-00805F9B34FB`
- 包帧: `[0x5A] [2B长度] [分片标志] [ServiceID] [CommandID] [TLV载荷] [CRC16]`
- 加密: AES-GCM / AES-CBC，密钥由 HMAC-SHA256 派生

### OPPO 健康写入层

通过 LSPosed Hook `com.heytap.health.SportHealthApplication.onCreate()` 获取 Context，
反射调用 `SportHealthDataAPI` 写入数据：

| 数据类型 | 表号 | 模型类 |
|----------|------|--------|
| 步数日汇总 | 1002 | SportDataStat |
| 步数分钟明细 | 1001 | SportDataDetail |
| 心率 | 1008 | HeartRate |
| 血氧 | 1014 | BloodOxygenSaturation |
| 压力 | 1017 | Stress |

### 参考来源

- [Miband-OPlusBridge-fly](https://github.com/zhushao233/Miband-OPlusBridge-fly) — OPPO 健康 Hook 层
- [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge) — 华为 BLE 协议（AGPL-3.0）
- [libxposed API 102](https://github.com/libxposed/api) — Xposed 模块框架

## 许可证

本项目代码参考自 Gadgetbridge（AGPL-3.0-or-later）和 Miband-OPlusBridge-fly（AGPL-3.0-or-later），
遵循 AGPL-3.0-or-later 许可证。

> AI生成
