package com.vmharvest.agent

import android.util.Log
import org.json.JSONObject

/**
 * 视觉检测运行参数：**推送优先，本地兜底**。
 *
 * 契约以 `vmharvest-agent-pc/docs/studio-contract.md` 和
 * `vmharvest_agent_pc/vision.py::VisionSettings.from_flow` 为准，
 * studio 的 `ModelSetting` 按同一份写。App 必须按同一份读：
 *
 * ```json
 * "vision": {
 *   "mode": "auto",                       // auto | builtin | remote | off
 *   "remote_url": "http://127.0.0.1:8000",
 *   "timeout_ms": 30000,
 *   "score_min": 0.25,
 *   "models_dir": "models",
 *   "selector": "gee_pair"                // 可选：指定用哪个有序选择模型
 * }
 * ```
 *
 * 注意段名是**顶层 `vision`**，和 `ocr` 平级——不是 `runtime.vision`。
 *
 * 和 OCR 的一个关键差别：引擎那边 `auto` 是**本地优先**（本地快、离线，
 * 不行才退远程），而 OCR 的 `auto` 是远程优先。这是引擎定的，app 跟随它。
 *
 * 来源优先级：
 * 1. 脚本 `flow.json` 的 `vision` 段（配置端推送）
 * 2. App 本地配置（界面上填的）
 * 3. 内置默认值（**关闭**）
 */
data class VisionSettings(
    val mode: Mode,
    val remoteUrl: String,
    val timeoutMs: Int,
    val scoreMin: Float,
    val modelsDir: String,
    /** 用哪个选择器模型；空 = 按清单顺序挑第一个。 */
    val selector: String,
    /** 值是从哪来的，展示和排查用。 */
    val source: String,
) {
    enum class Mode(val wire: String) {
        /** 自动：本地优先，本地不可用再退远程。 */
        AUTO("auto"),
        /** 软件内置（本地 ONNX 模型，完全离线）。 */
        BUILTIN("builtin"),
        /** 调远程 HTTP 服务。 */
        REMOTE("remote"),
        /**
         * 不做图像检测。
         *
         * **默认值就是它**：配置端没写 `vision` 段时，行为和以前完全一样。
         */
        OFF("off");

        companion object {
            fun of(value: String?): Mode? = when (value?.trim()?.lowercase()) {
                "auto" -> AUTO
                "builtin", "embedded" -> BUILTIN
                "remote" -> REMOTE
                "off", "disabled" -> OFF
                else -> null
            }
        }
    }

    /** 能不能用：关闭时所有视觉步骤都会失败，调用方据此提前判断。 */
    val enabled: Boolean get() = mode != Mode.OFF

    /** 远程地址可用吗（remote/auto 且有地址）。 */
    val remoteReady: Boolean get() = remoteUrl.isNotBlank()

    fun describe(): String = buildString {
        append("视觉检测：").append(
            when (mode) {
                Mode.AUTO -> "自动（本地优先）"
                Mode.BUILTIN -> "内置"
                Mode.REMOTE -> "远程"
                Mode.OFF -> "关闭"
            }
        )
        if (mode == Mode.REMOTE || mode == Mode.AUTO) {
            if (remoteReady) append("，远程 ").append(remoteUrl)
        }
        append("，阈值 ").append(String.format("%.2f", scoreMin))
        append("（").append(source).append("）")
    }

    companion object {
        private const val TAG = "vmharvest-vision-cfg"

        /**
         * 解析生效的视觉设置。
         *
         * @param scriptJson 已校验的脚本；没有就是 null
         * @param local 界面上配的本地值（兜底）
         */
        fun resolve(scriptJson: JSONObject?, local: AppConfig): VisionSettings {
            val localMode = Mode.of(local.visionMode) ?: Mode.OFF
            val localUrl = local.visionUrl.trimEnd('/')
            val localTimeout = local.visionTimeoutMs

            val section = scriptJson?.optJSONObject("vision")
                ?: return VisionSettings(
                    localMode, localUrl, localTimeout, 0.25f,
                    local.visionModelsDir, "", "本地配置"
                )

            var mode = Mode.of(section.optString("mode")) ?: localMode
            // 兼容配置端的 {"enabled": true} 简写（和 VisionSettings.from_flow 一致）
            if (!section.has("mode") && section.has("enabled")) {
                mode = if (section.optBoolean("enabled")) Mode.BUILTIN else Mode.OFF
            }
            val url = section.optString("remote_url").ifBlank { localUrl }.trimEnd('/')
            val timeout = section.optInt("timeout_ms", 0).takeIf { it > 0 } ?: localTimeout
            val score = section.optDouble("score_min", 0.25).toFloat().coerceIn(0f, 1f)
            val modelsDir = section.optString("models_dir").ifBlank { local.visionModelsDir }
            val selector = section.optString("selector").trim()

            // remote 却没地址：配置端 validate 会拦，但万一漏了别让 app 静默失效。
            // 注意这里回落到 OFF 而不是 BUILTIN：本地可能压根没放模型，
            // 假装"内置还能用"会让视觉步骤跑起来就失败，不如直接说没开。
            if (mode == Mode.REMOTE && url.isBlank()) {
                Log.w(TAG, "推送要求 remote 视觉检测但没给 remote_url，按关闭处理")
                return VisionSettings(Mode.OFF, url, timeout, score, modelsDir, selector,
                                      "推送缺 remote_url→关闭")
            }
            return VisionSettings(mode, url, timeout, score, modelsDir, selector,
                                  "推送(flow.json vision)")
        }
    }
}
