# VaultKeep 安全回归测试

## Windows 与 Android 2.2.9 · 构建 26

- 核心测试通过 121/121，桌面通过 112/112。[换密测试](../../core/src/test/kotlin/com/vaultkeep/core/CredentialMigrationTest.kt)验证旧凭据错误、其他库、数据差异、锁定、版本条件缺失、并发更新、回读不一致、重复修复和只读跟随。
- [桌面端集成测试](../../composeApp/src/desktopTest/kotlin/com/vaultkeep/app/VaultKeep200SelfAuditTest.kt)在回环地址运行临时 HTTP 服务。两份独立测试库复现手机本机换密、远端保持旧凭据的状态。旧版普通同步被拒绝，修复两次共提交一次，电脑选错密钥时原文件不变，选择正确副本后跟随、重开和同步不增加上传次数。另测了目录同步换密、内容不同及本地配置写入失败时保护原件。
- Windows ZIP 未签名，安卓调试签名与 2.2.8 一致。已复核[安装包摘要](../../../releases/VaultKeep-v2.2.9-SHA256SUMS.txt)及两端安装包中的换密功能。测试未接入用户服务器或个人库。[操作步骤](../../docs/windows-2.2.9.md)
- Android 应用与测试 APK 均编译成功。测试程序包含本机先换密、同步关闭、旧密码错误、修复、重新解锁与再次线上换密等检查。Android 15 模拟器在图形初始化时停滞或退出，ADB 未连接，未执行本版设备测试，也未测真机。

## Android 2.2.8 · 构建 25

2026 年 12 月 19 日，Android 15 临时模拟器[通过 69/71 项](android-2.2.8-results.txt)。[APK 摘要](../../../releases/VaultKeep-Android-v2.2.8-debug.apk.sha256)与模拟器安装文件一致，调试签名与 2.2.7 相同。桌面回归通过 110/110 项。未在真机测试。

- 在独立测试库创建 6 条示例记录，检查[手机布局](../../docs/android-2.2.8.md)及 340 dp 宽、130% 字号下的密码库、邮箱和已保存验证码。仅在测试库关闭截屏保护，截图后重新开启并检查持久化。
- 将邮箱搜索拆分为输入、[筛选出一个账号](../../artwork/android-mail-filtered-2.2.8.png)和[恢复两个账号](../../artwork/android-mail-restored-2.2.8.png)等步骤。清空后截图与搜索前一致。
- 初次复测未稳定识别下一码和安全页下方按钮。改为每次查询都刷新无障碍节点，并在测试窗口滑动安全页。使用同一 APK 复测[自动出码](../../artwork/android-demo-2fa-2.2.8.png)和[备份操作](../../artwork/android-security-actions-2.2.8.png)。
- 仍未通过的两项为后台剪贴板到期清理、为未验证应用提供自动填充建议前的确认。按要求保留原有行为。

## Android 2.2.7 · 构建 24

2026 年 12 月 19 日，Android 15 临时模拟器，[完整结果 53/55 通过](android-2.2.7-results.txt)。[APK 摘要](../../../releases/VaultKeep-Android-v2.2.7-debug.apk.sha256)与模拟器安装文件一致，调试签名与 2.2.6 相同。

- 5 字符主密码被拒绝，使用 6 字符主密码配合密钥文件创建并重新打开密码库。忽略单项风险后评分不变，锁定并重新打开后可恢复提醒。
- [安全页](../../artwork/android-security-2.2.7.png)、[邮箱页](../../artwork/android-mailbox-2.2.7.png)、[2FA](../../artwork/android-2fa-2.2.7.png) 和 [340dp 宽、130% 字号的深色布局](../../artwork/android-2fa-narrow-2.2.7.png) 均使用空测试库。在模拟器主动关闭截屏保护，完成截图后复查重新开启与持久化。
- 早期合并检查结果不稳定。拆分检查密钥输入、下一码显示、保存入口和复制入口，并刷新无障碍节点，识别可点击操作的标签。[出码示例](../../artwork/android-code-2.2.7.png)使用固定的公开测试密钥。此处只检查按钮可用性和页面呈现，不验证粘贴到外部应用。
- 与上一版本相同，后台剪贴板过期清理和未验证宿主自动填充确认未通过。两项行为按要求保留。未在真机上测试。

## Android 2.2.6 · 构建 23

2026 年 12 月 19 日，Android 15 临时模拟器。启用模拟挖孔后，首次运行被系统界面无响应提示中断。重启模拟器并恢复焦点后，[完整回归 39/41 通过](android-2.2.6-results.txt)。

- 验证主窗口状态栏透明、浅色与深色的图标明暗、顶部安全区域和解锁渐变。验证截屏保护默认开启、关闭后保存、重新开启后保存。在空测试库关闭保护后取得 [2FA 页面截图](../../artwork/android-status-2.2.6.png)。
- Android 后台剪贴板和未验证宿主的自动填充确认仍为此前的两项失败。未测真机。
- [2.2.6 APK 摘要](../../../releases/VaultKeep-Android-v2.2.6-debug.apk.sha256)与模拟器安装文件一致，调试签名与 2.2.5 相同。

## 2.2.5 构建 22

2026 年 12 月 19 日，使用合成账号和独立的 Android 15 模拟器复核。[更新说明](../../docs/windows-2.2.5.md) · [交付包摘要](../../../releases/VaultKeep-v2.2.5-SHA256SUMS.txt)

- Windows 桌面测试 105/105 通过。对发布目录内的精简 JAR 再次运行拖动、短列表隐藏和宽窄窗口渲染检查，均通过。[宽屏预览](../../artwork/list-preview.png) · [窄屏深色预览](../../artwork/list-preview-compact.png)
- Android 模拟器 [31/33 通过](android-2.2.5-results.txt)。本次新增的滚动提示起点、终点、短列表隐藏检查全部通过。仍未通过的是后台剪贴板到期清理、未验证应用自动填充前的确认，这两项沿用旧版行为。未在真机测试。
- Android 调试签名与 2.2.3 一致。设备内 APK 和交付文件的 SHA-256 一致。Windows 程序未签名。

## 2.2.3 构建 20

2026 年 12 月 18 日复核，使用本机合成数据和独立测试设备。[三个交付包摘要](../../../releases/VaultKeep-v2.2.3-SHA256SUMS.txt) · [使用说明](../../docs/windows-2.2.3.md)

| 项目 | 结果 |
| --- | --- |
| 扩展脚本 | 三个脚本语法检查通过，17 项 Node 检查全部通过。覆盖跨来源确认、拒绝跨站读取和取消、过期、关闭标签页及写入重试 |
| Chromium | [实际浏览器复测](../extension_smoke.py)在临时配置中运行，本机模拟桌面查重延迟 1.3 秒。同源跳转补显提示，跨域后网页不显示凭据，打开扩展弹窗确认后按原网址写入模拟接口。94 秒后检查记录已清空 |
| Windows | 99 项桌面测试通过。验证[托盘菜单渲染](../../artwork/tray-preview.png)、按钮状态和五项动作。检查最终 JAR 无退后台通知文案，EXE 含 10 档图标。未在个人桌面手动操作托盘 |
| Android 15 | 首轮等待冷启动超时，主界面随后出现。加入单色主题图标后最终 APK 单独冷启动成功，耗时 7.6 秒，已核对安装包与交付包摘要一致。[设备结果](android-2.2.3-results.txt)为 28/30，保留原有后台剪贴板与未验证宿主自动填充两项失败断言。未测物理设备 |
| Android Lint | 最后一次运行 0 错误、6 警告。其中一项对应旧图标空目录，此后已移除该目录 |

## 2.2.2 构建 19

2026 年 12 月 15 日完成构建和 Android 设备测试，12 月 17 日复核测试记录、浏览器行为及交付包。使用合成凭据，没有读取个人密码库或连接正式同步服务器。

| 范围 | 结果 | 重点检查 |
| --- | --- | --- |
| 核心 | 116/116 | 同步地址、分享码、冲突文件回滚、浏览器写入确认和复制响应 |
| 桌面 | 98/98 | 改密途中锁库、配置保存失败、跨端口保存、DPAPI 迁移及独立备份试开 |
| Android 15 模拟器 | 28/30 | [完整设备结果](android-2.2.2-results.txt)。两项未通过的行为沿用原版 |
| Android Lint | 0 错误，36 警告 | 30 条插件和依赖版本提示，其余涉及屏幕方向、SDK 判断、图标和版本目录 |
| 浏览器扩展 | 14/14 个 Node 用例 | 模拟写入失败重试、来源变化、后台重启和记录过期 |
| Chromium | 通过 | [隔离浏览器测试](../extension_smoke.py)使用本机模拟接口，确认显示保存提示、安排 90 秒清理，94 秒后无需中间读取即可确认记录已清空 |
| Go 同步服务 | 9/9，vet 通过 | 离线运行 HTTP API 和存储层测试 |

Android 复测保留两项失败断言。未验证身份的应用在域名相符时仍可获得候选。退到后台超过配置时限后，剪贴板中的测试值仍可读取。两项均未放宽断言或修改对应产品行为。

密钥生成取消、独立副本回读、已有库绑定保持、错误主密码拒绝、导出授权一次有效、用密钥副本恢复均通过。测试用临时文件 URI 代替用户在系统选择器中的操作。未验证 Android 真机、第二台设备、云文件提供商或物理指纹设备。

Windows 另用打包后的 JAR 和临时用户目录读取合成的旧版加密配置，验证 DPAPI 迁移后新旧密文均可再次解密。没有在个人配置目录启动新版。Android 调试签名验证通过。Windows 程序未签名。见 [升级说明](../../docs/windows-2.2.2.md) 和 [三个交付包的 SHA-256](../../../releases/VaultKeep-v2.2.2-SHA256SUMS.txt)。

## 2.2.1 历史基线

2026 年 12 月 15 日，Android 15 AOSP x86_64 模拟器，API 35，应用版本 2.2.1（18）。实测调试 APK 与 releases 下的 VaultKeep-Android-v2.2.1-debug.apk 文件 SHA-256 一致。

`59649D4D3A647E8127070676E03EEF03F33D363D53858645AFBC8201EAA5D5B7`

### Android 设备测试

调试包安装和主界面冷启动成功。首轮模拟器桌面弹窗占用焦点，排除环境干扰并增加焦点检查后，完整执行两轮，每轮 24 项，20 项通过，4 项未通过。两轮逐项结果一致，见 [断言清单](android-results.txt)。以下三类问题建议优先处理。

| 问题 | 复测结果 | 修复与验收 |
| --- | --- | --- |
| 设置页生成密钥，2 项失败 | 对已用密钥加密的库调用设置页生成操作，当前会话被锁定，新密钥成为默认选择，正确主密码也无法配合新密钥打开原库。重新选择原密钥后账号数据完整。 | 将单独生成与更换绑定分开。只有重加密、回读和配置持久化成功才更新绑定。验证取消和失败后仍能用原凭据打开。 |
| 自动填充应用身份，1 项失败 | 向 Android 填充响应构造函数传入相同的测试域名和未验证的应用包名，仍返回候选。不同域名、锁库后的候选均为空。 | 验证宿主应用及签名和域名关联，未验证时在提供凭据前明确确认。还需用独立测试应用验证系统级完整流程。参见 [Android 自动填充指南](https://developer.android.com/reference/android/service/autofill/AutofillService)。 |
| 后台剪贴板，1 项失败 | 设置 3 秒清理并退到后台，等待至少 3.8 秒再切回，随机测试值仍可读。两次均有系统拒绝后台读取的日志。前台定时清理、敏感标记和保留用户新复制的内容均通过。 | 记录截止时间，恢复焦点时检查仍属本程序的内容并补清。避免承诺后台准时清除，优先提供自动填充。参见 [Android 剪贴板限制](https://developer.android.com/about/versions/10/privacy/changes#clipboard-data)。 |

其他通过项包含主界面防截屏标志、Android Keystore 加解密与篡改拒绝、带密钥建库、条目加密落盘、错误主密码和错误或缺失密钥拒绝、原密钥恢复、手动锁库、空闲锁库、待保存请求跨库拒绝与单次提交。

Android Lint 共 0 个错误、37 个警告。其中 30 条为插件和依赖版本提示。证书相关警告来自空的 checkClientTrusted。复查 WebDavSyncProvider 的指纹模式后确认，checkServerTrusted 仍校验服务端证书指纹。此次没有连接真实服务器验证 TLS。

### 服务端

Go 1.27.5，go mod verify 已通过。默认并发首次编译停滞后，降低并发并禁用网络重跑。HTTP API 的 2 项和存储层的 7 项测试均通过，单进程复跑同样通过。Go Vet 在检查 SQLite 依赖时曾停滞，单进程复核通过。见 [Go 测试结果](go-results.txt)。其他包未包含测试文件。

## 范围与复跑

使用 [独立测试入口](src/DeviceReview.kt) 和 [Gradle 测试配置](review.init.gradle)，仅在传入初始化脚本时加载。测试启动实际主界面，在应用临时目录创建独立控制器和随机凭据，直接调用产品代码、Android Keystore、系统剪贴板和候选构造函数。当前测试入口包含 2.2.2 新增的 6 项断言。

在 VaultKeep 目录下，运行以下命令构建。仅在独立无真实数据的测试模拟器上运行。测试会改写模拟器剪贴板。若模拟器已关闭，先在单独的 PowerShell 窗口启动本次保留的测试设备，等待系统启动完成。

```powershell
$env:ANDROID_HOME = "$HOME/AppData/Local/Android/Sdk"
$env:ANDROID_AVD_HOME = "$HOME/AppData/Local/VaultKeep-TestTools/avd"
& "$env:ANDROID_HOME/emulator/emulator.exe" -avd VaultKeepReview -port 5582 -no-snapshot -gpu swiftshader_indirect -no-metrics
```

```powershell
.\gradlew.bat -I tools/android-review/review.init.gradle :composeApp:assembleDebug :composeApp:assembleDebugAndroidTest
$adb = "$HOME/AppData/Local/Android/Sdk/platform-tools/adb.exe"
$out = "$env:TEMP/vaultkeep-gradle-build/composeApp/outputs/apk"
$serial = "emulator-5582"
if (!((& $adb -s $serial emu avd name) -match '^VaultKeepReview\s*$')) { throw "请先启动独立测试模拟器 VaultKeepReview" }
& $adb -s $serial install -r "$out/debug/composeApp-debug.apk"
& $adb -s $serial install -r -t "$out/androidTest/debug/composeApp-debug-androidTest.apk"
& $adb -s $serial shell am instrument -w -r com.vaultkeep.app.test/com.vaultkeep.review.DeviceReview
```

以上路径对应本机中文工作区的 Gradle 输出重定向。以 instrumentation 输出中的 summary 和 issues 为准，ADB 命令自身退出码不代表所有断言通过。
