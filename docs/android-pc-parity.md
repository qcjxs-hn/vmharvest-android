# Android 与 PC 的功能对齐（2026-12-15）

对照的是本机两个仓库的当前源码，而非 README 的旧描述。没有按代码行数估算功能完成度。

## 差多少

桌面引擎注册了 **38 个 JSON 动作**。本轮开始时 Android 注册其中 **28 个**；新增 8 个后，Android 注册 **36 个共用动作**。剩下两个依赖 PC 的通道：`window_control` 使用 Windows 窗口，`qr_capture` 使用 PC worker 的扫码登录回传。当前手机网关没有对应的扫码登录通道，不能把截了一张图冒充完成扫码交付。

动作数只表示协议入口覆盖，不表示所有游戏、所有参数组合都已经实机验收。

| 能力 | 本轮之前 | 本轮结果 |
| --- | --- | --- |
| 心跳、领单、会话与取消 | 已有 | 保留；网关交付测试覆盖 |
| 上传重试、中断恢复、清理确认 | 已有 | 保留；回归通过 |
| 脚本、模型、软件更新 | 已有 | Python 源文件加入下载、摘要及包身份校验 |
| `input_by_ocr`、`scan_tap`、`wait_code` | 执行入口缺失 | 补齐；验证码使用手机网关的 challenge/code/close 协议 |
| `select_slot`、`screen_query`、`icon_property` | 缺失 | 补齐；图色查询含 RGB/HSV、多点、模板、OCR、点阵、取色、均色 |
| `frame_export`、`assess_action` | 缺失 | 补齐 BMP/GIF 流式导出、操作前后样本判定、未知/失败路由和样本留存 |
| `speed` | 未接入执行器 | slow/normal/fast/turbo；保留单步显式覆盖 |
| 任务字段 | 未完整接入 | `base_info`、字段默认值、`{{field}}`、流程项 dynamic、嵌套 options |
| 默认流程 | 仅 full | 显式 `flow` 优先，再选 full；不会任取一个草稿 |
| OCR 分数及坐标 | 分数丢失、部分模式未统一坐标 | 远程及内置分数保留；统一脚本参考分辨率，支持局部观察 |
| 输入与等待正确性 | value 覆盖未用于执行；输入失败可能放行；等待未重拍 | 使用实际 value；未接收输入即失败；每轮重新观察 |
| Python 流程 | 拒绝 python_flows | 独立 CPython 3.12 运行时 APK、本机运行、独立 UID、限时终止 |
| 本地视觉大模型 | 缺失 | Android llama.cpp + Qwen3-VL；离线图片分析、Python 调用、可选异常分析 |
| Windows 多窗口、HID、MultiMouse | 不适用 | 使用 Android 原有 shell/sendevent/uinput 通道 |

PC 的学习数据库、Studio 弹窗收件箱及 Windows 专用 Python/DLL 辅助模块没有直接复制到 Android。本轮大模型提供本机分析并保存结果，不自动执行模型提出的操作，不等同于迁移完整的 PC 自学习闭环。

## APK 与组件

主程序和 Python 运行时是两个应用，签名必须相同。Python 运行时不声明网络和 root 权限，不与 Agent 共用 UID；附加 seccomp 过滤在运行时进程全部线程中禁止 INET socket 创建及执行其它程序。手机系统若无法安装过滤器，Python 任务失败，不降级为无保护执行。

Python APK 仅包含 CPython 标准库与采集 API。没有打包 NumPy、Pillow、OpenCV 或 Windows 专用库；需要这些第三方库的脚本不能假定原样运行。常用图像采集、OCR、检测通过 `ctx` 调用主程序能力。

模型权重 **不进入任何 APK**。目前使用：

- `Qwen3VL-2B-Instruct-Q4_K_M.gguf`：1,107,409,952 字节。
- `mmproj-Qwen3VL-2B-Instruct-Q8_0.gguf`：445,053,216 字节。
- 合计约 **1.45 GiB**，安装后会额外占用手机存储。

导入入口为主界面的 **本地运行组件 → 导入模型文件**。分别选主模型、以 mmproj 开头的投影文件。也可用下方安装工具。

模型至少需要 3200 MiB 可用内存，单进程同一时间只接受一项推理；加载上限 45 秒、请求上限 60 秒，并可取消。异常分析默认关闭，可在本地运行组件中开启。分析保存在任务私有图片目录的 `local-analysis.json`，不会成为业务截图。

## 构建和安装

正式应用继续要求 Android 11 / API 30。连接的测试机为 Android 10 / API 29，因此设备验证使用独立的 `.qa` 包和测试用 minSdk 覆盖，未替换生产应用，也未执行真实游戏订单。x86_64 经过构建验证，未在 x86_64 设备上推理。

先准备 llama.cpp **b13171** 源码，解压至 `build/llama-source/llama.cpp-b13171`：

```powershell
python probe/build_local_ai.py --abi arm64-v8a
python probe/build_local_ai.py --abi x86_64
.\gradlew.bat -PpythonRuntime '-PtargetAbi=arm64-v8a' :app:assembleDebug :python-runtime:assembleDebug
```

仅构建主程序时不需要 Chaquopy 插件。`-PpythonRuntime` 启用可选的独立运行时工程。更换架构后重新构建并分别保留产物，不把两个架构混进一个交付包。交付前检查：

```powershell
python probe/check_apk_size.py app/build/outputs/apk/debug/app-debug.apk python-runtime/build/outputs/apk/debug/python-runtime-debug.apk
python probe/install_offline_models.py --serial <设备序列号> --models E:/deepseek/vmharvest-models
```

APK 校验采用 **100,000,000 字节**硬上限，同时拒绝 APK 内出现 GGUF。模型安装工具只复制权重，不安装 APK 或启动采集服务。保存好对应模型许可。

构建参考：[Chaquopy 文档](https://chaquo.com/chaquopy/doc/current/android.html)、[llama.cpp Android 构建](https://github.com/ggml-org/llama.cpp/blob/master/docs/android.md)。

## Python 流程

沿用桌面端 `python-v1` 发布形状：

```json
{
  "game": {"key": "demo", "package": "org.example.game", "dispatcher_game_id": 9004},
  "flow": "full",
  "flows": {"full": {"label": "采集", "blocks": []}},
  "python_flows": {"full": {"runtime": "python-v1", "path": "python_flows/full.py"}}
}
```

发布清单必须包含 flow.json 和源码的 SHA-256。加载任务时再次校验当前游戏身份、主文件摘要、源码路径、源码摘要、UTF-8 及 64 KiB 上限。

```python
def run(ctx):
    ctx.check("角色", timeout=5)
    ctx.tap("角色")
    ctx.wait(0.5)
    ctx.shot("01_role_info.png")
    ctx.log(ctx.local_ai("描述当前页面的弹窗和可见按钮"))
```

提供 `log/wait/screenshot/ocr/visible/check/tap/press/input_text/swipe/shot/detect/detect_one/local_ai`。`run(ctx)`、`main()`、入口守卫和异步 run 均可执行。`ctx.output_dir` 中的平级 PNG 也会在结束时交回 Agent 校验登记。任务最长十分钟；取消、超时或宿主断开会结束独立运行进程。

## 验证与限制

- 新增引擎检查 28 项；原有脚本规范检查 102 项；OCR 设置、分数、降级及任务隔离检查通过。
- 9004 网关 11 个场景、9001/9005 各一个场景通过，含验证码、取消、恢复、上传重试、结果字段及拼图。
- 设备验证通过 Python 执行、跨 UID 私有文件隔离、网络拒绝、死循环超时。
- 设备图色/图标/操作结果判定通过；导出的 BMP、双帧 GIF 已在主机使用 Pillow 解码核对颜色。
- 本地 Qwen3-VL 将测试图识别为 “A red circle.”；该次日志显示推理约 8.3 秒。这不是整条游戏流程耗时或所有设备的速度保证。
- 未执行任何真实账号的完整采集订单；Android 11+ 的完整订单及 x86_64 实机验证仍需对应设备和任务。
- 现有 root `input text` 通道仍只支持 ASCII；没有悄悄安装或切换系统输入法。
- 图色和导出有像素数、模板计算量、消息大小及时间上限；超限明确失败。

动作入口覆盖检查为 `probe/check_feature_parity.py`。它不代替真实图像、真实输入或订单端到端验证。
