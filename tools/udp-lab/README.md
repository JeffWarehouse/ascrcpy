# AScrcpy UDP 实验室

## Mac 离线回归

仓库根目录运行。需要 Node 22、gateway 的 npm 依赖、带 libx264 的 FFmpeg、JDK 17、能构建 scrcpy 模块的 Android SDK。默认使用 Homebrew OpenJDK 17，其他安装位置设置 JAVA_HOME。首次安装依赖见 [回放说明](replay/README.md)。

```sh
tools/udp-lab/baseline.sh 42 > /tmp/udp-before.jsonl
# 在相同环境下切换待测实现后重跑
tools/udp-lab/baseline.sh 42 > /tmp/udp-after.jsonl
node tools/udp-lab/compare.js /tmp/udp-before.jsonl /tmp/udp-after.jsonl
```

每行一个场景。比较器检查输入哈希、场景名、种子、视频参数，输出后一次减前一次。保持链路配置及工具版本一致。脚本生成 15 秒 960×436 的 testsrc2，x264 目标 2 Mbps、30 fps、每秒 IDR。使用 gateway/protocol.js 和 WASM RS 分片，以固定 4000 bytes/ms 模拟发送，交由实际编译的 Kotlin UdpReassembler 处理。中间文件退出即清理。等长合成帧可用 `tools/udp-lab/matrix.sh 42 15 60 4`（种子、秒、fps、Mbps）。

- deliveredFrames 是 poll 交付数。maxSilenceMs 包含开头及结尾的未交付间隔，测到最后到达包与源时长的较晚者。不能当作屏幕冻结或 RTT。
- resetRequests 仅计 requestReset 返回 true 的次数。虚拟时钟按包到达或空闲 20ms 推进。没有模拟上层断流定时器、实际控制消息、编码重置反馈、解码和渲染。
- 乱序也能触发 FEC。relay 是人为设定的损伤模型，不代表某条实际 Tailscale 路径。固定种子用于复现，结论应跨多组种子复查。

## 专用模拟器联调

先按 [Android 驱动](android/README.md) 准备 AScrcpyLab。只使用空闲的专用测试网关和目标实例。目标 IPv4 需要同时可达 UDP 41690 和授权的 TCP adbd 端口。不要把 Windows 本机回环端口误作远程可达端口。网关若启用 auto 会按探针重新识别对端，不应与正在使用的会话共用。首次 ADB 授权可能需要目标端确认。

```sh
python3 -B tools/udp-lab/live.py --host "$LAB_HOST" --adb-port "$LAB_ADB_PORT" \
  --serial emulator-5554 --apk app/build/outputs/apk/debug/app-debug.apk \
  --profile wifi --quality data_saver --seconds 45 --out /tmp/ascrcpy-lab-run1
```

每轮使用新目录和新代理。UDP 41690 和 TCP 15555 仅绑定 Mac 回环，AVD 通过 10.0.2.2 访问。仅对下行 ASV1 附加弱网，握手与 REPORT 原样转发。可用 --adb-delay 50 对客户端到 adbd 的全部 TCP 写入附加每批 50ms 延迟（会有背压，包含启动及非触控数据）。实际路径延迟和 Node 定时器误差仍在。link.jsonl 是代理累计统计，client/phone.jsonl 为客户端逐秒采样，client/summary.json 为状态。未自动读取远端日志。运行结束关闭本地代理。

可选 [点击测量](latency/README.md) 需在目标测试实例打开 target.html，再增加 --clicks 10。保留足够的采集时长。首次提交后启动识别，输出 clicks.jsonl。设备守卫、首次授权、截图采集及真实流媒体路径均须实机验收。

## 本地测试

```sh
node --test tools/udp-lab/proxy.test.js tools/udp-lab/replay/test.js
(cd tools/udp-lab/android && python3 -B -m unittest)
(cd tools/udp-lab/latency && python3 -B -m unittest)
```

## 当前 Mac 上的双模拟器闭环

本机已单独配置 ~/Library/Android/ascrcpy-lab（原 SDK 不变），控制端 AScrcpyLab 使用已安装的诊断 APK，目标端 LabTarget 位于独立 avds 目录。仓库根目录运行以下任一命令。

```sh
tools/udp-lab/local.sh lan data_saver
tools/udp-lab/local.sh wifi data_saver
```

脚本会启动两台专用 AVD，在目标 WebView 打开色条，调用真实 APK、网关与视频代理，首次提交后测 10 次点击，记录约 24 秒。每轮输出位置在启动时打印，位于 ~/Downloads/AScrcpy-live-*，包括 client/phone.jsonl、client/summary.json、gateway.jsonl、lab.log 和 clicks.jsonl。结束后停止专用客户端、释放转发和本次启动的模拟器。不要并发执行。默认使用已安装版本，修改 Android 代码后需要先用专用模拟器驱动安装新 APK。

本机端口 5554 和 5556 供模拟器使用，15555、18765、41690、41691 只绑定回环。local.cjs 在专用进程内把网关监听约束到回环，并跳过模拟器序列号不适用的 adb connect。目标为 Android 14 AOSP 模拟器，未经过 JEFF2 或 Tailscale。静态页面可能长时间不产生编码帧并触发客户端静默恢复。请结合提交、重组和逐秒收包数据解读 RESET。截图测量值包含 ADB、编码解码、UI 调度、截屏与识别，不能直接用作真机时延。

## 2027-01-01 验收记录与下一位 Agent 指令

应用基线为 `5130d93`。下表是本机双 AVD 已有日志复核结果，每个场景一次，均为 data_saver，点击均识别到 10/10。目录后缀对应本机 `~/Downloads/AScrcpy-live-*`，原始日志、SDK、AVD、启动器和 APK 均未入库。新机器先跑离线回归，不能假设已具备本机环境。

| 场景 | 目录后缀 | 手机采样行 | 网关 datagrams | 最大队龄 ms | resetsTotal 末值 | 重组超时合计 | 点击观测 p50/p95 ms |
|---|---|---:|---:|---:|---:|---:|---:|
| lan | oGbZaK | 24 | 1134 | 13 | 3 | 0 | 497/705 |
| wifi | y4sw3S | 25 | 1115 | 13 | 2 | 0 | 512/689 |

两轮网关汇总 droppedFrames、idrDiscardPackets、sendErrors 均为 0。样本不足以比较场景优劣。另一次长跑 tCXooG 中有 71 次 reset、71 条静默请求 IDR 记录，尚未证明由静态画面引起。

### 可直接转发的任务

请在 feature/udp-baseline-metrics 分支先读 AGENTS.md 和 tools/udp-lab/README.md。只验收本地实验室并查明静默 reset 的触发条件。不要操作 JEFF2、实体手机或改生产逻辑、网关参数和 ASV1。按以下顺序执行。

1. 记录 git rev-parse HEAD、控制端已装 APK 的版本及可核实的哈希。检查本机专用 SDK 的 start、两台 AVD、adb、Node、gateway 依赖和 Python Pillow。执行上面的本地测试。缺少专用环境时只跑离线，列出缺项，禁止回退到其他设备。
2. 顺序执行上面的 lan 和 wifi 命令。每轮核对退出码为 0、summary.json 状态 captured、phone.jsonl 有提交、gateway.jsonl 有 summary、tapSummary 为 10/10。失败先保留该轮目录，排查启动、页面和截图识别。不要用去掉失败样本后的分位数判定通过。
3. 优先做 LAN 静态与持续动画对照。仅在实验脚本和 target.html 添加可选模式，保持默认行为。两组均禁用点击，首次提交后各采集 60 秒，交替各跑 3 次。固定 APK、档位、窗口和网络模型，保留每轮控制端 logcat 中的静默请求 IDR 事件。核实动画组确实持续输出帧。
4. 对照 scrcpy/src/main/java/ernest/ascrcpy/scrcpy/UdpVideoSource.kt 的静默恢复分支（基线第 124–134 行）。按 tsMs 对齐两端，先检查时钟偏差，会话号仅在各端本地有效。逐次列出 reset 前后 3 秒的 datagrams、receivedPackets、lastPacketAgeMs、assembledFrames、submittedBuffers、reassemblyTimeouts、syncLosses。网关逐秒行与 summary 分开，resetsTotal 取差值，不能累加。区分网关无发送、发出但未收到、收包后未拼帧和拼帧后未提交。
5. 返回每轮目录、对照表、典型事件原始行和未验证项。若仅静态组在网关停发后反复触发静默恢复，记录为支持该假设的证据。若动画组仍发生，按上一步分段继续定位。先交证据，不直接调整超时、FEC 或码率。
