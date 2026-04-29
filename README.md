# Harmony / OpenHarmony H.264 Mirror Demo for Windows

这是一个 Harmony/OpenHarmony 投屏启动器，当前包含五条链路：

- `run_standalone.bat`：基于 DevEco Testing Hypium 插件 jar 的独立 Java 窗口版。
- `hypium-ui`：DevEco Testing Hypium 视频流模式，Python 窗口显示并支持鼠标点击/拖动。
- `hypium`：DevEco Testing Hypium 视频流模式，走 gRPC + H.264。
- `socket`：自定义设备端 socket agent 模式。
- `screenrecord`：旧系统可能支持的 `screenrecord` 备用模式。

PC 端通过 `hdc` 管理设备、做端口转发。`hypium` / `socket` 使用 `ffplay` 播放 H.264，`hypium-ui` 使用 `ffmpeg` 解码后由 Python UI 渲染并捕获鼠标事件。
独立 Java 版直接复用 `DevecoTesting-Hypium/lib/hosScrcpy-1.0.15-beta.jar` 的 `HosRemoteDevice`、设备端 so 和 UI 输入通道，不依赖 PyCharm 插件运行环境。

---

## 1. 工具解析

脚本会优先使用项目根目录中的工具：

```text
hdc.exe
ffmpeg.exe
ffplay.exe
```

如果项目根目录没有对应文件，才会回退到系统 `PATH`。

独立 Java 版固定使用 Android Studio 自带 JBR：

```text
E:\Program Files\Android\Android Studio\jbr\bin\java.exe
```

---

## 2. Socket 模式

默认运行：

```bat
run.bat
```

等价于：

```bat
python mirror_h264.py --mode socket
```

默认流程：

```text
Windows Python
  resolve hdc / ffplay
  hdc list targets
  hdc fport tcp:27183 localabstract:mirror
  connect 127.0.0.1:27183
  socket H.264 bytes -> ffplay stdin
```

如果已有设备端服务正在监听 `localabstract:mirror`，直接运行即可。

如果你已经有设备端 agent 文件：

```bat
python mirror_h264.py --mode socket --agent path\to\mirror_service
```

脚本会执行：

```text
hdc file send mirror_service /data/local/tmp/mirror_service
hdc shell chmod +x /data/local/tmp/mirror_service
hdc shell /data/local/tmp/mirror_service >/dev/null 2>&1 &
hdc fport tcp:27183 localabstract:mirror
```

常用参数：

```bat
python mirror_h264.py --mode socket --port 27183
python mirror_h264.py --mode socket --device-socket localabstract:mirror
python mirror_h264.py --mode socket --skip-forward
```

如果出现：

```text
Socket stream ended after 0 bytes
```

含义是 PC 已连到本地转发端口，但设备端 `localabstract:mirror` 服务没有发送任何 H.264 数据就关闭了。常见原因：

- 没有启动设备端 mirror agent。
- agent 没有监听 `localabstract:mirror`。
- agent 启动后立即崩溃或退出。

可用下面命令检查：

```bat
hdc shell "ps -ef | grep -i mirror"
hdc shell "cat /proc/net/unix | grep mirror"
```

---

## 3. Legacy screenrecord 模式

部分系统提供 `screenrecord`，可以继续使用旧链路：

```bat
python mirror_h264.py --mode screenrecord
```

当前设备如果返回：

```text
/bin/sh: screenrecord: inaccessible or not found
```

说明旧链路不可用，应使用 socket agent 方案。

---

## 4. 备用录制脚本

如果设备支持录制到文件，可以运行：

```bat
fallback_record_then_play.bat
```

它会使用项目根目录下的 `hdc.exe` 和 `ffplay.exe`，录制 10 秒后拉回本地播放。

---

## 5. 后续设备端 agent 要求

设备端服务需要完成：

- 采集屏幕。
- 硬编 H.264。
- 输出 Annex-B 格式 NALU：`00 00 00 01` 起始码。
- 监听 `localabstract:mirror`。
- 禁 B 帧，低 GOP，低延迟编码。

PC 端只关心 socket 中连续到达的 H.264 bytes，因此设备端 agent 可以独立迭代。

---

## 6. DevEco Testing Hypium 视频流模式

Hypium 视频流模式使用 DevEco Testing Hypium 的设备端扩展：

```text
Windows Python
  resolve hdc / ffplay
  hdc list targets
  hdc shell "uitest start-daemon singleness --extension-name libscreen_casting.z.so ..."
  hdc fport tcp:27184 localabstract:scrcpy_grpc_socket
  gRPC /ScrcpyService/onStart
  ReplyMessage.payload["data"].valBytes -> ffplay stdin
```

如果设备上已经有 DevEco Testing 推送过的扩展：

```bat
python mirror_h264.py --mode hypium
```

如果你有本地扩展文件，可以先推送：

```bat
python mirror_h264.py --mode hypium --hypium-extension path\to\libscreen_casting.z.so
```

常用参数：

```bat
python mirror_h264.py --mode hypium --port 27184
python mirror_h264.py --mode hypium --hypium-frame-rate 60
python mirror_h264.py --mode hypium --hypium-bit-rate 12000000
```

### 坐标输入

当前 `ffplay` 只负责显示，不会把鼠标事件回传给 Python。因此本项目先提供坐标注入：

```bat
python mirror_h264.py --mode hypium --tap 100 200
python mirror_h264.py --mode hypium --swipe 100 800 100 200 --swipe-velocity 800
```

默认情况下，`--tap` / `--swipe` 执行后直接退出。如果需要输入后继续投屏：

```bat
python mirror_h264.py --mode hypium --tap 100 200 --hypium-stream-after-input
```

### 鼠标交互 UI

如果需要在投屏窗口里直接点击或拖动，使用 `hypium-ui`：

```bat
python mirror_h264.py --mode hypium-ui
```

这个模式会：

```text
Hypium gRPC H.264 stream -> ffmpeg stdin
ffmpeg PPM frames -> Python tkinter window
mouse click / drag -> uitest uiInput click / swipe
```

坐标映射默认按 `decoded video size * --hypium-scale` 得到设备坐标。例如 Hypium 使用 `--hypium-scale 2` 时，窗口中 `(100, 200)` 会映射到设备 `(200, 400)`：

```bat
python mirror_h264.py --mode hypium-ui --hypium-scale 2
```

如果默认映射不符合设备实际分辨率，可以显式指定设备坐标尺寸：

```bat
python mirror_h264.py --mode hypium-ui --ui-device-size 1080 2400
```

说明：

- 单击窗口会发送 `uitest uiInput click x y`。
- 按下后拖动再松开会发送 `uitest uiInput swipe from_x from_y to_x to_y velocity`。
- 这是手动 UI 控制，不做脚本自动化。

---

## 7. 独立 Java 版

独立 Java 版复用了 Hypium 插件里的 `HosRemoteDevice`，不需要打开 PyCharm：

```bat
run_standalone.bat
```

默认设备 SN 是当前测试机：

```text
3UJ0225318015545
```

指定设备或参数：

```bat
run_standalone.bat --sn 3UJ0225318015545
run_standalone.bat --sn 3UJ0225318015545 --scale 1 --max-width 520
run_standalone.bat --sn 3UJ0225318015545 --device-width 1080 --device-height 2400
```

重新编译：

```bat
compile_standalone.bat
```

实现入口：

```text
standalone/HypiumStandalone.java
```

这个模式会：

```text
HosRemoteDevice.startCaptureScreen()
  自动推送 agent.so / libscreen_casting.z.so
  自动创建 scrcpy_grpc_socket / uitest_socket 转发
  H.264 -> JavaCV FFmpegFrameGrabber -> Swing 窗口
  鼠标按下/拖动/松开 -> HosRemoteDevice.onTouchDown/onTouchMove/onTouchUp
```

启动和退出时会清理旧的 `uitest start-daemon singleness` 以及 `scrcpy_grpc_socket` / `uitest_socket` 转发，避免重复运行后没有画面。
