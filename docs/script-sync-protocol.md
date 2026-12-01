# 脚本下发协议 v1（vmharvest app ⇄ 配置端）

本文件是**三方约定的唯一依据**：

| 谁 | 做什么 |
| --- | --- |
| **配置端（PyQt）** | 编辑脚本 → 打包成发布包 → 放到 `/releases/` |
| **App（Android）** | 定时拉 `latest.json` → 比对版本 → 下载 → 校验 → 原子替换 → 上报 |
| **采集引擎** | 只负责**读**已经落盘的脚本并执行，不关心它是怎么来的 |

改动本协议需同时知会三方。

---

## 1. 目录布局（服务器侧）

配置端把文件放到一个静态目录下，任意 HTTP 服务器都能用（Flask / Nginx / `python -m http.server`）：

```
/releases/
├── latest.json                 ← 唯一入口，app 只认这一个
└── <version>/
    ├── flow.json               ← 脚本本体（vmharvest schema 2）
    └── ...                     ← 其它资源（可选，见 §5）
```

- `latest.json` 必须是**原子替换**（写临时文件再 `os.replace`），否则 app 可能读到半个文件。
- 旧版本目录**不要删**：app 回滚、以及排查问题都要用。
- 版本号即目录名。

---

## 2. `latest.json`

```json
{
  "schema": 1,
  "version": "2026.11.16.1",
  "game_key": "mhxzx",
  "min_app_version": 1,
  "notes": "背包入口坐标右移 4px",
  "published_at": "2026-11-16T16:50:00+08:00",
  "files": [
    {
      "path": "flow.json",
      "size": 10542,
      "sha256": "9d768d9bde570bab6b9d54e057aa502bc4d5171bf757f802e51e86201a210f25",
      "required": true
    }
  ]
}
```

### 字段

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `schema` | int | ✅ | 固定 `1`。app 见到不认识的 schema 就**忽略本次更新**，不报错 |
| `version` | string | ✅ | `[A-Za-z0-9][A-Za-z0-9._-]{0,63}`，同时也是目录名 |
| `game_key` | string | ✅ | 与 `flow.json` 里 `game.key` 必须一致，否则 app 拒绝 |
| `min_app_version` | int | ⬜ | app 的 `versionCode` 低于它就跳过（用于脚本依赖新引擎能力的场景） |
| `notes` | string | ⬜ | ≤1000 字，展示用 |
| `published_at` | string | ⬜ | ISO8601，展示用 |
| `files` | array | ✅ | 至少一项；每项见下 |

### `files[]`

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `path` | string | ✅ | 相对 `<version>/` 的路径，禁止 `..`、绝对路径、反斜杠 |
| `size` | int | ✅ | 字节数，下载后核对 |
| `sha256` | string | ✅ | 64 位小写十六进制 |
| `required` | bool | ⬜ | 默认 `true`。为 `false` 时下载失败只记日志，不中止整次更新 |

每项下载地址：`{base_url}/releases/{version}/{path}`

---

## 3. App 侧行为（已实现，见 `UpdateClient.kt`）

**触发时机**（每次都是一次轻量 GET，不阻塞心跳）：

1. app 启动后 30s 内第一次检查
2. 之后每 **6 小时**一次
3. 用户点界面上的「检查更新」
4. **空闲时才更新**：`active_task != null` 时跳过本次，直接报 `busy`

**流程**：

```
GET latest.json
  schema 不认 / version 与本地相同 / versionCode < min_app_version  → 结束
  game_key 与本地配置不符                                           → 记日志，结束
下载每个 required 文件到缓存目录
  逐个核对 size 与 sha256，任一不符 → 整次作废，保留旧脚本
全部就绪后才原子替换 scripts/<game_key>/
写本地 last_version + 上报
```

- 任一环节失败：**旧脚本继续有效**，下次重试。绝不出现"替换到一半"的状态。
- `latest.json` 拉不到（断网、404）：静默重试，不打扰用户，不影响采集。

**本地落盘**：

```
{filesDir}/scripts/{game_key}/flow.json
{filesDir}/scripts/{game_key}/.version       ← 当前生效版本号
{filesDir}/scripts/{game_key}/.manifest      ← 本次所有文件的 sha256
```

**采集引擎读脚本的唯一入口**：`ScriptStore.current(gameKey)`，返回已校验的 `flow.json` 文本。引擎**不要**自己去读目录或关心版本。

---

## 4. 上报（可选，建议实现）

app 更新完可上报，方便配置端看到哪台设备是哪个版本：

```
POST {base_url}/report
{"device_id":"mhxzx-phone-01","version":"2026.11.16.1","status":"success","error":null}
```

`status` ∈ `success` | `failed` | `skipped`。服务器可以只记日志，不做强校验。

> 现状：这台调度器的 `/internal/mobile` 更新接口白名单写死了长安幻想（9001）的按键精灵文件，
> 9004 的 APK 走不通，所以脚本下发**不经过调度器**，直接走静态目录。见 `附：为什么不复用调度器发布`。

---

## 5. 脚本内容

`flow.json` 就是 vmharvest 现有的 schema 2，**不新增字段**：

```
schema / game / keymap / advance / dismiss / account / login /
blocks / flows / flow / fragments
```

配置端编辑的就是它，采集引擎解析的也是它。协议层只负责把它送到手机上。

---

## 5.1 运行参数：`ocr` 段（v1.1 新增）

脚本可以携带 OCR 运行参数，**由配置端统一推送，App 无需人工配置**。

> 契约定源：`vmharvest-studio/studio/model.py::OcrSetting`，它与 exe 端
> `vmharvest-agent-pc/ocr.py::OcrSettings.from_flow` 一致。App 按同一份读。

```json
{
  "schema": 2,
  "ocr": {
    "mode": "remote",
    "remote_url": "http://127.0.0.1:8000",
    "timeout_ms": 30000,
    "min_score": 0.5
  },
  "game": { ... },
  "keymap": { ... }
}
```

### 字段

| 字段 | 类型 | 默认 | 说明 |
| --- | --- | --- | --- |
| `mode` | string | `remote` | `builtin` / `remote` / `off` |
| `remote_url` | string | `http://127.0.0.1:8000` | `remote` 模式下必填；`builtin` 时也保留，方便切回 |
| `timeout_ms` | int | `30000` | 单次识别超时，范围 1000–120000 |
| `min_score` | float | `0.5` | 识别置信度下限，低于此值的文字块丢弃 |

### 三种模式

| mode | 行为 | 适用 |
| --- | --- | --- |
| `builtin` | 用 App 内置 ONNX 模型在手机上跑，完全离线 | 无网络/无服务端；占约 30MB 存储 |
| `remote` | 调 `POST {remote_url}/ocr/json` | 设备多、有服务端；不占手机内存 |
| `off` | 不做识别 | 纯截图采集 |

### 生效规则（已实测）

- **推送优先，本地兜底**：脚本有 `ocr` 段就用它，没有才用 App 界面上的本地配置
- 切换**不需要重装 App**，也不需要人操作
- 时机：App 启动时读一次；**每次脚本更新后立刻重新读取**
- 兼容 `{"enabled": true}` 简写：`true` → `builtin`，`false` → `off`
- 兼容早期草案的 `runtime.ocr` 嵌套写法

实测日志（2026-11-17）：

```
OCR=remote（本地配置）
脚本已更新到 2026.11.17.9
OCR 配置切换：REMOTE → BUILTIN（推送(flow.json ocr)）
OCR=builtin（推送(flow.json ocr)）
```

### 内置模型

与远程服务同版本 PP-OCRv6 small：

| 文件 | 大小 |
| --- | --- |
| `PP-OCRv6_det_small.onnx` | 9.5 MB |
| `PP-OCRv6_rec_small.onnx` | 20.3 MB |
| `ch_ppocr_mobile_v2.0_cls_mobile.onnx` | 0.6 MB |

放在 APK 的 `assets/ocr/`，首次使用解压到 `filesDir/ocr/`。
APK 体积因此从约 6MB 增到约 37MB。

---

## 6. 错误码（app 上报用）

| code | 含义 |
| --- | --- |
| `schema_unsupported` | `latest.json` 的 schema 不认识 |
| `game_mismatch` | `game_key` 与本机配置不一致 |
| `app_too_old` | 本机 `versionCode` < `min_app_version` |
| `download_failed` | 文件下载失败 |
| `verify_failed` | size 或 sha256 不符 |
| `busy` | 正在执行任务，本次跳过 |

---

## 附：为什么不复用调度器发布

`capture_dispatcher/mobile/store.py::publish_release` 当前约束：

```python
if game_id != 9001 or not VERSION.fullmatch(version):   # 只允许长安幻想
REQUIRED_RELEASE_FILES = {'Script/cyhx-mobile.mq', 'Plugin/cyhx.lua'}  # 按键精灵文件
RELEASE_FILES: 5 个固定 /sdcard/MobileAnJian/... 路径
```

9004 走 APK，不在白名单内，且改调度器需要动 `store.py` + 控制台表单 + 跑其测试套件。
脚本下发与这条链路无关，独立成静态目录更轻、改动面更小。

**将来若要合流**：只需让配置端额外调用 `POST /devices/{id}/updates/...` 那套接口；app 侧读取逻辑不变。
