# P1 UDP 视频网关

单会话 Node.js 进程，适用于 Windows 上的 MuMu 和受控 Tailscale 网络。使用原版 scrcpy-server 4.0，手机负责启动 server。P0 探针与 P1 不兼容，两端须同时更新。

## 运行

首次从仓库 gateway 目录部署时执行 `npm ci --ignore-scripts`，可运行 `npm test`。MuMu 的 adb.exe 默认路径见 gateway.js，可用环境变量 ADB 指定。确保网关有权访问 127.0.0.1:16384，且手机能直达 Windows 的 tailnet UDP 端口。命令中的变量替换为对应设备的 Tailscale IPv4。

```powershell
node gateway.js $WindowsTailIP $PhoneTailIP 41690
```

看到 listening 后，在 AScrcpy 投屏设置里开启「UDP 视频网关（实验）」并重新投屏。连接主机应指向 Windows 的 tailnet 地址，ADB 继续用原入口。手机 Logcat 过滤 UdpGateway。不要同时运行相同地址和端口的 P0 网关。网关不负责穿透防火墙，不能用内嵌 Tailcat TCP 转发替代系统 UDP 路由。

- 首次 HELLO 后在 25 秒时间窗内重试 adb connect、get-state、forward，失败间隔 500 ms；等待期间收到不同会话的 HELLO 时退出旧会话以便拉起新会话。网关消费视频连接的 dummy 后回 READY，手机按设置先接可选的 AAC 音频，再接控制。两者都走原 ADB 链路，网关只接视频。
- 空闲等首个 HELLO 最多 180 秒，会话建立后允许手机短暂切后台，连续 120 秒未收到有效 REPORT 或视频连接关闭时清理退出。每次投屏前重新运行。Ctrl+C 也会尝试删除本进程的 forward。异常强杀后检查 adb forward --list，仅移除本次残留映射。
- 仅绑定 100.64.0.0/10 中明确指定的本机地址。来源必须是指定手机 IP，首个 HELLO 固定源端口和随机 128 位会话标识。标识由客户端生成，经 tailnet 发送，不是独立身份认证或报文 MAC。仅在可信 tailnet 与访问策略下使用。请勿记录会话标识。

## ASV1 线格式

控制数据报用 ASCII。PROBE 携带八位十六进制 scid 和序号，空格填至 1168 B，绑定会话前原样回显。HELLO 携带 scid 和 32 位十六进制会话标识，READY 回同一标识。REPORT 每秒携带会话标识和 0–10000 的丢包估算值（万分比）。网关按字节预算节流，默认 32 Mbps，报告超过 8% 时 24 Mbps。等待队列超过约 180 ms 的预算时丢弃新普通帧，新 IDR 清空旧队列。未调整编码器码率。

视频报文使用大端，头长 52 B，以下为字节偏移。

|偏移|字段|
|---|---|
|0、4|ASV1 四字节魔数、16 字节会话标识|
|20、24、28|数据报序号 u32、编码帧号 u32、微秒 PTS u64|
|36、40、42、44|合并载荷长 u32、宽高各 u16、CONFIG 长 u32|
|48、50、51|组首数据片索引 u16、组内符号号 u8、IDR 标志 u8|

载荷为 Annex B H.264。检测到 NAL type 5 时在帧前加上最新 CONFIG（SPS/PPS）。分片大小为 min(1100, 合并长度)，末片补零。每 10 个数据片成组，尾组按剩余片数缩短，普通组加 3 个、IDR 组加 5 个 RS 校验片。组内前 k 片为原文，收到任意 k 个不同符号即可恢复。Node WASM 和 Android Backblaze 使用相同的跨端测试向量。

手机最多缓存 12 帧、8 MiB 合并载荷，单帧上限 2 MiB，另有纠错工作区。整帧缺号等 250 ms，缺片按 250 ms 加帧长/1500 ms 等待。超时丢弃参考链，控制通道发 0x11 重置视频，重试间隔按 900、1800、3600 ms 退避；收到完整 IDR 和 CONFIG 才恢复。手机 前台连续 2 秒无有效包时主动请求 RESET_VIDEO，尝试恢复后仍连续 6 秒无有效包、前台 15 秒无完整帧或后台 120 秒无有效包即失败。重启模拟器导致已有 server 消失时需重建整个投屏会话。
