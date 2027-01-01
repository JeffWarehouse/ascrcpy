# AScrcpy 项目架构

## 1. 目标与范围

AScrcpy 让一台 Android 设备作为控制端，通过 ADB 连接另一台 Android 设备，在目标端以
`shell` 身份启动 scrcpy-server，将目标屏幕和音频编码流传回控制端，并把控制端触摸事件注入目标端。

当前版本聚焦于最小可用链路：

- 已启用的 TCP ADB（默认端口 5555）、Tailcat 端口共享、Android 11+ 无线调试配对与 TLS 连接、USB Host ADB；
- scrcpy-server 4.0；
- H.264 视频和 AAC 音频转发；
- `MediaCodec` 硬件解码到 `SurfaceView`；
- 单点、多点触摸和按键控制消息；
- Compose 连接、诊断、设备管理、自动启动预览、沉浸式全屏及错误状态界面。

Android 11+ 无线调试配对码、二维码配对与 NSD 服务发现，以及 USB Host ADB 已接入。剪贴板同步尚未实现。

## 2. 模块与依赖

```text
┌──────────────────────────────────────────────────────────────┐
│ app · ernest.ascrcpy                                        │
│ Compose UI / Activity / ViewModel / SurfaceView / server资产 │
└──────────────────────┬───────────────────────┬───────────────┘
                       │                       │
                       ▼                       ▼
┌──────────────────────────────────┐  ┌─────────────────────────┐
│ scrcpy · ernest.ascrcpy.scrcpy   │  │ adb public facade       │
│ server生命周期、流协议、解码、控制 │  │ 连接、shell、push、通道   │
└──────────────────┬───────────────┘  └─────────────────────────┘
                   │                              ▲
                   └──────────────────────────────┘
                              仅依赖公共接口
```

Gradle 依赖方向为：

```text
app ──► scrcpy ──► adb
 └────────────────► adb
```

反向依赖不允许出现。特别是 `adb` 不得感知 scrcpy、Compose 或具体产品 UI。

### `:app`

主要职责：

- `MainActivity`：Activity 与 Compose 根节点；
- `MainViewModel`：组合 ADB 与 scrcpy 状态，持有会话生命周期；
- `MainScreen`：目标地址输入、连接诊断、视频 Surface、全屏/刘海区适配、触摸坐标映射和悬浮遥控器。
  连接后，「设备管理」和「传文件」共用 `DeviceScreen`，分别通过 `initialTab` 打开命令页（0）和文件页（2）。
  初始值仅在首次进入时生效，超出 0–2 时回到命令页；
- `ui/device`：共用当前 ADB 会话的命令、应用管理与文件浏览页面；应用列表显示包名及当前用户的停用状态，数据清空、停用/启用和当前用户卸载通过包管理器命令执行并校验结果，文件下载使用系统目录选择器，目录读取通过公共 `AdbChannel` 的 `sync: LIST` 服务完成；
  - 上传和安装通过 SAF `OpenDocument` 单选文件，界面在 IO 线程打开并关闭输入流。上传前重新列目录，遇同名普通文件需确认，目录和链接不覆盖。`DeviceManager.uploadFile` 调用 `AdbClient.push` 流式写入，默认权限为 `0644`。
  - `DeviceManager.installApk` 查询当前用户，将 APK 推送至 `/data/local/tmp/` 下的随机临时路径，执行 `pm install -r --user <id> <path>`，校验输出和可用的退出码。无论推送或安装是否成功，都尝试清理临时文件。成功后刷新对应列表，刷新失败单独提示。
- `assets/scrcpy-server-v4.0`：与客户端协议严格匹配的服务端二进制。

`app` 是组合根，只负责调用库接口，不应实现 ADB framing 或 scrcpy 二进制协议。

### 独立 `adb` 库

这是由 [独立仓库](https://github.com/Ernest-su/adb) 通过 JitPack 发布的 Android Library；本仓库固定依赖 `v0.2.1`，不再包含其源码模块。公共抽象包括：

| 接口/模型 | 职责 |
|---|---|
| `AdbClient` | 连接、断开、shell、push、打开任意 adbd service |
| `AdbChannel` | ADB 逻辑流的全双工读写 |
| `AdbClientFactory` | 隔离具体 Client 构造方式 |
| `AdbKeyProvider` | ADB RSA 身份签名及公钥编码 |
| `AdbTransport` | 与 TCP、USB 等无关的原始字节传输 |
| `AdbTransportFactory` | 注入具体底层 transport |
| `AdbConnectionState` | 连接、授权、成功和失败状态 |

默认实现分层：

```text
DefaultAdbClient
├── protocol/AdbPacket        ADB packet 编解码、校验与命令常量
├── crypto/FileAdbKeyProvider 2048-bit RSA 身份及持久化
├── transport/TcpAdbTransport Socket TCP transport
├── transport/TlsAdbTransport 无线调试 TLS transport
└── transport/UsbAdbTransport Android USB Host transport
```

`DefaultAdbClient` 在一条 transport 上维护后台 reader，并依据 local id 将 `OKAY`、`WRTE`、
`CLSE` 分发给多个 `AdbChannel`，因此 scrcpy 的视频、音频、控制流与 server shell 可以并行存在。

USB Host 使用库提供的 `UsbAdbTransport`，App 负责枚举设备与申请 Android USB 权限。无线调试使用配对端口建立信任，再通过独立连接端口进入 TLS ADB 会话。二维码由 App 生成，并通过 Android NSD 发现目标配对和连接服务。配对码和二维码配对成功后都按返回的 GUID 匹配 `_adb-tls-connect._tcp` 服务并自动连接；明确输入 Tailscale 地址时连接主机保留该地址，普通 Wi-Fi 配对则使用匹配服务解析出的地址，连接端口始终取自 NSD。发现或自动连接失败时回退到手动连接端口输入。`adb` v0.2.1 的无线 TLS 证书与 AOSP 字段保持一致，并允许调用方把 TCP、配对和 TLS socket 绑定到指定 Android `Network`。若整体替换成第三方
ADB 库，则实现新的 `AdbClient`，上层 `scrcpy` 和 `app` 无需修改。

App 按 GUID 保存多个无线设备的目标端上报名称、配对/路由地址和最近发现端口。ADB 私钥仍由库保存在
`noBackupFilesDir`；设备记录只用于列表展示与重新发现，不替代 TLS 身份。下次启动只加载列表，不发起连接；
用户选择设备并点击“查找并连接已保存设备”后才按 GUID 查找当前 `_adb-tls-connect._tcp` 服务并连接。
最近端口仅用于发现失败后的手动回退，因为目标端可随时更换端口。“配对其他设备”保留现有列表并打开新配对表单。

连接历史按连接方式隔离保存。TCP 记录主机与端口，普通 Tailcat 记录 Tailcat 地址与远端端口，Tailcat
无线记录 Tailcat 地址、配对端口与 TLS 连接端口；记录仅在连接成功后写入，按完整参数组合去重并置顶，
可从对应连接方式的最近连接列表回填或删除。无线调试继续使用上述按 GUID 保存的设备身份记录，二维码
配对成功后也进入该列表。六位配对码、二维码秘密、ADB 私钥和认证令牌均不进入连接历史。USB 没有稳定且
可复用的连接参数，因此只枚举当前已连接设备，不持久化历史。

Tailcat 连接由 `app` 的 `TailcatForwarder` 管理官方 Tailcat 进程。它将被控端共享的 ADB 端口映射到控制端随机分配的 `127.0.0.1` 端口，然后把本地端口交给现有 `AdbClient.connect`。断开连接或销毁 ViewModel 时停止进程；ADB framing 和 scrcpy 协议仍由原有模块负责。普通 Tailcat 模式使用已有 TCP ADB 端口。新增独立 Tailcat 无线配对模式在一个进程中将当前配对与 TLS 连接端口分别映射到随机回环端口，等待全部映射就绪后调用公共 `AdbClient.pairWireless` 与 `connectWireless`；不经 NSD 发现，不保存地址或配对码，成功配对后清空码。若目标端在提交密钥后关闭配对协议而导致配对结果无法确认，App 仍尝试 TLS 连接；连接成功即视为配对恢复成功，失败则区分转发、配对未确认、配对后连接和已配对连接阶段给出提示。已配对设备可仅转发当前连接端口并复用持久化身份连接。每阶段设有超时，失败和取消停止本次进程，断开与 ViewModel 销毁亦清理进程；有界等待退出，必要时强制结束。日志只记录端口、阶段与异常类型，不记录完整地址、配对码、异常消息或子进程原始输出。应用不自动开启目标 adbd 或撤销目标已配对身份。内置官方 v0.7.0 ARM64/ARMv7/x86_64 可执行文件及校验摘要见第三方声明。

### `:scrcpy`

主要组成：

| 类型 | 职责 |
|---|---|
| `ScrcpyClient` | 上传/启动 server、打开通道、管理协程与关闭顺序 |
| `VideoStreamDecoder` | 解析 codec/session/frame 元数据并驱动 `MediaCodec` |
| `AudioStreamReader` / `AudioStreamDecoder` | 解析 AAC 音频包，通过 `MediaCodec` 解码并用 `AudioTrack` 播放 |
| `ControlMessageWriter` | 序列化触摸、按键、文字输入、设置目标剪贴板和显示电源控制消息 |
| `ScrcpyConfig` | 分辨率、视频码率、最大帧率、音频开关及可选 UDP 网关地址 |
| `ScrcpyState` | 安装、启动、连接、播放、失败状态 |

该模块只通过 `AdbClient` 与设备通信，不依赖默认 TCP 实现。

## 3. ADB 连接架构

### 3.1 认证握手

```text
Controller App                           target adbd
     │                                       │
     │ CNXN(host::features=...)              │
     ├──────────────────────────────────────►│
     │ AUTH(token)                           │
     │◄──────────────────────────────────────┤
     │ AUTH(signature) 或 AUTH(public key)   │
     ├──────────────────────────────────────►│
     │ CNXN(device banner)                   │
     │◄──────────────────────────────────────┤
```

首次连接时目标设备可能要求用户确认 RSA 指纹。私钥保存在应用的 `noBackupFilesDir`，不会通过
Android 自动备份迁移。协议 `0x01000001` 的 peer 可以发送零 checksum，因此读取端同时接受有效
checksum 和零值。

### 3.2 ADB 多路复用

每个逻辑流通过 `OPEN/OKAY/WRTE/CLSE` 在单条 ADB transport 上复用。当前会话通常同时存在：

- `shell:CLASSPATH=... app_process ...`：保持 server 进程存活；
- `localabstract:scrcpy_<scid>`：视频通道；
- `localabstract:scrcpy_<scid>`：音频通道（启用时）；
- `localabstract:scrcpy_<scid>`：控制通道。

server shell 不能用简单的 `command &` 启动后立即关闭：部分系统会随 shell stream 结束清理子进程。
当前实现通过公共 `AdbClient.open("shell:…")` 持有原始 shell channel，并有界缓冲丢弃输出；停止时显式关闭它，同时取消读取任务。不会长期占用 `AdbClient.shell` 的操作互斥锁，因此投屏期间仍可执行诊断和设备管理命令。

## 4. scrcpy 会话时序

全屏和普通预览共用遥控器的“切换设备”入口。列表读取所有连接方式的 `connectionHistory`，
按成功连接时记录的 key 标记当前项。普通表单选择历史仍只回填参数。切换时，`MainViewModel`
先回填所选记录并清空配对码，取消并等待投屏启动任务结束，停止 scrcpy，断开 ADB，
等待已有 Tailcat 转发进程退出。清理成功后才调用 `connect()`，沿用连接成功后的自动投屏流程。
忙碌、当前项或已删除的记录不会触发断开。取消选择保留原会话，清理失败则停止切换。

```text
MainViewModel       ScrcpyClient         AdbClient         target Android
     │                    │                  │                    │
     │ start(config)      │                  │                    │
     ├───────────────────►│ push(server.jar) │                    │
     │                    ├─────────────────►│ sync SEND/DATA     │
     │                    │                  ├───────────────────►│
     │                    │ shell app_process│                    │
     │                    ├─────────────────►│───────────────────►│
     │                    │ open video       │                    │
     │                    ├─────────────────►│ localabstract      │
     │                    │ open audio (on)  │                    │
     │                    ├─────────────────►│ localabstract      │
     │                    │ open control     │                    │
     │                    ├─────────────────►│ localabstract      │
     │                    │ codec/session/frame packets           │
     │                    │◄───────────────────────────────────────┤
     │ Streaming(size)    │                  │                    │
     │◄───────────────────┤                  │                    │
     │ touch/key          │ control message  │                    │
     ├───────────────────►├───────────────────────────────────────►│
```

server 使用 `tunnel_forward=true` 在目标端监听 abstract Unix socket。控制端通过 adbd 的
`localabstract:` service 直接连接，不需要在控制端 Android 上运行外部 `adb` 可执行程序。
App 的投屏参数卡片把画质预设与音频开关保存在 `SharedPreferences` 中。手动开始或连接成功后自动开始时，
`MainViewModel` 把当前设置映射成 `ScrcpyConfig`。同一次投屏重建 Surface 时沿用该配置。
清晰档保留原有的 1920 px 长边上限、8 Mbps 视频码率与 60 fps 上限，音频默认开启。
原画档使用 `maxSize = 0`、16 Mbps 视频码率和 60 fps 上限。服务端不额外限制长边，
实际输出仍受编码器尺寸与对齐要求约束。
scrcpy-server 4.0 按视频、音频、控制的顺序接受连接。`ScrcpyConfig.audioEnabled` 默认为 `true`，
此时传入 `audio=true audio_codec=aac audio_source=output`。设为 `false` 时只传入 `audio=false`，
依次建立视频和控制通道。

## 5. 视频数据链路

```text
目标屏幕 → scrcpy-server MediaCodec encoder → ADB video channel
         → 4-byte codec id
         → 12-byte session/frame header
         → H.264 payload
         → VideoStreamDecoder
         → Android MediaCodec decoder
         → SurfaceView
```

当前只接受 codec id `h264`。视频流包含两类 12 字节大端序 header：

- session packet：最高位为 1，携带 width/height；
- media packet：携带 config/key-frame 标记、PTS 和 payload 长度。

收到新的 session size 时重建 decoder，以处理旋转、折叠或目标显示尺寸变化。视频 payload 长度有
上限检查，避免畸形数据触发无界内存分配。

### 5.1 音频数据链路

音频通道先读取 4 字节大端 codec ID `0x00616163`，再读取每包 12 字节大端头及 AAC 数据。
包头包含 8 字节 PTS 和标志、4 字节 payload 长度。客户端在分配内存前检查长度，首个配置包的
`AudioSpecificConfig` 用作 `MediaCodec` 的 `csd-0`。解码器输入为 `audio/mp4a-latm`、48 kHz、
双声道。`AudioTrack` 以流式模式播放 PCM，采样率、声道和编码来自解码器输出格式。

UDP 视频模式下，音频仍走 ADB。独立协程读取 AAC，队列只保留最近 5 包。
按远端 PTS 和本地单调到达时间估算相对延迟，解码前和 PCM 输出前跳过落后至少 150 ms 的音频。
用已写帧数与播放头估计积压，达到 120 ms，或积压至少 40 ms 且总估算延迟达到 180 ms 时清空播放队列。
单次 PCM 写入等待上限约 45 ms。TCP 视频模式沿用原播放流程。

音频采集需要目标端 Android 11 或以上。目标端返回 codec ID `0` 时结束音频任务并保留投屏，
音频解码或播放的异常也由音频任务单独处理。停止会话会关闭音频通道并释放解码器和播放器。

## 6. 控制数据链路

`SurfaceView` 接收本地 `MotionEvent`，先按 fit-center 内容区域将本地坐标映射为远端视频坐标：

```text
scale = min(viewWidth / remoteWidth, viewHeight / remoteHeight)
remoteX = (localX - contentLeft) / scale
remoteY = (localY - contentTop) / scale
```

letterbox 区域的事件被忽略。每个 Android pointer id 被保留，并序列化为 scrcpy 32 字节 touch
message。MOVE 事件会为所有当前 pointer 分别发送消息。

全屏和普通预览都使用 session 上报的实际宽高比约束 `SurfaceView`，在可用区域内按
fit-center 策略居中显示，多余区域保持黑色，不拉伸或裁剪被控设备画面。

控制消息采用大端序，包含 action、pointer id、远端坐标、远端尺寸、pressure 与 button flags。

全屏和普通预览的浮动遥控器都提供文字输入。`MainViewModel` 通过 `ScrcpyClient.injectText()` 发送 ASCII，
通过 `setClipboard(..., paste = true)` 粘贴其他 Unicode 文本，也允许用户显式选择剪贴板粘贴。
清空远端输入框使用 `injectKeyTap()` 向焦点控件发送 40 次退格。

## 7. 状态与所有权

### ADB 状态

```text
Disconnected → Connecting → Authorizing → Connected
                       └───────────────→ Failed
```

### scrcpy 状态

```text
Idle → InstallingServer → StartingServer → ConnectingStreams → Streaming
  ▲              └────────────── 任意阶段 ───────────────────→ Failed
  └──────────────────────────── stop/close ───────────────────────┘
```

`MirroringSessionController` 与 `MirroringService` 持有长生命周期会话：

- Activity/Compose 提供和销毁 `Surface`；
- `MirroringSessionController` 拥有 `AdbClient`、`ScrcpyClient`、`TailcatForwarder` 及会话状态，不在 `MainViewModel.onCleared()` 中销毁；
- `MirroringService` 以 `connectedDevice` 前台服务类型运行保活通知（含「断开」操作按钮），避免切后台被系统回收；
- `ScrcpyState.Streaming.stats` 按会话提供 StateFlow。每秒按实际间隔统计提交渲染的输出缓冲数，UDP 复用 REPORT 丢包估算并累计成功写出的 RESET；逐秒 JSON 另记录校验失败包数、`receive()` 与下一轮读取循环的最大间隔、最近有效包/完整帧/恢复窗口年龄及重组同步状态，用于区分无网络包、socket 阻塞和读取协程停摆；
- UDP 在非配置变更的 onStop 通过 `ScrcpyClient.setVideoVisible(false)` 暂停组帧和解码，继续收包与 REPORT。onStart 且 Surface 有效后，视频线程释放旧解码器、限时清空 socket、清理重组窗口并立即请求带配置的 IDR。仅 onPause 不触发；
- TCP 和未切后台的普通 Surface 切换保持原行为。`Surface` 销毁时仅解绑输出（解码器继续消费帧但不渲染），`Surface` 重建后通过 `MediaCodec.setOutputSurface()` 无缝重绑，不重连 ADB、不重启 `scrcpy-server`；
- `ScrcpyClient` 拥有 server、video、audio 和 control 通道与读取任务；
- stop 或断开时取消读取任务并关闭会话通道，通过关闭 shell 通道触发 server 退出并停止前台服务。

连接成功后 `MainViewModel` 会在视频 Surface 就绪时自动启动 scrcpy。UI 默认进入隐藏系统栏的
沉浸式预览；悬浮遥控器可整体拖动，靠近屏幕两侧时吸附并收缩为遥控器图标，从边缘拖出后恢复完整面板。
面板提供方向/确定/返回/Home/菜单、音量加减和红色电源按键；电源键左侧提供关闭/打开目标屏幕的切换按钮，使用 scrcpy 4.0 的 type=10 加布尔值控制消息，关闭实体屏幕时继续投屏。切换状态表示最后成功发送的请求，并非设备状态回读；会话结束后重置，外部实体按键操作不会同步。长按收缩后的图标或点击展开后左上角按钮，可在全屏预览与普通主界面之间切换。
视频可延伸到屏幕裁切区，但全屏悬浮控件始终受 safe-drawing insets 约束。普通主界面的遥控器仅在预览容器内拖动和缩放，避免覆盖连接操作与日志。

控制端旋转和窗口尺寸变化由 `MainActivity` 原地处理，不能仅因配置变化重建 Activity 并关闭连接。
`MainViewModel` 从 SharedPreferences 分别恢复屏幕方向和 App 内自动旋转开关。方向缺失或未知时
默认跟随系统，此时开关关闭请求 `UNSPECIFIED`，开启请求 `SENSOR`。锁竖屏和锁横屏分别请求
`PORTRAIT` 和 `LANDSCAPE`，禁用开关并保留原值。方向只作用于控制端，与视频尺寸无关。

Compose 切换普通/全屏布局时可能短时间创建多个 `SurfaceView`；`MainViewModel` 只接受当前
`Surface` 实例的销毁通知，并在 Surface 稳定后再启动镜像，避免旧 Surface 的回调停止新会话。
`ScrcpyClient` 通过会话代次隔离异步任务，已取消或过期任务的失败不能覆盖当前会话状态。

投屏会话由 `MirroringService`（`foregroundServiceType="connectedDevice"`）提供前台保活，切后台或 Activity 重建时音频与控制链路持续运行，回到前台后自动重绑 `Surface` 恢复画面。

## 8. 安全与兼容性

- 目标设备必须主动启用并授权 ADB；应用不会绕过系统授权。
- 不记录 RSA 私钥或 AUTH token。
- UI 展示 shell 诊断输出时应避免默认执行包含敏感信息的命令。
- scrcpy wire protocol 是内部协议，server 和 client 必须锁定同一版本。
- `scrcpy-server-v4.0` 是基于 scrcpy 官方 `v4.0`（Apache-2.0）施加最小补丁（`patches/scrcpy-v4.0-dynamic-bitrate.patch`，新增 `TYPE_SET_VIDEO_BITRATE = 22` 支持 0ms 动态码率调节）构建的服务端二进制；分发要求、补丁说明、SHA-256 与复用范围见 `THIRD_PARTY_NOTICES.md`。
- legacy TCP ADB 是明文 transport，应只在可信网络使用；Android 11+ 无线调试使用配对和 TLS 连接。

## 9. 测试策略

| 层级 | 当前覆盖 | 后续重点 |
|---|---|---|
| 独立 `adb` 仓库单元测试 | endpoint 校验 | packet、AUTH、公钥、stream 分发、sync push |
| `scrcpy` 单元测试 | 服务端输出有界读取、错误与取消传播、AAC 包头和边界检查 | 视频 frame header、状态转换 |
| `app` 单元测试 | 悬浮遥控器边界与展开/收起/贴边/缩放比例运算 | 主题、连接历史筛选 |
| Android instrumentation | Compose 连接界面、遥控器与投屏坐标映射，音频开关下的通道建立和会话状态 | 真实设备上的连接与播放回归 |
| 云设备 E2E | ADB、shell、push、server、1920×1072 streaming | 双设备画面内容、旋转、多点触控、断线重连 |

完整本地验证命令：

```shell
./gradlew :scrcpy:testDebugUnitTest \
  :app:testDebugUnitTest \
  :app:assembleDebug \
  :app:connectedDebugAndroidTest
```

## 10. 演进方向

建议保持现有边界按以下顺序扩展：

1. 为 ADB packet、控制消息和视频 header 增加确定性单元测试；
2. 扩展无线发现和设备选择；
3. 增加多 USB 设备选择与插拔处理；
4. 增加断线重连、超时与显式 server 日志通道；
5. 增加 device-message reader 和剪贴板同步；
6. 用前台服务承载需要跨 Activity 生命周期的长会话。

### UDP 视频网关（实验）

`ScrcpyConfig.udpGatewayHost` 默认为 null，保留 TCP 原路径。应用内开关默认开启并持久化，网络连接取目标主机，端口默认 41690。USB 或空地址不启用。系统需能直接向网关发送 UDP，内嵌 Tailcat 只负责 TCP。仅在受控 tailnet 使用，部署见 [gateway](../gateway/README.md)。

1. 手机启动原版 server，按 audioEnabled 决定是否启用 AAC 输出音频，开启 dummy byte。UdpGatewayProbe 发送 PROBE、HELLO（scid 和随机会话标识）。网关本机 adb connect 后建立 localabstract 转发，读取 dummy 才回 READY。手机收到 READY 后，若启用音频，先打开 ADB 音频通道并沿用 AudioStreamDecoder。随后打开控制通道，沿用 ControlMessageWriter。关闭音频时直接打开控制通道。
2. 网关解析 h264 会话、配置和编码包，向首个已绑定端点发送 ASV1 分片。UdpVideoSource 核对来源、会话和长度，UdpReassembler 按帧号及块号去重、纠错、重排。每秒上报估算的原始丢包率；网关按 REPORT 执行 AIMD 自适应 pacing（初始 4000 bytes/ms，>15% 乘 0.6、>5% 且负载活跃（`>=500 B/ms` 或队列 `>=40 ms`）乘 0.8、1.5%–5% 保持、最低 500，<=1.5% 时 +100、0% 时 +250 回升至 4000；非关键帧丢弃阈值 `max(limit * 180, 120_000)` 字节，在 500 B/ms 低速下限制积压约 240 ms）。客户端智能自动画质采用四档 ABR（`960p -> 1600p -> 1920p/30fps -> 原画/60fps`，`L2` 1920p 起步 3.5 Mbps 覆盖 4.5 Mbps 甜点档，`L3` 使用 `maxSize = 0`、起步 5 Mbps、最高 12 Mbps）。仅对 IDR 帧未完成块启用向后兼容的 ASCII `NACK <key> <frameNumber> <base> <idx1,...>` 轻量重传（网关仅缓存最近 1 个 IDR、单片最多 2 次、单帧上限 min(32, totalPackets)，插队头部重新分配 `seq`；客户端统计 `nacksSent`，网关统计 `nackRetransmits`）。网关 `videoStats` 的 `datagrams/sentBytes` 是调用发送接口的计数，`sendErrors/lastSendErrorCode` 记录同步抛出或发送回调返回的本地错误；这些指标均不能证明数据报已经离开网卡或到达手机。报文格式与限制见网关说明。
3. TcpVideoSource 和 UdpVideoSource 实现 VideoSource。VideoStreamDecoder 复用 Surface 和 MediaCodec。UDP 首次在配置及 IDR 入队、执行 drain 后进入 Streaming。已同步后收到新尺寸 IDR 的首片就更新 Streaming.videoSize，统计条与触控共用该尺寸。该状态不证明屏幕已实际呈现。普通帧缺失、解码器丢参考或首帧超时后，丢弃依赖帧，通过独立 `Channel(CONFLATED)` 协程异步执行 `RESET_VIDEO`（不阻塞 UDP 接收循环），按 900、1800、3600 ms 退避重试，恢复同步后重置退避，完整 IDR 可跳过旧缺口。
4. 停止时关闭 UDP、控制与 shell。队列空闲且距上次发包超过 500 ms 时，网关发送 ASCII `ALIVE <key>` 保活包（不计入 `sentBytes`、`datagrams`、`seq` 或客户端 `receivedPackets`/`invalidPackets`）；客户端收到匹配 key 的 `ALIVE` 仅刷新收包活性而不触发 2 秒静默恢复，静态已同步画面不再误触发 15 秒超时。前台连续 2 秒无有效包（含保活）时主动请求 RESET_VIDEO，尝试恢复后仍连续 6 秒无有效包、前台未同步状态持续 15 秒未恢复出完整帧或后台 120 秒无有效包时失败，网关通过视频 EOF 或超时释放专属 forward 并退出。被控端重启后需重新启动网关并重新投屏。
