package com.vmharvest.agent

import android.graphics.Bitmap
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 视觉检测客户端：**和 OcrClient 同一套形状**（远程 HTTP，失败明确抛错）。
 *
 * 协议对齐 `vmharvest-agent-pc/vmharvest_agent_pc/vision.py::RemoteVision`：
 *
 * ```
 * POST {base}/detect
 * Content-Type: image/png
 * body: PNG 字节
 * → {"boxes": [{label,left,top,right,bottom,score}],
 *    "sequences": [{task, model, ok, points: [{order,left,top,right,bottom,score}]}]}
 * ```
 *
 * `boxes` 给 `detect` / `detect_tap` 用，`sequences` 给 `vision_sequence` 用
 * （一次算出**一组有顺序**的点，极验那种"按 1/2/3 点对应的贴纸"）。
 *
 * **不返回空列表冒充成功**：老服务不返回 `sequences` 时抛异常，
 * 让上层知道"是没做出来"而不是"这帧没东西"。
 */
class VisionClient(
    private val settings: VisionSettings,
    private val log: (String) -> Unit = {},
) {
    /** 一个检测框。 */
    data class Box(
        val label: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val score: Float,
        val model: String = "",
    ) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
        fun describe(): String =
            "${if (model.isNotEmpty()) "[$model] " else ""}$label " +
                "@($centerX,$centerY) ${right - left}×${bottom - top} " +
                String.format("%.2f", score)
    }

    /** 一次算出来的**有序**目标。 */
    data class SequenceHit(
        val order: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val score: Float,
        val model: String = "",
    ) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
    }

    class VisionException(message: String) : Exception(message)

    /**
     * 单目标检测。关闭时抛错（不是返回空）——上层要能区分"没开"和"没找到"。
     */
    @Throws(VisionException::class)
    fun detect(png: ByteArray): List<Box> {
        requireRemote()
        val payload = post(png)
        val items = payload.optJSONArray("boxes")
            ?: throw VisionException("远程视觉服务返回里没有 boxes")
        val out = ArrayList<Box>(items.length())
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            out.add(
                Box(
                    label = item.optString("label"),
                    left = item.optInt("left"),
                    top = item.optInt("top"),
                    right = item.optInt("right"),
                    bottom = item.optInt("bottom"),
                    score = item.optDouble("score", 0.0).toFloat(),
                    model = item.optString("model", "remote"),
                )
            )
        }
        val limit = settings.scoreMin
        return if (limit > 0f) out.filter { it.score >= limit } else out
    }

    /**
     * 一次算出一组有序点。**按 order 升序返回**——服务端顺序不保证，
     * 点错顺序这道题就废了。
     */
    @Throws(VisionException::class)
    fun select(png: ByteArray, task: String = "ordered_match"): List<SequenceHit> {
        requireRemote()
        val payload = post(png, task)
        val rows = payload.optJSONArray("sequences")
            ?: throw VisionException("远程视觉服务不支持有序选择（响应里没有 sequences）")
        val wanted = task.ifBlank { "ordered_match" }
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val rowTask = row.optString("task").ifBlank { "ordered_match" }
            if (rowTask != wanted) continue
            // 和引擎一致：只有**布尔 false** 才算失败，缺省/字符串都不当失败
            // （Python 那边是 ``row.get("ok") is False``）
            if (row.opt("ok") == false) {
                throw VisionException(row.optString("error").ifBlank { "有序选择失败" })
            }
            val points = row.optJSONArray("points")
                ?: throw VisionException("有序选择的响应里没有 points")
            val hits = ArrayList<SequenceHit>(points.length())
            for (j in 0 until points.length()) {
                val item = points.optJSONObject(j) ?: continue
                hits.add(
                    SequenceHit(
                        order = item.optInt("order", j + 1),
                        left = item.optInt("left"),
                        top = item.optInt("top"),
                        right = item.optInt("right"),
                        bottom = item.optInt("bottom"),
                        score = item.optDouble("score", 0.0).toFloat(),
                        model = item.optString("model", row.optString("model", "remote")),
                    )
                )
            }
            if (hits.isEmpty()) throw VisionException("有序选择没有算出任何点")
            return hits.sortedBy { it.order }
        }
        throw VisionException("远程视觉服务没有跑 $wanted 这个任务")
    }

    /**
     * 这个客户端**只会走远程 HTTP**，没有本地 ONNX 推理。
     *
     * 所以：
     * - `off` → `vision_not_configured`（和桌面一致）
     * - `builtin` → 明确报"app 不支持内置"，**不要偷偷走远程**：推送里
     *   写的 `builtin` 是"完全离线"，拿网络去兑现在语义上是错的，
     *   而且在没网时会伪装成"远程不可用"，排查方向全歪。
     * - `auto` → 桌面是"本地优先，本地不可用再退远程"；app 没有本地引擎，
     *   等价于"本地不可用"，所以直接走远程是符合语义的。
     */
    @Throws(VisionException::class)
    private fun requireRemote() {
        if (!settings.enabled) throw VisionException("vision_not_configured")
        if (settings.mode == VisionSettings.Mode.BUILTIN) {
            throw VisionException("vision_not_configured（app 端不支持内置引擎，只能用 remote/auto）")
        }
    }

    /** 把截图编码成 PNG（服务端只吃 PNG）。 */
    fun encodePng(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private fun post(png: ByteArray, task: String = ""): JSONObject {
        val url = settings.remoteUrl.ifBlank {
            throw VisionException("没配远程视觉服务地址")
        }.trimEnd('/') + "/detect"
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = settings.timeoutMs
            readTimeout = settings.timeoutMs
            setRequestProperty("Content-Type", "image/png")
            // 有序选择要告诉服务端跑哪个任务（和引擎的 RemoteVision.select 一致）
            if (task.isNotBlank()) setRequestProperty("X-Vision-Task", task)
        }
        return try {
            connection.outputStream.use { it.write(png) }
            val code = connection.responseCode
            if (code !in 200..299) throw VisionException("远程视觉服务返回 $code")
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            JSONObject(body)
        } catch (error: VisionException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "视觉服务请求失败", error)
            throw VisionException("远程视觉服务不可用：${error.message}")
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val TAG = "vmharvest-vision"
    }
}
