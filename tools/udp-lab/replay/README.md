# UDP 离线弱网回放

在仓库根目录用 Node 22 执行。依赖沿用网关的锁文件与 WASM 编码器，已有依赖时跳过第一行。离线回放不连接设备、不发送网络数据、不改变系统网络。

```sh
npm --prefix gateway ci --ignore-scripts
node --test tools/udp-lab/replay/test.js
node tools/udp-lab/replay/run.js --profile all --seed 42
node tools/udp-lab/replay/run.js --profile wan --seconds 30 --video-mbps 4 --fps 60 --seed 42
node tools/udp-lab/replay/run.js --profile lan --link '{"mbps":8,"delayMs":25,"lossPct":1,"jitterMs":5,"outages":[[1500,2700]]}'
node tools/udp-lab/replay/run.js --profile relay --input /tmp/asv1.jsonl
```

每行输出一个场景的 JSON，包含最终链路参数、种子、包数、字节和帧级统计。默认使用 wifi、种子 1、15 秒、每秒 30 帧、2 Mbps。合成源按固定帧大小、每秒一个携带配置的关键帧、帧内等间隔发送，通过仓库实际的 `gateway/protocol.js` 和 RS WASM 编码。载荷只用于分片与重组测试，不可交给视频解码器。它没有仿真捕获、编码时延、IDR 大小波动、网关 2 ms 发送预算或反馈控制。可改用抓取的单会话分片保留原始包大小与到达间隔。

## 场景与参数

以下均是实验配置，不能由名称推断真实网络表现。延迟是**单向**的额外传播时间，抖动均匀分布在 ±指定范围，最小传播时间为 0 ms。两个方向要分别建立 Network。仅模拟 UDP 视频时，控制通道不会新增这些延迟。

| profile | mbps | delayMs | jitterMs | lossPct |
|---|---:|---:|---:|---:|
| lan | 100 | 2.5 | 1 | 0 |
| wifi | 30 | 10 | 5 | 0.1 |
| wan | 12 | 25 | 15 | 1 |
| cellular | 8 | 40 | 30 | 3 |
| congested | 5 | 50 | 40 | 5 |
| relay | 4 | 75 | 60 | 10 |
| severe | 2 | 100 | 80 | 30 |
| extreme | 2 | 100 | 100 | 50 |
| burst、outage、reorder | 30 | 10 | 0 | 0 |

- `burst` 从 10 秒起每 10 秒丢弃 300 ms 的包，参数为 `burstEveryMs`、`burstMs`。
- `outage` 在第 3 至第 5 秒断流，`outages` 是毫秒区间数组，左闭右开。
- `reorder` 给 10% 的包额外增加 40 ms，参数为 `reorderPct`、`reorderMs`。实际乱序程度取决于包间距。独立抖动也可能打乱包序。
- `--link` 用 JSON 覆盖参数。模型对所有包计算串行发送时间，按 ASV1 字节限速，不含 IP、UDP、隧道头。待发送队列预计等待超过 `queueMs`（默认 120 ms）就丢弃，其余包占用带宽后再按入队时间检查断流、随机丢失和传播延迟。此队列是实验链路的额外队列，独立于网关自身的丢帧策略。
- 相同种子和相同输入时序下，回放结果可重复。真实设备负载与调度时序会变化。比较不同实现时应重放同一份输入，另换多个种子验证。

## 读数与接口

- `offered = scheduled + dropped`，其中 `dropped = queueDrops + outageDrops + randomDrops`。scheduled 是模型计划投递的数量。delayedPackets 只统计显式乱序延迟。maxWaitMs 统计模型中入队成功的最大等待。
- `completeFrames` / `completeKeys` 按每一块收到至少 k 个不同分片判定，表示无限等待下可重组帧数上限。`repairableBlocks` 统计最先收到的 k 片含校验片的块，假定无比特损坏。Node 只做可恢复性判定，实际恢复、超时、丢参考和 RESET 要看 Kotlin 重组器。
- `frameReadyP50Ms`、`frameReadyP95Ms` 从该帧首个源包输入算到所有块凑齐 k 片，仅统计可恢复帧；没有完整帧时为 null。不能代表点击回显、解码或显示时间。输入文件里整帧缺失的部分无法计入帧分母。
- `require('./network').capture(atMs, packet)` 返回可序列化的 `{atMs, packet}`，时间为相对起点的非递减毫秒，packet 为完整 ASV1 数据报的 base64 副本，已清零字节 4 至 19。每条记录写一行，单文件上限 64 MiB 且不超过 10 万行。仅采集获准的测试画面，视频内容仍可恢复，不要提交文件。普通逐秒统计日志不含媒体分片，无法作为输入。
- `await require('./run').scenario({profile:'wifi', seed:42, seconds:15, fps:30, mbps:2})` 生成按模拟到达时间排序的 `{packet: Buffer, atMs: number}[]`，也可传入 `input` 和 `link`。token 固定全零，供隔离测试使用。
