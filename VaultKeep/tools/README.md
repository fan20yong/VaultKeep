# VaultKeep Windows x64 发布

在 Windows 上使用 JDK 21、Python 3.10+ 和 PowerShell。以下命令从 `VaultKeep` 目录执行。

1. 在 `gradle.properties` 设置 `vaultkeepVersion` 和 `vaultkeepBuild`，例如 `2.2.0` 和 `17`。
2. 测试、构建应用映像，再运行发布工具。

   ```powershell
   .\gradlew.bat :composeApp:desktopTest :composeApp:createDistributable
   if ($LASTEXITCODE -ne 0) { throw '构建失败' }
   python tools\release_windows.py
   ```

3. 确认脚本输出的版本、EXE 签名状态、裁剪数量、包大小和 ZIP 摘要。以 2.2.0 为例，输出位于 `..\releases` 下。

   - `VaultKeep-Windows-v2.2.0\` 包含启动程序、应用、运行环境、`BUILD_INFO.txt` 和 `SHA256SUMS.txt`。清单覆盖目录中除清单本身以外的所有文件。
   - `VaultKeep-Windows-v2.2.0.zip` 包含同名顶层目录。
   - `VaultKeep-Windows-v2.2.0.zip.sha256` 包含 ZIP 的 SHA-256 和文件名。

工具仅读取构建映像，在输出路径下创建临时副本。已有同名输出时会停止。如需试打包，可传入 `--output D:\temp\vk-check`。若项目路径含非 ASCII 字符，默认读取用户主目录下的 `AppData\Local\Temp\vaultkeep-gradle-build\composeApp\compose\binaries\main\app\VaultKeep`。若使用不同的 JVM 临时目录，请用 `--source` 指定包含 `VaultKeep.exe` 的映像目录。

## 签名

如需签名，将第 2 步中的 Python 命令替换为下列命令，先将已有代码签名证书的 40 位指纹填入环境变量。可选参数 `--timestamp-url` 接受签名服务提供的时间戳服务器地址。

```powershell
python tools\release_windows.py --sign-thumbprint $env:VAULTKEEP_SIGN_THUMBPRINT
```

脚本查找当前用户和本机个人证书库，要求证书有效并可使用私钥，仅签署临时副本的 EXE。请求签名时证书不可用、签名验证失败或请求的时间戳缺失都会中止发布。脚本不会生成或导入证书。不传指纹时只检查并记录现有签名状态。EXE 签名不覆盖外部 JAR 和 ZIP，仍需通过独立可信渠道向用户提供完整 ZIP 的 SHA-256。

## 检查与导入

工具比对 EXE 文件版本、产品版本、启动 CFG 和 jpackage 元数据，检查 x64 启动程序和运行库。它扫描全部应用及依赖 JAR 的 JVM 类引用，递归保留所需的 Material Icons Extended 类，再重新检查所有图标引用。SQLite JDBC 保留 Windows x64 原生库、Java 类、服务声明和许可。重新封装的 JAR 使用带新摘要的名称，CFG 同步更新。若未来改用反射动态拼接图标类名，需要先扩展保留规则。正式分发前应在隔离的 Windows 环境实际测试界面、图标和 SQLite 功能。

接收方可用以下命令核对 ZIP，摘要须与独立渠道获得的值一致。与 ZIP 同时下载的摘要文件本身不能确认发布者身份。

```powershell
Get-FileHash -Algorithm SHA256 ..\releases\VaultKeep-Windows-v2.2.0.zip
```

请先备份密码库。支持离线导入的版本可以选择比当前版本更新的 ZIP，输入独立核实的 SHA-256，再选择已有的父目录。导入器只解压到全新版本目录。退出旧版后手动运行新版 `VaultKeep.exe`。旧版没有导入入口时，核对摘要后完整解压到新目录，保留原始版本及数据。
