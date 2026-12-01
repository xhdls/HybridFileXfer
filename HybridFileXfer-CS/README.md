# HybridFileXfer C# 版（PC 端原生重构）

用 C# 重写的 PC 端引擎，**一个 exe 替代原来的 `HybridFileXfer.jar` + `start.exe`（+ Java 运行时）**。
协议与手机端完全兼容：多轨快传协议 302、剪贴板同步协议 v2（手机端 v3.1.1+ 无需任何改动）。

- 产物：`HybridFileXfer.exe`（约 68KB），目标 .NET Framework 4.8 —— Win10/11 系统预装，**双击即用、零依赖**
- 已在本机完成端到端自测（`test_e2e.py`）：握手/多通道、列目录、目录递归 + 7MB 大文件、中文文件名与内容、
  修改时间保留、反向拉取、UDP 自动发现、正常断开

## 构建（无需安装任何软件）

```
build\build_cs.bat
```

使用 Windows 系统内置的 csc 编译器（`C:\Windows\Microsoft.NET\Framework64\v4.0.30319`），
无 NuGet、无 SDK 依赖。产物生成在本目录 `HybridFileXfer.exe`。

## 用法（与 jar 版命令行兼容）

```
HybridFileXfer.exe                    直接双击：弹出菜单选择模式，会话结束后回到菜单
                                      直接回车 = 自动搜索 | 1 = 手动 IP | 2 = ADB | 3 = 服务端
HybridFileXfer.exe -a                 自动搜索并连接（单次，适合脚本）
HybridFileXfer.exe -c 192.168.1.114   无线手动连接
HybridFileXfer.exe -c adb [-s 设备ID]  USB/ADB 连接（自动 adb forward 5740/5940）
HybridFileXfer.exe -d D:\Recv         指定接收目录（默认 /，手机端浏览时从盘符开始）
HybridFileXfer.exe --server           电脑服务端模式（等待手机/电脑连接，REPL：见下文）
HybridFileXfer.exe --no-clipsync      禁用内置剪贴板同步（改用独立托盘程序 ClipSyncTray 时加此参数）
HybridFileXfer.exe -v / -h            版本 / 帮助
```

菜单模式会记住上次输入的 IP 和 USB 设备 ID（写在 exe 同目录
`hybridfilexfer_device.ini`，与旧 start.exe 同格式，升级后原有记忆仍可用）。

## 剪贴板同步（已内置）

- 手机端开启「Clipboard Sync」→ 经快传控制通道通知 → 本程序自动连接手机 5940 建立双向同步；
  关闭开关 → 立即断开。连接由手机端主导，与 README 三-【剪贴板同步】第 4 条行为一致。
- 支持文本与图片双向同步、防回环（origin 标识 + 收发状态去重）、超长文本预检不断连。
- **不要同时运行旧的 ClipSyncTray.exe 托盘程序**（会与内置同步争抢 5940 / 产生回声）；
  如确需用托盘程序，请给本程序加 `--no-clipsync`。

## 电脑 ↔ 电脑 互传（新增）

两台电脑互传文件（也兼容手机连入电脑服务端）：

1. 一台电脑运行 `HybridFileXfer.exe --server`（主控端，等待连接）；
2. 另一台运行 `HybridFileXfer.exe -c 对方IP`（或无参数自动搜索后选择 `[pc]` 设备）。
3. 连接建立后主控端进入 **sftp 风格交互会话**，可同时浏览双方文件系统、双向传输：

```
pwd / rpwd        显示本地 / 远端当前目录
cd <路径>          切换本地目录（相对或绝对，支持空格）
rcd <路径>         切换远端目录（非法目录会被校验拒绝）
ls [路径] / rls [路径]   列出本地 / 远端目录（文件带大小）
send <名称> [名称2..]    发送本地文件/目录到远端当前目录（多文件；目录连同名字整体复制、递归）
get <名称>             拉取远端当前目录的文件/目录到本地当前目录（路径可含空格）
rm <名称> / rmkdir <名称>   删除（递归，慎用）/ 新建远端目录
exit                  断开退出
```

示例：`rcd 拍照备份` → `send 相册.zip 报表.xlsx` 一次把多个文件推到对方目录；
`get 会议记录.docx` 拉回到本机当前目录。列表与提示均为中文。

协议说明：控制通道同一时刻只允许服务端角色驱动（与手机互通的既有语义一致），
因此命令在 `--server` 一端输入，另一端保持被控待机即可。`-a` 自动发现会标注 `[pc]`
设备，客户端连上电脑后也会提示"请在对端窗口操作"。

## 部署

把 `HybridFileXfer.exe` 复制到你的部署目录（如 `C:\HybridFileXfer\`），
`HybridFileXfer.jar`、`start.exe`、JRE 均可删除/不再需要。记得 `hybridfilexfer_device.ini`
记忆设备功能属于旧 start.exe，本版本用「无参数双击 = 自动搜索」取代。

## 源码结构（对应 Java 版）

| C# | 原 Java |
|---|---|
| `src/DataByteChannel.cs` | `nio/DataByteChannel.java`（大端 + writeUTF） |
| `src/HfxClient.cs` | `core/HFXClient.java` + `jdkcore/JdkHFXClient.java` + `JdkWriteFileCall.java` |
| `src/HfxServer.cs` | `jdkcore/JdkHFXServer.java` |
| `src/HfxService.cs` | `core/HFXService.java`（收发编排；FutureTask→线程+异常槽位） |
| `src/ReadFileCall.cs` / `WriteFileCall.cs` / `SendFileCall.cs` / `ReceiveFileCall.cs` | 同名 Java 类（1MB 分块归并落盘语义一致） |
| `src/BlockingQueues.cs` | `LinkedBlockingDeque` / `ByteBuffer` 池 |
| `src/DiscoveryClient.cs` / `DiscoveryServer.cs` | UDP 5741 广播 + 子网单播扫描，协议一致 |
| `src/ClipSyncClient.cs` + `src/ClipboardIO.cs` | `clipsync/*`（协议 v2；WinForms 剪贴板，STA 线程） |
| `src/FxDirectory.cs` | `core/bean/Directory.java`（跨系统传输路径生成、非法字符替换） |
| `src/Strings.cs` | `messages_zh_CN.properties` / `messages_en.properties` |
| `src/Main.cs` | `Main.java`（参数解析/自动搜索/服务端 REPL/ADB） |

### 相对 Java 版的修正与差异

1. `get`（服务端 REPL 拉取）在 Java 版里把目的地/源基准目录写反，拉回的文件不会落到
   `received/`；C# 版已修正。
2. 传输耗时小于计时粒度时（time=0）`traffic/time` 除零崩溃——Java 版同样存在，
   C# 版已加保护。
3. 所有工作线程均为后台线程，异常不会挂住进程退出；网络错误统一转为 IOException 处理。
4. `-v` 版本串注明 C# 重构版；帮助文本增加 `-a/--server/--no-clipsync` 说明。
5. 界面文案只保留中文/英文两套（原 ja/ko/zh_TW 未移植，非 zh 环境回退英文）。

### 已知未覆盖（需要真机验证）

- 手机端全流程（浏览/勾选/双向同步开关通知）——本机无手机，协议按 302/v2 逐字节对齐实现，
  建议先与 v3.3.3 手机端做一次实机互传验证。
- `DELETE_FILE` / `MKDIR` 控制指令由手机端发起（已实现，端到端测试未覆盖）。
- ADB 模式需要 PATH 里有 adb 或程序目录放 adb.exe。
