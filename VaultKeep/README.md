# VaultKeep 密匣（Android + Windows 跨端本地优先密码管理器）

基于 **Kotlin + Compose Multiplatform + KDBX 4.1（Argon2id）** 构建，一套加密与业务核心同时驱动 **Android 客户端** 与 **Windows 桌面端**，并完全兼容 **KeePassXC / KeePassDX** 的 `.kdbx` 密码库格式。

[Android 2.2.8 紧凑布局](docs/android-2.2.8.md) · [2.2.7 风险忽略、主密码和两端布局调整](docs/windows-2.2.7.md) · [Android 2.2.6 状态栏和截屏保护](docs/android-2.2.6.md) · [2.2.5 列表与滚动条](docs/windows-2.2.5.md) · [2.2.4 Windows 一体式顶栏](docs/windows-2.2.4.md) · [2.2.3 更新说明](docs/windows-2.2.3.md) · [2.2.2 升级与安全说明](docs/windows-2.2.2.md) · [Android 复测记录](tools/android-review/README.md)

[Android 与 Windows 2.2.9 换密同步修复及操作步骤](docs/windows-2.2.9.md)

## 核心特性

- **零知识本地优先**：标准 KDBX 4.1 格式 + Argon2id 密钥派生 + AES-256 / ChaCha20 加密，离线可用、免注册账号。
- **双因素密钥文件物理分离（`.keyx`）**：一键生成标准 KeePass 2.0 XML 密钥文件，`.kdbx` 走同步，`.keyx` 仅本地保存永不上云。
- **5 种同步模式自由切换**：
  1. 纯本地离线（支持手动加密导入/导出）
  2. 本地文件夹 / 网盘目录（适配 Syncthing / OneDrive / NAS 挂载）
  3. 标准 WebDAV（坚果云 / 群晖 NAS / Nextcloud）
  4. **自建 2C2G 零知识服务器**（配套 `../server/install_ubuntu22.sh`，支持 Tailscale 零端口隐身或自签名 TLS 证书 SHA-256 指纹锁定）
  5. **局域网 Wi-Fi 加密直连**（5 分钟有效的 128 位随机配对密钥、逐请求认证与 AES-256-GCM 加密，不经外网）
- **条目级冲突合并与防毁保护**：按 UUID + 时间戳 + History + DeletedObjects 合并，同步前验真解密并保存本地滚动快照，杜绝远端篡改/空文件覆盖本地。
- **Android 深度安全集成**：
  - `BiometricPrompt.CryptoObject` + Android Keystore 硬件加密指纹快速解锁
  - 安卓主界面默认开启截屏保护，可在「设置 → 安全策略与外观」中切换。扫码、自动填充授权和独立邮件阅读窗口保持保护。
  - Android 13+ 剪贴板 `EXTRA_IS_SENSITIVE` 隐私隐藏及前台定时清理。后台可能受系统限制
  - `AutofillService` 系统自动填充服务（使用前请自行确认接收应用和站点，尚未验证宿主身份）
  - 禁用 Android 云备份与敏感凭据迁移

## 常用构建命令

在 `VaultKeep/` 目录下运行：

```powershell
# 1. 运行核心加密、合并、安全审计与多模式同步单元测试
.\gradlew.bat :core:test

# 2. 直接启动 Windows 桌面客户端
.\gradlew.bat :composeApp:run

# 3. 打包 Windows 安装程序 / 可执行分发包
.\gradlew.bat :composeApp:createDistributable

# 4. 编译 Android 调试版 APK（输出至 composeApp\build\outputs\apk\debug\）
.\gradlew.bat :composeApp:assembleDebug
```
