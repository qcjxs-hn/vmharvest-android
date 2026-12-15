# vmharvest-android

手游采集 Agent（Android）。连到 Capture-Dispatcher 的手游网关领单，
按 studio 下发的脚本在游戏里采集截图与界面文本，上传结果。

**职责边界**：本应用只做**调度、传输与执行**，不做任何游戏内决策。
点哪个按钮、关哪个弹窗、按什么顺序推进，全部来自脚本。

- 脚本编辑与发布：[vmharvest-studio](https://github.com/qcjxs-hn/vmharvest-studio)（PyQt）
- 桌面端采集器：[vmharvest-agent-pc](https://github.com/qcjxs-hn/vmharvest-agent-pc)
- 调度与结果校验：[Capture-Dispatcher](https://github.com/0x59014/Capture-Dispatcher) 的手游网关 `/internal/mobile`

---

## 0.6.0：PC 共同能力对齐

新增 8 个共用动作、任务字段和速度设置，以及独立 Python 运行时和 Android 本地视觉大模型。主 APK 不包含大模型权重，按架构检查 100 MB 上限。差异、构建、安装及验证范围见 [Android 与 PC 功能对齐](docs/android-pc-parity.md)。

## 功能

| 能力 | 实现 |
| --- | --- |
| 截图 | root `screencap`（无障碍截图在软件渲染的模拟器上不可用） |
| 输入注入 | 四通道可切换：`shell` / `sendevent` / `uinput` / `auto`，失败自动降级 |
| OCR | 内置 RapidOCR 系 ONNX 模型（PP-OCRv6 det/rec + cls），也支持远程 |
| 脚本引擎 | 从 Python 版 `vmharvest` 移植到 Kotlin，见 `engine/` |
| 无人值守 | 前台服务 + 开机自启 + 脚本热更 + 软件自更新 |
| 结果上传 | 调度器确认后释放设备 |

## 环境要求

- **Android 11+**（`minSdk 30`），需 **root**
- 真机 `arm64-v8a` 或模拟器 `x86_64`（已收敛到这两个 ABI）

## 构建

工具链：JDK 17+、Android SDK（platform 35、build-tools 35）、NDK `27.2.12479018`、CMake 3.22.1。

```powershell
$env:JAVA_HOME  = 'E:\android\jdk\jdk-21.0.13+9'
$env:ANDROID_HOME = 'E:\android\sdk'
.\gradlew.bat assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

> `local.properties` 不进仓库，需要本机写好自己的 SDK 路径。
> 依赖走的是 `settings.gradle.kts` 里声明的国内镜像，因此开了
> `FAIL_ON_PROJECT_REPOS`，不要在全局 init.d 里再配镜像。

## 使用

1. 安装 APK，授予 root
2. 在界面「连接配置」里填设备 ID、token、调度器地址（模拟器用 `http://10.0.2.2:19000/internal/mobile`）
3. 点「启动服务」进入常驻待命
4. 调度器派单后自动领单执行

脚本由 studio 发布到静态服务器，app 自动拉取并原子替换（失败回滚旧版本）。

## 输入通道

脚本用 `input.android.mode` 选择，值域 `auto` / `shell` / `sendevent` / `uinput`。

| 通道 | 原理 | 备注 |
| --- | --- | --- |
| `shell` | `su -c input tap x y` | 永远可用，每次起进程 100~300ms |
| `sendevent` | 直接写真实触摸设备 `/dev/input/eventN` | 快；按 `getevent -pl` 的能力探测设备，不靠名字猜 |
| `uinput` | 建虚拟触摸设备 | 最快；见下节 |
| `auto` | 依次试 uinput → sendevent → shell | 默认 |

运行期连续失败 3 次会**单向**降级到 `shell`，不会来回跳。

### 关于 uinput

`/dev/uinput` 通常不可被 app 直接打开，本项目的做法是：

1. root 执行一次 `chmod 666 /dev/uinput`
2. app 在**自己的进程内**通过 JNI（`libuinput_touch.so`）建设备、写事件、销毁

之所以要 JNI：app 进程的 gid 不在该节点的所有权组里，且 Java 层拿不到 ioctl
（`libcore.io.Libcore.os` 实际是 `BlockGuardOs`，无 `ioctl` 方法，已实测确认）。
原生层不假设自己有权，open 失败会把 errno 原样报出来并降级。

## OCR

`flow.json` 顶层 `ocr` 段控制，优先级 **推送 > 本地 > 默认**：

```json
"ocr": { "mode": "builtin", "remote_url": "http://10.0.2.2:8000", "timeout_ms": 30000, "min_score": 0.5 }
```

| mode | 行为 |
| --- | --- |
| `builtin` | 用 APK 内置 ONNX 模型，完全离线 |
| `remote` | 调远程服务，无结果时回落内置 |
| `auto` | 先远程，不通/无结果走内置 |
| `off` | 不识别 |

内置模型在 `app/src/main/assets/ocr/`（约 30MB）。

## 项目结构

```
app/src/main/java/com/vmharvest/agent/
├── MainActivity.kt / Ui.kt        单页界面
├── AgentService.kt                常驻前台服务：领单、心跳、上传
├── DispatcherClient.kt            手游网关协议
├── RootShell.kt                   root 通道
├── OcrEngine.kt / EmbeddedOcr.kt  OCR（远程 / 内置）
├── ScriptStore.kt / ScriptLibrary.kt  脚本落盘与选择
└── engine/                        采集引擎（自 Python 版移植）
    ├── Script.kt / Model.kt       解析与数据模型
    ├── StepRunner.kt / Session.kt 动作执行
    ├── FailureGuard.kt            突发失败兜底
    ├── InputChannel*.kt           四通道输入注入
    └── CaptureEngine.kt           任务编排
app/src/main/cpp/uinput_touch.c    uinput 原生层
app/src/debug/                     仅 debug 的输入通道自检入口
probe/                             离线校验器与真机探测脚本
docs/                              协议与对接文档
```

## 测试

离线脚本规范自检（不需要设备）：

```powershell
.\gradlew.bat assembleDebug
powershell -ExecutionPolicy Bypass -File probe\run-spec-check.ps1
```

期望输出 `通过 102 项，失败 0 项`。覆盖脚本解析、失败规则、积木展开、
`input.mode` 选路等不依赖设备的部分。

真机输入通道自检（debug 包）：

```powershell
adb shell am broadcast -a com.vmharvest.agent.DEBUG_INPUT_PROBE `
    -n com.vmharvest.agent/.DebugInputProbe --es mode uinput --ei x 360 --ei y 640
adb logcat -s vmharvest-probe
```

## 文档

- [docs/handoff.md](docs/handoff.md) — 与 studio / 引擎的对接说明、结果契约
- [docs/script-sync-protocol.md](docs/script-sync-protocol.md) — 脚本同步协议

## 已知限制

- **端到端整轮采集尚未验通**：引擎能跑到主界面，但还没有完整跑完 12 分类 + 退出清理，
  因此结果最多报 `partial`，报 `success` 会被调度器拒收
- `match.by` 只支持 `ocr` / `coords` / `key` / `press`，`id`（无障碍 resource-id）恒找不到
- `input text` 仅支持 ASCII
- 显式 `flow` 优先，否则选择 `full`；不会自动执行第一个草稿流程
- release 包目前**未签名**
