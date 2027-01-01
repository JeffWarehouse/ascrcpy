# P1 UDP 视频网关

常驻 Node.js 进程，同时只处理一个会话，适用于 Windows 上的 MuMu 和可信局域网或 Tailscale 网络。使用原版 scrcpy-server 4.0，手机负责启动 server。P0 探针与 P1 不兼容，两端须同时更新。

## 运行

首次部署时，将仓库的 `gateway/` 目录复制到 Windows 部署主机，在该目录下执行 `npm ci --ignore-scripts`，可运行 `npm test`。MuMu 的 adb.exe 默认路径见 gateway.js，可用环境变量 ADB 指定。确保网关有权访问目标 MuMu 实例，且手机能直达 Windows 的 UDP 端口。命令中的变量替换为对应设备的 Tailscale IPv4。

```powershell
node gateway.js $WindowsTailIP $PhoneTailIP 41690
```

看到 listening 后，在 AScrcpy 投屏设置里开启「UDP 视频网关（实验）」并重新投屏。连接主机填写手机可访问的部署主机局域网或 tailnet 地址，ADB 继续用原入口。手机 Logcat 过滤 UdpGateway。不要同时运行相同地址和端口的 P0 网关。网关不负责穿透防火墙，不能用内嵌 Tailcat TCP 转发替代系统 UDP 路由。

- 首次 HELLO 后在 25 秒时间窗内重试 adb connect、get-state、forward，失败间隔 500 ms；等待期间收到不同会话的 HELLO 时退出旧会话以便拉起新会话。网关消费视频连接的 dummy 后回 READY，手机按设置先接可选的 AAC 音频，再接控制。两者都走原 ADB 链路，网关只接视频。
- 默认依次检查 `127.0.0.1:16384` 和 `127.0.0.1:16416`。`findDevice` 在各实例的 /proc/net/unix 查找对应会话的 scrcpy socket，未命中时沿用当前设备（初始为第一个）。端口后的第四个参数可传逗号分隔的设备序列号列表。
- 会话连续 120 秒未收到有效 REPORT、客户端 STOP、视频断开或帧头异常时，`resetSession` 清理转发和队列，保留 UDP 监听，等待下一次 HELLO。旧连接和重试回调会检查会话归属。Ctrl+C 会尝试清理转发并退出。异常强杀后用 `adb forward --list` 检查，仅移除本次残留映射。

## 在 Windows 部署主机上配置开机自启

`gateway/gateway.js` 是唯一源码，部署主机只运行其副本。以下为 2026-12-30 版本的 MD5 示例，实际部署时请以本次发布的文件为准。

MD5 为 `c9aa94d777c0f25e97207b2223b94d9d`（短码 `c9aa94d7`）。

以下示例使用部署目录 `C:\Users\jeff\ascrcpy-p1-1216`。请按实际环境调整 `gwloop.ps1` 中的部署目录、日志路径和 Node 路径，确保 SYSTEM 账户能访问 Node 和 ADB。

在部署主机的任务计划程序中创建任务 `AScrcpyUdpGatewayLoop`，使用 SYSTEM 账户，将触发器设为系统启动时（AtStartup）。将以下命令中的脚本路径替换为实际路径，作为任务的启动操作。

```powershell
powershell.exe -NoProfile -File "C:\Users\jeff\ascrcpy-p1-1216\gwloop.ps1"
```

脚本运行 `node gateway.js 0.0.0.0 auto 41690`，输出追加到 `gw-loop.log`，Node 退出后等 1 秒再启动。通配绑定覆盖所有 IPv4 接口。auto 从合法 PROBE 或 HELLO 识别手机地址。即使指定初始对端，其他地址的合法 PROBE 也可能改变对端。请用防火墙限制可信来源，勿暴露至公网。随机会话标识不提供独立身份认证，请勿记录。

## 从仓库同步到部署主机

1. 在仓库的 `gateway/` 目录中运行测试，计算 MD5，确认后上传文件。以下示例在 macOS 上执行，`stream-host` 是已配置登录用户的 SSH 别名。请替换为自己的部署主机别名和目标路径。
   ```sh
   npm test
   md5 gateway.js
   scp gateway.js stream-host:C:/Users/jeff/ascrcpy-p1-1216/gateway.js
   ```
2. 在部署主机上打开 PowerShell，按实际路径执行 `Get-FileHash C:\Users\jeff\ascrcpy-p1-1216\gateway.js -Algorithm MD5`，逐位核对完整值，忽略大小写。每次发布记录新值和提交号。
3. 等投屏结束，在管理员 PowerShell 重启任务。
   ```powershell
   Stop-ScheduledTask -TaskName AScrcpyUdpGatewayLoop
   Start-ScheduledTask -TaskName AScrcpyUdpGatewayLoop
   Get-NetUDPEndpoint -LocalPort 41690
   ```
4. 确认端口由新 Node 进程持有，日志新增 listening 记录。**空闲 120 秒只重置会话，不会加载新文件**。若不重启任务，需等旧 Node 进程退出、保活脚本重新拉起才生效。

## ASV1 线格式

控制数据报用 ASCII。PROBE 携带八位十六进制 scid 和序号，空格填至 1168 B，绑定会话前原样回显。HELLO 携带 scid 和 32 位十六进制会话标识，READY 回同一标识。会话就绪且发送队列为空超过 500 ms 时，网关向对端发送 `ALIVE <key>` 保活数据报；保活包不计入 `sentBytes`、`datagrams`、`seq`，客户端核对 key 一致后仅刷新收包活性（不进入重组器，不计入 `receivedPackets` 或 `invalidPackets`），错误 key 按非法包拒绝。REPORT 每秒携带会话标识和 0–10000 的丢包估算值（万分比）。网关采用 AIMD 自适应字节预算节流：初始与会话重置为 `limit = 4000` bytes/ms（32 Mbps）；收到合法 REPORT 后，`loss > 15%` 时按 `0.6x` 降速，`loss > 3%` 时按 `0.8x` 降速（最低 `500` bytes/ms），`loss === 0` 且低于 `4000` 时每次 `+250` bytes/ms 回升；非关键帧丢弃阈值使用 `max(limit * 180, 2000 * 180)`，避免低速时误杀大 IDR 后的正常 P 帧。未调整编码器码率。

网关仅缓存最近 1 个 IDR 帧的分片用于轻量重传（新 IDR 到达或会话重置时清空）。客户端可发送 ASCII `NACK <key> <frameNumber> <base> <idx1,idx2,...>`（仅针对未完成 IDR 块且缺片 ≤ 6，每块最多 2 次、距过期 ≥ 60 ms）；网关校验 `key` 与当前 IDR 帧号后，单片最多重传 2 次、单帧累计重传上限 `min(32, totalPackets)`，拷贝分片并刷新 `queuedAt` 插队到发送队列头部（由 pacer 重新分配 `seq` 计数），在 `videoStats` 中新增 `nackRetransmits`。老网关忽略 `NACK`、老客户端不发 `NACK`，保持向后兼容。

`videoStats` 中的 `datagrams`、`sentBytes` 是调用 `udp.send()` 的次数和字节数；`sendErrors` 是同步抛出或发送回调返回错误的次数，`lastSendErrorCode` 保留最近错误码。发送回调成功只表示本机协议栈接受发送，不代表手机已收到。

视频报文使用大端，头长 52 B，以下为字节偏移。

|偏移|字段|
|---|---|
|0、4|ASV1 四字节魔数、16 字节会话标识|
|20、24、28|数据报序号 u32、编码帧号 u32、微秒 PTS u64|
|36、40、42、44|合并载荷长 u32、宽高各 u16、CONFIG 长 u32|
|48、50、51|组首数据片索引 u16、组内符号号 u8、IDR 标志 u8|

载荷为 Annex B H.264。检测到 NAL type 5 时在帧前加上最新 CONFIG（SPS/PPS）。分片大小为 min(1100, 合并长度)，末片补零。每 10 个数据片成组，尾组按剩余片数缩短，普通组加 3 个、IDR 组加 5 个 RS 校验片。组内前 k 片为原文，收到任意 k 个不同符号即可恢复。Node WASM 和 Android Backblaze 使用相同的跨端测试向量。

手机最多缓存 12 帧、8 MiB 合并载荷，单帧上限 2 MiB，另有纠错工作区。整帧缺号等 250 ms，缺片按 250 ms 加帧长/1500 ms 等待。超时丢弃参考链，控制通道发 0x11 重置视频，重试间隔按 900、1800、3600 ms 退避；收到完整 IDR 和 CONFIG 才恢复。手机前台连续 2 秒无有效包（含 `ALIVE <key>` 保活）时主动请求 RESET_VIDEO，尝试恢复后仍连续 6 秒无有效包、前台处于未同步状态持续 15 秒未恢复出完整帧或后台 120 秒无有效包即失败。重启模拟器导致已有 server 消失时需重建整个投屏会话。
