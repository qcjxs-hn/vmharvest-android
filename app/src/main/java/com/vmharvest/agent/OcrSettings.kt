package com.vmharvest.agent

import android.util.Log
import org.json.JSONObject

/**
 * OCR 运行参数：**推送优先，本地兜底**。
 *
 * 契约以 `vmharvest-studio` 的 `OcrSetting` 为准（它同时对齐 exe 端
 * `vmharvest-agent-pc/ocr.py::OcrSettings.from_flow`），App 必须按同一份读：
 *
 * ```json
 * "ocr": {
 *   "mode": "remote",                 // builtin | remote | off
 *   "remote_url": "http://127.0.0.1:8000",
 *   "timeout_ms": 30000,
 *   "min_score": 0.5
 * }
 * ```
 *
 * 注意段名是**顶层 `ocr`**，不是 `runtime.ocr`——早期草案写错过，以配置端为准。
 *
 * 来源优先级：
 * 1. 脚本 `flow.json` 的 `ocr` 段（配置端推送）
 * 2. App 本地配置（界面上填的）
 * 3. 内置默认值
 */
data class OcrSettings(
    val mode: Mode,
    val remoteUrl: String,
    val timeoutMs: Int,
    val minScore: Float,
    /** 值是从哪来的，展示和排查用。 */
    val source: String,
    /** 远程无结果时是否回落内置。`auto` 模式本身就会回落。 */
    val fallbackToEmbedded: Boolean = true,
) {
    enum class Mode(val wire: String) {
        /** 软件内置（手机自带模型，完全离线）。 */
        BUILTIN("builtin"),
        /** 调远程 HTTP 服务。 */
        REMOTE("remote"),
        /**
         * 自动：能连上远程就用远程，连不上就退回内置。
         *
         * 配置端（studio `OcrSetting`）和 exe 端都认 `auto`，手机上也必须认——
         * 否则推送来的 `{"mode":"auto"}` 会掉进"不认识就当本地配置"的分支。
         */
        AUTO("auto"),
        /** 不做识别。 */
        OFF("off");

        companion object {
            /** 兼容早期写法 embedded → builtin。 */
            fun of(value: String?): Mode? = when (value?.trim()?.lowercase()) {
                "builtin", "embedded" -> BUILTIN
                "remote" -> REMOTE
                "auto" -> AUTO
                "off" -> OFF
                else -> null
            }
        }
    }

    companion object {
        private const val TAG = "vmharvest-ocr-cfg"

        /**
         * 解析生效的 OCR 设置。
         *
         * @param scriptJson 已校验的脚本；没有就是 null
         * @param local 界面上配的本地值（兜底）
         */
        fun resolve(scriptJson: JSONObject?, local: AppConfig): OcrSettings {
            val localMode = Mode.of(local.ocrMode) ?: Mode.REMOTE
            val localUrl = local.ocrUrl
            val localTimeout = local.ocrTimeoutMs

            // 顶层 ocr 段（配置端契约）；兼容早期草案的 runtime.ocr
            val section = scriptJson?.optJSONObject("ocr")
                ?: scriptJson?.optJSONObject("runtime")?.optJSONObject("ocr")
            if (section == null) {
                return OcrSettings(localMode, localUrl, localTimeout, 0.5f, "本地配置")
            }

            var mode = Mode.of(section.optString("mode")) ?: localMode
            // 兼容配置端的 {"enabled": true} 简写
            if (!section.has("mode") && section.has("enabled")) {
                mode = if (section.optBoolean("enabled")) Mode.BUILTIN else Mode.OFF
            }
            val url = section.optString("remote_url").ifBlank { localUrl }.trimEnd('/')
            val timeout = section.optInt("timeout_ms", 0).takeIf { it > 0 } ?: localTimeout
            val minScore = section.optDouble("min_score", 0.5).toFloat().coerceIn(0f, 1f)

            // remote 却没地址：配置端 validate 会拦，但万一漏了，别让 app 静默失效
            if (mode == Mode.REMOTE && url.isBlank()) {
                Log.w(TAG, "推送要求 remote OCR 但没给 remote_url，回落到内置")
                return OcrSettings(Mode.BUILTIN, url, timeout, minScore, "推送缺 remote_url→内置")
            }
            val fallback = section.optBoolean("fallback_to_embedded", local.ocrFallbackToEmbedded)
            return OcrSettings(mode, url, timeout, minScore, "推送(flow.json ocr)", fallback)
        }
    }
}
