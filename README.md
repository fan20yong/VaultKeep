# VaultKeep 密匣

**本地优先、端到端零知识加密的跨端密码管理器**（Windows / Android / Chrome & Edge 浏览器扩展）。

> 本仓库包含 **VaultKeep 密匣** 的脱密完整源码（跨端客户端、浏览器扩展与自建实时同步服务端）。如需直接安装使用，请前往 [Releases](https://github.com/fan20yong/VaultKeep/releases) 页面下载预构建安装包。

---

## 核心特性

- **开放标准零知识加密**：采用标准 **KDBX 4.1** 加密库格式（`Argon2id` + `AES-256 / ChaCha20`），支持主密码 + 离线密钥文件（`.keyx`）物理分离双因素保护，主密码与密钥永不离开本机。
- **多端同步与冲突保护**：支持纯本地离线、本地/网盘同步目录、WebDAV、局域网 Wi-Fi 加密直连与自建私人实时同步服务；内置条目级三方合并、冲突收件箱、多管理员设备权限管理与本地滚动加密快照。
- **全功能密码库与 2FA 验证器**：
  - 支持拼音/首字母模糊搜索、多密码库隔离、自定义分组管理、安全密码/短语/PIN 生成器；
  - 内置 2FA（TOTP）动态验证码实时看板，支持分类筛选、置顶、即将过期自动等待下一码，以及 Google / Microsoft Authenticator 导入与加密备份（`.vk2fa`）；
  - 内置安全体检中心、单账号备份对比恢复、安全改密助手与设备丢失应急处置。
- **桌面端与移动端深度体验**：
  - **Windows**：原生圆角无边框窗口、系统托盘静默常驻、锁屏/休眠自动锁库、可自定义全局快捷键、剪贴板敏感自动清理、内置 Chrome / Edge 扩展本地回环（`127.0.0.1`）安全联动；
  - **Android**：系统级自动填充（AutofillService）、生物识别快速解锁、截屏保护、离线扫码配对。

---

## 安装指南（v0.1.0）

请从 [v0.1.0 Release](https://github.com/fan20yong/VaultKeep/releases/tag/v0.1.0) 下载对应平台的安装包，并核对 `VaultKeep-0.1.0-SHA256SUMS.txt`：

| 平台 | 安装文件 | 安装说明 |
| --- | --- | --- |
| **Windows x64** | `VaultKeep-0.1.0-Windows-Setup.exe` | 双击运行安装向导，支持自定义安装目录、开始菜单与桌面快捷方式，并支持通过系统“应用和功能”卸载（程序未签名，如遇 SmartScreen 提示请核对 SHA-256 后选择“仍要运行”）。 |
| **Android** | `VaultKeep-0.1.0-Android.apk` | 直接在手机上安装（Debug 签名版；首次使用或换机请务必离线备份 `.kdbx` 密码库与 `.keyx` 密钥文件）。 |
| **Chrome / Edge 扩展** | `VaultKeep-0.1.0-Browser-Extension.zip` | 解压后在浏览器扩展管理页开启「开发者模式」→「加载已解压的扩展程序」，在桌面端设置中开启本地桥接并填入配对令牌即可联动自动填充与密码保存。 |

---

## 仓库目录结构

```text
VaultKeep/                  # Kotlin Multiplatform + Compose Multiplatform 客户端（Windows / Android）
├── core/                   # 跨平台核心库（KDBX 4.1 加密引擎、TOTP、多端同步、合并与安全体检）
├── composeApp/             # Compose Multiplatform 客户端应用（Windows 桌面端 & Android 移动端）
├── tools/                  # Windows 运行时精简打包脚本、图标生成与冒烟测试工具
├── artwork/                # 应用图标与基础视觉素材
└── docs/                   # 历史版本说明文档
browser-extension/          # Chrome / Edge Manifest V3 浏览器自动填充扩展
server/                     # 可选自建私人实时同步服务端（Go + SQLite + WebSocket）
└── syncd/                  # syncd 服务本体、vkadmin 管理工具与部署模板
```

---

## 从源码构建

### 1. Windows 桌面端与 Android 客户端（`VaultKeep/`）

环境要求：JDK 17+（构建 Android 需配置 Android SDK 并在本地创建 `VaultKeep/local.properties` 指定 `sdk.dir`，该文件已被 `.gitignore` 忽略）。

```bash
cd VaultKeep

# 运行跨平台单元测试
./gradlew :composeApp:desktopTest :composeApp:testDebugUnitTest

# 本地运行 Windows 桌面端
./gradlew :composeApp:run

# 构建 Android Debug APK
./gradlew :composeApp:assembleDebug
```

### 2. Chrome / Edge 浏览器扩展（`browser-extension/`）

在浏览器扩展管理页开启「开发者模式」，点击「加载已解压的扩展程序」并选择 `browser-extension/` 目录即可，随后在桌面端设置中启用本地回环桥接并填入配对令牌。

### 3. 自建私人实时同步服务端（`server/syncd/`）

环境要求：Go 1.22+。详细部署步骤、反向代理 TLS 配置与 `vkadmin` 初始化命令请参考 [`server/syncd/README.md`](server/syncd/README.md)。

```bash
cd server/syncd
go test ./...
go build -o syncd ./cmd/syncd
go build -o vkadmin ./cmd/vkadmin
```

---

## 安全提醒

- 主密码与 `.keyx` 密钥文件永不上传，也无法被任何服务器找回，请务必妥善离线备份。
- 启用密钥文件双因素时，请勿将 `.keyx` 密钥文件与 `.kdbx` 密码库存放在同一网盘或同步目录中。
