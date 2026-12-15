package com.vmharvest.agent

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * OCR 统一入口：对上层（采集引擎）只暴露 `recognize()`，不关心背后是远程还是内置。
 *
 * 模式由任务脚本的 `ocr.mode` 决定（见 docs/script-sync-protocol.md §5.1）：
 * - `auto`     先试远程，失败或无结果时使用内置模型
 * - `remote`   调 HTTP 服务
 * - `builtin`  用 APK 内置 ONNX 模型
 * - `off`      不做 OCR
 *
 * 切换只改配置、不重装 App。远程失败且开了 `fallback_to_embedded` 时会自动回落。
 */
class OcrEngine private constructor(
    private val context: Context,
    val settings: OcrSettings,
) {

    companion object {
        private const val TAG = "vmharvest-ocr-engine"

        /** 每项任务持有自己的配置、远程客户端和状态；内置模型由 EmbeddedOcr 共享。 */
        fun get(context: Context, settings: OcrSettings): OcrEngine =
            OcrEngine(context.applicationContext, settings)

        /** 从脚本 + 本地配置解析出当前该用哪种模式。 */
        fun resolve(context: Context, scriptJson: JSONObject?, local: AppConfig): OcrEngine {
            val settings = OcrSettings.resolve(scriptJson, local)
            return get(context, settings)
        }
    }

    /** 远程客户端，按需创建。 */
    private val remote by lazy { OcrClient(settings.remoteUrl, settings.timeoutMs, settings.minScore) }

    /** 内置引擎，按需加载（不用就不占内存）。 */
    @Volatile
    private var embedded: EmbeddedOcr? = null

    /** 最近一次使用的实际通道，展示用。 */
    @Volatile
    var lastChannel: String = "未使用"
        private set

    fun recognize(png: ByteArray): List<OcrClient.Block> {
        return when (settings.mode) {
            OcrSettings.Mode.OFF -> {
                lastChannel = "off"
                emptyList()
            }
            OcrSettings.Mode.REMOTE -> {
                val blocks = remote.recognize(png)
                if (blocks.isNotEmpty()) {
                    lastChannel = "remote"
                    return blocks
                }
                if (!settings.fallbackToEmbedded) {
                    lastChannel = "remote(无结果)"
                    return emptyList()
                }
                Log.w(TAG, "远程 OCR 无结果，回落到内置")
                embeddedRecognize(png).also { lastChannel = "remote→embedded" }
            }
            OcrSettings.Mode.AUTO -> {
                // 先试远程；远程不通/没结果再本地。适合"能连就连"的部署。
                val blocks = runCatching { remote.recognize(png) }.getOrDefault(emptyList())
                if (blocks.isNotEmpty()) {
                    lastChannel = "auto(remote)"
                    return blocks
                }
                embeddedRecognize(png).also { lastChannel = "auto(embedded)" }
            }
            OcrSettings.Mode.BUILTIN -> {
                embeddedRecognize(png).also { lastChannel = "embedded" }
            }
        }
    }

    private fun embeddedRecognize(png: ByteArray): List<OcrClient.Block> {
        val engine = embedded ?: synchronized(this) {
            embedded ?: runCatching { EmbeddedOcr.get(context) }
                .onFailure { Log.w(TAG, "内置 OCR 加载失败：${it.message}") }
                .getOrNull()
                .also { embedded = it }
        } ?: return emptyList()
        return engine.recognize(png).filter { it.score >= settings.minScore }
    }

    /** 诊断信息，界面上显示用。 */
    fun describe(): String =
        "OCR=${settings.mode.wire}（${settings.source}）实际=$lastChannel" +
            if (settings.mode == OcrSettings.Mode.REMOTE) " url=${settings.remoteUrl}" else ""
}
