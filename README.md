<p align="center">
  <img src="VaultKeep/artwork/alice.png" width="112" alt="VaultKeep 密匣" />
</p>

<h1 align="center">VaultKeep 密匣</h1>

<p align="center">
  <b>专治“忘记密码 → 点重置 → 新密码不能与旧密码相同”的本地优先零知识密码管理器</b><br />
  Windows 桌面端 · Android 移动端 · Chrome / Edge 浏览器扩展 · 可选自建实时同步服务
</p>

<p align="center">
  <b>简体中文</b> · <a href="README_EN.md">English</a>
</p>

> 本仓库包含 **VaultKeep 密匣** 的脱密完整源码；不想自己折腾编译的朋友，请直接前往 [Releases](https://github.com/fan20yong/VaultKeep/releases) 页面领走现成安装包。

---

## 这玩意儿是干嘛的？

你是不是也经历过以下当代赛博名场面：

- 桌面躺着一个神秘的 `密码绝对不要删(最终版)(2).txt`，或者把银行卡号和密码放心交给「微信文件传输助手」；
- 一套“祖传神密”走天下，全网 48 个网站全用同一个密码，只要一家撞库，原地集体升天；
- 每次登录都在和大脑搏斗：**“我当年到底加没加感叹号？首字母大写了吗？还是用我小学同桌生日拼的？”**
- 买商业密码管理器嫌年费肉疼，用纯云端服务又总觉得后背发凉——**“万一哪天厂商服务器被端了，或者它倒闭跑路了呢？”**

于是 **VaultKeep 密匣** 诞生了。

你可以把它理解为一个**有严重安全强迫症、但干活非常贴心的私人保险库管家**：  
你的所有密码、2FA 验证码和隐私笔记，全部用开源标准的 **KDBX 4.1** 格式锁死在你自己的硬盘和手机里——**不绑账号、不收年费、不偷偷上传、连开发者本人拿枪指着屏幕也解不开你的库**。

---

## 它的几项拿手绝活

### 1. 硬核加密到“六亲不认”
- 采用国际通用的 **KDBX 4.1** 开放格式（`Argon2id` 硬件级抗暴力破解 + `AES-256 / ChaCha20` 加密），绝不搞神秘黑盒格式把你锁死在一家软件里。
- 支持 **主密码 + 离线 `.keyx` 密钥文件** 双因素物理隔离：就算有人偷走了你的加密库文件，没有你本地的密钥文件，他也只能对着一堆乱码陷入沉思。

### 2. 专治 2FA 验证码“读秒焦虑症”
- 内置 2FA（TOTP）动态验证码看板，支持分类筛选、常用置顶，还能直接从 Google / Microsoft Authenticator 搬家或导出加密备份（`.vk2fa`）。
- **贴心小叛逆**：当你复制验证码时如果刚好只剩最后两三秒，它不会让你手忙脚乱输一半就过期，而是淡定等你**自动切到下一码**再复制，拯救你的血压。

### 3. 多端同步，但命脉攥在自己手里
- 同步方式全由你说了算：**纯本地断网隐居**、**网盘/同步目录**、**WebDAV**、**局域网 Wi-Fi 加密直连**，或者用仓库自带的 Go 服务端搭一个 **1–2 秒级 WebSocket 私人实时同步服**。
- 电脑和手机同时改了密码也不会互相覆盖打架：内置**条目级三方合并 + 冲突收件箱**，外加**本地自动滚动加密快照**——手滑删错？时光机一键捞回来。
- 支持多台管理员设备互相签发一次性配对二维码；万一手机不慎丢了，另一台设备可以当场把丢失设备踢出阵营并吊销授权。

### 4. 既防外贼，也防手滑社死
- **Windows 桌面端**：原生圆角无边框高颜值窗口、常驻系统托盘不占地、离开锁屏/休眠秒自动锁库、全局快捷键随你自定义；复制密码后**倒计时自动清空剪贴板**，有效防止你一不小心把支付宝密码 `Ctrl+V` 发进公司百人大群。
- **Chrome / Edge 浏览器扩展**：只通过本机 `127.0.0.1` 回环地址和桌面端暗号对接，零云端中转，网页自动识别填充、新账号顺手入库。
- **Android 移动端**：支持系统级自动填充（AutofillService）、指纹/生物识别秒解锁、防截屏防录屏保护，出门在外单手也能优雅登录。

### 5. 附赠“安全体检毒舌顾问”
- **拼音 / 首字母模糊搜索**：哪怕你只记得“b 站”或打两个首字母，照样秒搜出来。
- **安全体检中心**：毫不留情地揪出你的弱密码、祖传重复密码和万年不换的老古董密码，并附带安全改密助手与密码/短语/PIN 生成器帮你一键换新。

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

## 安全提醒（正经脸）

- **主密码和 `.keyx` 密钥文件永不上传，也没有“忘记密码找回”按钮**——如果你忘了主密码，连作者本人也只能陪你一起默哀，请务必做好离线备份。
- 启用密钥文件双因素保护时，**请勿把 `.keyx` 密钥文件和 `.kdbx` 密码库塞在同一个网盘文件夹里**（否则相当于把保险箱钥匙直接贴在了保险箱门上）。
