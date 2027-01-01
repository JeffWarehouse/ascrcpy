# 专用 Android 模拟器驱动

此目录只在名为 `AScrcpyLab` 的已启动 Android Emulator 上运行。驱动要求显式 `--serial emulator-数字`，先用 `adb emu avd name` 核对实例，再安装或启动。不会选择 USB 手机、清空日志或改动网关。使用独立测试实例，禁止与其他用户共享被控端。依赖 Python 3.9+ 标准库、Android SDK 的 `adb` 及系统自带 UIAutomator。

## 使用步骤

在仓库根目录执行。确保控制端 AVD 已解锁、使用英文或简体中文、竖屏、没有其他弹窗。第一次建议只核对表单，`--apk` 会在专用模拟器以 `install -r -g` 安装本项目 APK，保留应用数据并授予已声明的运行时权限。

```sh
python3 -B tools/udp-lab/android/driver.py --serial emulator-5554 --avd AScrcpyLab \
  --apk app/build/outputs/apk/debug/app-debug.apk --quality clear \
  --host 10.0.2.2 --port 15555 --prepare-only --out /tmp/ascrcpy-lab-preflight
```

每次运行会停止并重启专用模拟器内的 AScrcpy，设置画质、启用 UDP、输入 TCP ADB 地址，并核对表单值。支持 `clear`、`smooth`、`data_saver`、`original`。如本地 UI 的可访问性标签、语言或显示比例导致无法定位，驱动会报错退出。不要在其他实例上绕过校验。新一次启动前先正常结束上次投屏，以释放网关会话。

实际采集需先准备独立、已授权的被控 Android 环境及配套网关。默认连接 Mac 本机代理的 TCP 15555 和 UDP 41690，模拟器通过 10.0.2.2 访问。每轮使用新代理进程，避免复用上轮 UDP 客户端端口。首次目标 ADB 授权需由设备所有者确认。不能与现有生产网关会话并发。

```sh
python3 -B tools/udp-lab/android/driver.py --serial emulator-5554 \
  --quality smooth --seconds 60 --timeout 60 --out /tmp/ascrcpy-lab-smooth-01
```

- `--out` 必须是新目录。驱动只采集该进程的 `UdpGateway`，过滤当前启动时间之前的统计，仅写入白名单内的结构化数值、布尔和空值。
- `phone.jsonl` 保留逐秒统计，首个 `live=true` 且 `submittedBuffers>0` 的样本触发 `ready.json`，随后继续采集 `--seconds` 秒。可在此期间运行 [回显测量](../latency/README.md)。这只能证明已提交渲染缓冲，不能证明实际屏幕点亮。
- `summary.json` 给出状态、样本数、请求档位、会话号以及从点击连接命令返回后到观察到首个有效采样的毫秒数。该时间含探针、连接和采样等待，不能作为点击回显时延。准备模式只写 `prepared` 状态。
- 回显采集结束仍保留连接。成功采集 `captured` 只表示采样完成，卡顿仍需分析逐秒记录。启动超时、关键帧恢复失败、会话切换、日志中断等均返回非零退出码。

## 离线检查

```sh
cd tools/udp-lab/android
python3 -B -m unittest -v
```

单测使用模拟 UI 层级和日志，不启动设备。真实 UI 可访问性、目标授权、UDP 通路和画面需在专用 AVD 中另验。
