package com.vmharvest.agent

import android.content.Context
import org.json.JSONObject

/**
 * app 的本地配置：调度器地址、设备编号、设备令牌。
 *
 * 落盘到 app 私有 SharedPreferences（root 手机上也别写到公共目录）。
 * 令牌是控制台为该设备生成的，丢了自己去「云手机配置 → 下载配置」重拿。
 */
class AppConfig(private val context: Context) {

    private val prefs = context.getSharedPreferences("vmharvest", Context.MODE_PRIVATE)

    var baseUrl: String
        get() = prefs.getString("base_url", DEFAULT_BASE) ?: DEFAULT_BASE
        set(value) = prefs.edit().putString("base_url", value.trim()).apply()

    var deviceId: String
        get() = prefs.getString("device_id", DEFAULT_DEVICE) ?: DEFAULT_DEVICE
        set(value) = prefs.edit().putString("device_id", value.trim()).apply()

    var deviceToken: String
        get() = prefs.getString("device_token", "") ?: ""
        set(value) = prefs.edit().putString("device_token", value.trim()).apply()

    var gamePackage: String
        get() = prefs.getString("game_package", DEFAULT_GAME) ?: DEFAULT_GAME
        set(value) = prefs.edit().putString("game_package", value.trim()).apply()

    var gameActivity: String
        get() = prefs.getString("game_activity", DEFAULT_ACTIVITY) ?: DEFAULT_ACTIVITY
        set(value) = prefs.edit().putString("game_activity", value.trim()).apply()

    var gameKey: String
        get() = prefs.getString("game_key", DEFAULT_GAME_KEY)?.takeIf(GameScripts::validKey) ?: DEFAULT_GAME_KEY
        set(value) {
            require(GameScripts.validKey(value))
            prefs.edit().putString("game_key", value).apply()
        }

    /**
     * 会话 id 必须**持久化**。
     *
     * 调度器用 owner(session) 认领任务：任务派给会话 A 后，只有 A 能继续心跳。
     * 如果进程重启就换新 session，旧任务永远等不到 A，设备被 active_task 锁死，
     * 之后所有心跳都是 `device_owned_by_another_session` / `active_task_recovery_required`。
     * 这个坑在模拟器上实测过：一次 app 重装就让设备卡了两小时。
     */
    var sessionId: String
        get() {
            val existing = prefs.getString("session_id", "") ?: ""
            if (existing.matches(Regex("[a-f0-9]{32}"))) return existing
            val fresh = DispatcherClient.newSessionId(deviceId)
            prefs.edit().putString("session_id", fresh).apply()
            return fresh
        }
        set(value) = prefs.edit().putString("session_id", value.trim()).apply()

    /** 手动换会话：仅在确认旧会话彻底丢失、且调度台已把这台设备置空闲时使用。 */
    fun resetSession() {
        prefs.edit().putString("session_id", DispatcherClient.newSessionId(deviceId)).apply()
    }

    /** 脚本发布目录的根地址（不带 /releases 后缀）。协议见 docs/script-sync-protocol.md */
    var scriptBaseUrl: String
        get() = prefs.getString("script_base_url", DEFAULT_SCRIPT_BASE) ?: DEFAULT_SCRIPT_BASE
        set(value) = prefs.edit().putString("script_base_url", value.trim().trimEnd('/')).apply()

    var softwareBaseUrl: String
        get() = prefs.getString("software_base_url", DEFAULT_SOFTWARE_BASE) ?: DEFAULT_SOFTWARE_BASE
        set(value) = prefs.edit().putString("software_base_url", value.trim().trimEnd('/')).apply()

    /** 开机自启（无人值守的默认姿态）。 */
    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean("auto_start_on_boot", true)
        set(value) = prefs.edit().putBoolean("auto_start_on_boot", value).apply()

    /**
     * OCR 服务地址。判断"有没有进主界面""该关哪个弹窗"都靠它。
     *
     * 没配也能跑（退化为图片判据），但会明显更容易误判——
     * 实测：不开 OCR 时会把公告弹窗当成画面稳定，然后截一张公告交上去。
     */
    var ocrUrl: String
        get() = prefs.getString("ocr_url", DEFAULT_OCR_URL) ?: DEFAULT_OCR_URL
        set(value) = prefs.edit().putString("ocr_url", value.trim().trimEnd('/')).apply()

    var ocrTimeoutMs: Int
        get() = prefs.getInt("ocr_timeout_ms", 30_000)
        set(value) = prefs.edit().putInt("ocr_timeout_ms", value).apply()

    var localAiOnFailure: Boolean
        get() = prefs.getBoolean("local_ai_on_failure", false)
        set(value) = prefs.edit().putBoolean("local_ai_on_failure", value).apply()

    var classifyBusinessScreenshots: Boolean
        get() = prefs.getBoolean("classify_business_screenshots", false)
        set(value) = prefs.edit().putBoolean("classify_business_screenshots", value).apply()

    /**
     * OCR 模式本地兜底值。
     *
     * **推送优先**：脚本 `runtime.ocr.mode` 一旦存在，就覆盖这里的值。
     * 这里只在脚本没配时生效，见 [OcrSettings.resolve]。
     */
    var ocrMode: String
        get() = prefs.getString("ocr_mode", "remote") ?: "remote"
        set(value) = prefs.edit().putString("ocr_mode", value.trim()).apply()

    var ocrFallbackToEmbedded: Boolean
        get() = prefs.getBoolean("ocr_fallback_embedded", true)
        set(value) = prefs.edit().putBoolean("ocr_fallback_embedded", value).apply()

    // --- 视觉检测（图像模型）：和 OCR 一套套路，见 VisionSettings ---------
    /**
     * 视觉检测模式本地兜底值。
     *
     * **默认 "off"**：没配就跟以前完全一样——视觉步骤会如实报没开，
     * 不会因为这次改动让老脚本行为变化。
     */
    var visionMode: String
        get() = prefs.getString("vision_mode", "off") ?: "off"
        set(value) = prefs.edit().putString("vision_mode", value.trim()).apply()

    var visionUrl: String
        get() = prefs.getString("vision_url", DEFAULT_VISION_URL) ?: DEFAULT_VISION_URL
        set(value) = prefs.edit().putString("vision_url", value.trim().trimEnd('/')).apply()

    var visionTimeoutMs: Int
        get() = prefs.getInt("vision_timeout_ms", 30_000)
        set(value) = prefs.edit().putInt("vision_timeout_ms", value).apply()

    /** 本地模型目录（相对 app 私有目录）；空 = 用内置的 `models`。 */
    var visionModelsDir: String
        get() = prefs.getString("vision_models_dir", "models") ?: "models"
        set(value) = prefs.edit().putString("vision_models_dir", value.trim()).apply()

    fun toJson(): JSONObject = JSONObject().apply {
        put("base_url", baseUrl)
        put("device_id", deviceId)
        put("device_token", if (deviceToken.isEmpty()) "" else "已设置(${deviceToken.length} 位)")
        put("game_package", gamePackage)
    }

    companion object {
        // 云端/局域网上的调度器：控制台在该地址下，模拟器走 10.0.2.2 出去
        const val DEFAULT_BASE = "http://10.0.2.2:19000/internal/mobile"
        // 模拟器上的首次配置指向独立版本服务；已保存的发布地址优先。
        const val DEFAULT_SCRIPT_BASE = "http://10.0.2.2:19011"
        const val DEFAULT_SOFTWARE_BASE = "http://10.0.2.2:19011"
        /** OCR 服务：跟调度器同一台机器，8000 端口。 */
        const val DEFAULT_OCR_URL = "http://10.0.2.2:8000"
        /**
         * 视觉检测服务：**8020**，不再是 OCR 那个 8000。
         *
         * 以前这里直接等于 `DEFAULT_OCR_URL`，图省事认为"同一台机器同一个端口"。
         * 但两个服务同时跑时会撞：视觉服务若绑 127.0.0.1:8000，而 OCR 绑
         * 0.0.0.0:8000，Windows 允许同时 Listen，可**发往 127.0.0.1 的连接只认
         * 更具体的绑定**——所有本机 OCR 请求都被视觉服务截走，OCR 路由一律 404，
         * 而 /health 还返回 200（是视觉服务的健康信息），表现成"OCR 莫名失败"。
         *
         * 分开端口之后两边互不干扰，也省得用户以为"填一个地址两个功能都通"。
         */
        const val DEFAULT_VISION_URL = "http://10.0.2.2:8020"
        const val DEFAULT_DEVICE = "mhxzx-phone-01"
        const val DEFAULT_GAME = "com.pwrd.mzlite.laohu"
        const val DEFAULT_ACTIVITY = "com.pwrd.mzlite.GameUnityPlayerActivity"
        const val DEFAULT_GAME_KEY = "mhxzx"
    }
}
