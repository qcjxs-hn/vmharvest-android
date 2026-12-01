# 给两个协作会话的对接说明

本文件面向：

* **PyQt 配置应用**（负责编辑脚本、发布）
* **采集引擎**（负责解析并执行脚本）

协议正文见 [`script-sync-protocol.md`](./script-sync-protocol.md)。本文件只讲**你要做什么**。

---

## 一、PyQt 配置应用：怎么发布

### 发布目录

```
{静态根}/
└── releases/
    ├── latest.json          ← 原子替换，app 只认这个
    └── 2026.11.16.2/
        └── flow.json        ← 你编辑出来的脚本
```

任意静态服务器都行（Flask / Nginx / `python -m http.server`）。

### `latest.json` 生成规则

```python
import hashlib, json, os, pathlib

def publish(root: pathlib.Path, version: str, flow_text: str,
            game_key: str = "mhxzx", notes: str = "", min_app_version: int = 1):
    rel = root / "releases"
    work = rel / version
    work.mkdir(parents=True, exist_ok=True)
    flow = work / "flow.json"
    flow.write_text(flow_text, encoding="utf-8")

    data = flow.read_bytes()
    latest = {
        "schema": 1,
        "version": version,
        "game_key": game_key,
        "min_app_version": min_app_version,
        "notes": notes,
        "published_at": __import__("datetime").datetime.now().astimezone().isoformat(),
        "files": [{
            "path": "flow.json",
            "size": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
            "required": True,
        }],
    }
    # 必须原子写：app 可能正好在读
    tmp = rel / "latest.json.tmp"
    tmp.write_text(json.dumps(latest, ensure_ascii=False, indent=2), encoding="utf-8")
    os.replace(tmp, rel / "latest.json")
```

### 必须遵守

| 规则 | 原因 |
| --- | --- |
| `latest.json` **原子替换** | app 可能恰好读到半个文件 |
| `sha256` 用小写十六进制 | app 用严格正则校验 |
| 版本号符合 `[A-Za-z0-9][A-Za-z0-9._-]{0,63}` | 同时是目录名 |
| `game_key` 必须等于 `flow.json` 的 `game.key` | 否则 app 拒绝，报 `game_mismatch` |
| 旧版本目录**别删** | app 回滚、排查都要用 |

### 拖拽排序 / 键位映射 → 最终产物

配置端编辑的就是 `flow.json` 的这几个段，**结构不要改**：

```
blocks        积木：{ "open_bag": { "label": "背包", "file": "02_inventory.png",
                                      "use": "open_menu", "steps": [...], ... } }
flows         流程：{ "full": { "label": "...", "blocks": ["@core", "open_welfare"] } }
fragments     片段：{ "core": ["open_bag", "back_to_main", ...] }
keymap        键位：{ "bag_entry": [668, 474], ... }
advance       推进序列（OCR 匹配）
dismiss       遮罩弹窗
login         登录
account       账号切换
game          游戏元信息（key/name/package/activity/width/height）
```

拖拽只改 `flows[x].blocks` 的顺序；键位表格只改 `keymap`。**引擎完全按这份结构解析**，所以配置端不需要关心 Android 侧。

---

## 二、采集引擎：怎么读脚本

**唯一入口**：`ScriptStore.current()`（见 `app/src/main/java/com/vmharvest/agent/ScriptStore.kt`）

```kotlin
// 拿原文
val text: String? = scriptStore.current()
// 或直接拿解析好的 JSON
val json: JSONObject? = scriptStore.currentJson()
val keymap  = json?.optJSONObject("keymap")
val blocks  = json?.optJSONObject("blocks")
val flows   = json?.optJSONObject("flows")
val flowName = "full"
val ordered = flows?.optJSONObject(flowName)?.optJSONArray("blocks")
```

### 不要做的事

* ❌ 不要自己去读 `scripts/` 目录或拼路径——脚本可能在任意时刻被原子替换
* ❌ 不要在任务执行中读两次（第一次读到的版本和第二次可能不同）：**一次任务开头读一次，全程用同一份**
* ❌ 不要假设目录里有 `latest.json`——那在服务器上，不在手机上

### 执行节奏

心跳的 `stage` 要如实报，调度器靠它判断状态：

```
launching  → 启动游戏
login      → 登录
capturing  → 逐分类截图
processing → 生成结果
cleanup    → 退出清理
```

每个阶段之间调一次 `heartbeat(stage, task_id)`。**这一步不能省**：任务一旦进入 `cleanup`，调度器就拒绝 manifest（实测会返回 409 `result_not_finished` / 结果被拒）。

---

## 三、当前状态（2026-11-18）

| 项 | 状态 | 说明 |
| --- | --- | --- |
| 协议 | ✅ 定稿 v1.1 | 含 `ocr` 段（见 §5.1） |
| app 接收端 | ✅ 已实现并实测 | 支持**按游戏分目录**的发布布局（`releases/{game_key}/latest.json`） |
| 落盘/原子替换 | ✅ | 失败自动回滚旧版本；staging 与正式目录同级（同级 rename 才原子） |
| 无人值守 | ✅ | 前台服务 + 开机自启，实测重启后自动开工 |
| 自动检查 | ✅ | 启动后 30s，之后每 30 分钟；任务中跳过 |
| **OCR 模式开关** | ✅ 已实测双向切换 | `builtin` ⇄ `remote`（另有 `auto`），只靠推送 |
| **PyQt 配置应用** | ✅ 已存在（`vmharvest-studio`） | 发布服务跑在 19010 |
| **采集引擎** | 🟡 已移植到 Kotlin，待实机跑通 | 见 §五 |
| 任务结果契约 | ✅ 已摸清 | `mobile/mhxzx.py::normalize_result`，见下 |

### 按游戏分目录的发布布局（现在的实际布局）

`releases/latest.json` 只代表**最后发布的那一版**（哪个游戏都可能），
所以 app 不再用它，改成读 `releases/{game_key}/latest.json`：

```
releases/
├── mhxzx/latest.json
├── mhxzx/2026.11.18.1/flow.json
├── fengyan/latest.json
└── fengyan/2026.11.18.5/flow.json
```

`UpdateClient.fileUrl()` 也跟着按同一布局拼，否则会「读到了 manifest 却下不到文件」（曾经 404 过一次）。

### OCR 模式（v1.1）

配置端在 `flow.json` 顶层写 `ocr` 段，App 拉到后自动切换，**不重装、不点按钮**：

```json
"ocr": { "mode": "builtin", "remote_url": "http://10.0.2.2:8000", "timeout_ms": 30000, "min_score": 0.5 }
```

| mode | App 行为 |
| --- | --- |
| `builtin` | 用 APK 内置 ONNX 模型（完全离线） |
| `remote` | 调 `{remote_url}/ocr/json`；无结果时按 `fallback_to_embedded`（默认 true）回落内置 |
| `auto` | 先试远程，不通/没结果就内置（配置端和 exe 端也认这个值） |
| `off` | 不识别 |

解析入口：`OcrSettings.resolve(scriptJson, localConfig)`，优先级**推送 > 本地 > 默认**。

> 实测日志：`OCR 配置切换：REMOTE → BUILTIN（推送(flow.json ocr)）`

**引擎会话直接用 `OcrEngine.recognize(png)`**，不用关心当前是哪种模式。

### app 与引擎的职责边界

**app 只做调度与传输，不做任何游戏内决策。**

| app 做 | 引擎做 |
| --- | --- |
| 心跳、领单 | 点启动按钮、选角、登录 |
| 截图（root）、上传 | 关弹窗、按脚本推进 |
| 脚本收发、校验 | 12 分类枚举采集 |
| 结果收敛、释放设备 | 判断采到的是不是有效画面 |
| OCR 能力（`OcrEngine`） | 用 OCR 做什么决策 |

这条边界是踩过坑之后划定的：早期 app 自己写了「推进/选角/关弹窗」，结果点到了「取消」按钮。
现在这些全部删除，引擎接手。

**结果上报**：app 目前一律报 `failed`（`engine_not_implemented`），因为没走退出清理，
报 `success` 会被调度器拒（`success_requires_capture_and_cleanup`）。
引擎跑完 12 分类 + 退出清理后才能报 `success`。

### 任务结果契约（引擎交结果时必看）

调度器对 9004（梦幻新诛仙）校验很严，`capture_dispatcher/mobile/mhxzx.py`：

| 要求 | 不合规的报错 |
| --- | --- |
| `timing.finished === true` | `result_not_finished` |
| `game_key === "mhxzx"` | `invalid_result_status` |
| `status` ∈ `success / partial / failed` | `invalid_result_status` |
| `capture_execution_status` ∈ `not_run/completed/incomplete/aborted` | `invalid_capture_execution_status` |
| `capture_outcome` ∈ `success/partial/failed` | `invalid_capture_outcome` |
| `category_results` 的 key ⊆ 任务所选步骤 | `invalid_categories` |
| 各分类 `files` 汇总后必须与 `data.content.images` **完全一致** | `result_images_mismatch` |
| 图片名必须匹配 `[0-9]{2}_[a-z0-9_]+\.png` | `invalid_images` |
| `status=success/partial` 还要求 `device_status=ready`、执行态 `completed`、选中分类全给出且都有图 | `success_requires_capture_and_cleanup` |

12 个分类键：`role_info inventory inlay spirit_box pets yunlu appearance mount companions xianyuan trade welfare`

当前 app 交的是 `failed / probe_only_no_capture_flow`（只截一张图，如实报告没做采集）。
引擎就绪后把 `status` 改成 `success` 或 `partial` 即可。

---

## 四、本地联调用

```powershell
# 静态发布目录（配置端输出到这里）
python -m http.server 19010 --directory E:\deepseek\script-releases --bind 0.0.0.0
# 模拟器里填：http://10.0.2.2:19010
# 真机填：    http://<本机内网IP>:19010
```

app 会自动在 base 后补 `/releases`，所以填到端口就行。

---

## 五、采集引擎（Kotlin 移植，2026-11-18）

引擎在 `app/src/main/java/com/vmharvest/agent/engine/`，逐文件对照 `vmharvest/vmharvest/` 移植：

| Kotlin | 对应 Python | 说明 |
| --- | --- | --- |
| `Model.kt` | `rules.py::Match/Step/GameSpec` | 字段默认值一律对齐 dataclass |
| `Script.kt` | `blocks.py::_expand_one` + `flows.py` | 展开顺序：`use` → `steps` → `requires` 检查 → 积木级 `file` 截图 |
| `Session.kt` | `runner.py::Session` | 观察/定位/点击/按键 |
| `StepRunner.kt` | `runner.py::_run_step` | 全部 action |
| `CaptureEngine.kt` | `engine.py::_advance_into_game` | 用脚本 `advance` 推进到主界面 |
| `DeviceChannel.kt` | `channels.py`（root 分支） | 参考坐标 → 实际分辨率换算 |

### 移植时踩到的三个语义坑（都已修）

1. **积木级 `file` 不产图**：脚本把"截哪张图"写在积木的 `file` 上，`steps` 里没有 `shot`。
   只展开 `steps` 会一张图都不出，`status` 永远 `no_shots`。
2. **`match.by="press"` 被当成坐标点击**：桌面端按 Esc 开/关菜单就是 `press`，
   手机端必须发 keyevent（Esc=111），以前返回 `null` 直接报"未找到"。
3. **`scroll_shots` 用 PNG 字节数判"到底"**：列表页字节数几乎不变，第一轮就误判到底。
   改成用"识别文字 + 位置"的指纹，连续 `same` 次相同才算到底。

另外补上了 `swipe_to`（原先是"未实现的动作"），以及 `locate` 的 `timeout` / `retries` / 关弹窗重试。

### 已知限制

* 手机端只支持 `match.by ∈ {ocr, coords, key, press}`，`id`（无障碍 resource-id）恒为找不到。
* `input` 只支持 ASCII（`input text` 的限制），中文输入没有场景。
* 游戏包名必须是 Android 包名；桌面端脚本（如 `fy.exe`）会在引擎入口直接报
  `script_not_for_android:<package>`，不会拿假包名去 monkey。
* 默认流程只认 `full`；没有 `full` 时报 `flow_empty`，**不会**随便挑 `flow` / `flow_2`
  这种草稿流程去跑。
* 结果里的 `logout_completed` / `credentials_cleared` 仍是 `false`（还没做退出清理），
  所以 9004 现阶段最多只能报 `partial`，报 `success` 会被调度器拒收。

## 采集 App 自身更新

原应用 `com.vmharvest.agent` 从 0.3.0（versionCode 3）起支持软件更新。首次用原应用签名覆盖安装后，回到主界面会自动检查。也可点击「检查软件更新」。有新版时，点击版本按钮下载，然后按 Android 系统提示确认覆盖安装。采集、回传或清理尚在进行时，界面会提示稍后重试。

「软件版本服务」指向版本服务器根地址，Android 模拟器默认使用 `http://10.0.2.2:19011`。发布端使用 `android` 组件，APK 使用相同包名与签名证书、递增的 versionCode，清单版本须与 APK 的 versionName 一致。软件清单使用发布机的软件 Ed25519 密钥签名。
