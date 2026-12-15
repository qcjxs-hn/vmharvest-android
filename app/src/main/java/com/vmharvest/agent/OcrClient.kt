package com.vmharvest.agent

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 轻量 OCR 客户端：对接独立部署的 RapidOCR 服务（`/ocr/json`）。
 *
 * 为什么不在手机里跑 OCR：模型几十 MB，装在每台手机上既占空间又吃内存；
 * 而服务端已经有一份（`http://<host>:8000`），多台手机共用就行。
 *
 * 只实现采集引擎真正需要的三件事：读全部文字、按区域找文字、按关键字找坐标。
 */
class OcrClient(
    private val baseUrl: String,
    private val timeoutMs: Int = 30_000,
    private val minScore: Float = 0f,
) {

    companion object {
        private const val TAG = "vmharvest-ocr"
    }

    /** 一个文字块：文本 + 归一化到截图像素坐标的外框。 */
    data class Block @JvmOverloads constructor(val text: String, val left: Int, val top: Int, val right: Int,
                                              val bottom: Int, val score: Float = 1f) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
        fun inRegion(x1: Int, y1: Int, x2: Int, y2: Int): Boolean =
            centerX in x1..x2 && centerY in y1..y2
    }

    /**
     * 识别整张 PNG。失败返回空列表——调用方必须能接受"没识别出来"，
     * 不能把 OCR 故障当成"界面上没有这个字"。
     */
    fun recognize(png: ByteArray): List<Block> {
        val body = JSONObject().apply {
            put("image", android.util.Base64.encodeToString(png, android.util.Base64.NO_WRAP))
        }.toString().toByteArray(Charsets.UTF_8)

        val connection = (java.net.URL("${baseUrl.trimEnd('/')}/ocr/json").openConnection()
            as java.net.HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            connection.outputStream.use { it.write(body) }
            if (connection.responseCode !in 200..299) {
                Log.w(TAG, "OCR 服务返回 ${connection.responseCode}")
                return emptyList()
            }
            val text = connection.inputStream.use { it.reader(Charsets.UTF_8).readText() }
            val data = JSONObject(text).optJSONObject("data") ?: return emptyList()
            val lines = data.optJSONArray("lines") ?: return emptyList()
            val image = data.optJSONObject("image")
            val width = image?.optInt("width", 0) ?: 0
            val height = image?.optInt("height", 0) ?: 0
            return buildList {
                for (i in 0 until lines.length()) {
                    val item = lines.optJSONObject(i) ?: continue
                    val content = item.optString("text", "").trim()
                    if (content.isEmpty()) continue
                    if (item.optDouble("score", 1.0) < minScore) continue
                    val box = item.optJSONArray("bbox") ?: continue
                    if (box.length() < 4) continue
                    // 服务端 bbox 是 [x1,y1,x2,y2]，与图片像素同尺度
                    add(
                        Block(
                            text = content,
                            left = box.optInt(0),
                            top = box.optInt(1),
                            right = box.optInt(2),
                            bottom = box.optInt(3),
                            score = item.optDouble("score", 1.0).toFloat(),
                        ),
                    )
                }
            }.also {
                Log.d(TAG, "OCR 识别 ${it.size} 块（${width}x${height}）")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "OCR 调用失败：${t.message}")
            return emptyList()
        } finally {
            connection.disconnect()
        }
    }

    /** 画面里有没有包含这些文字之一的块。 */
    fun containsAny(blocks: List<Block>, hints: List<String>): Boolean =
        blocks.any { b -> hints.any { hint -> b.text.contains(hint) } }

    /** 在区域内找匹配文字，返回块；找不到返回 null。 */
    fun findInRegion(blocks: List<Block>, text: String, region: List<Int>?): Block? {
        val candidates = blocks.filter { it.text.contains(text) }
        if (region == null || region.size < 4) return candidates.firstOrNull()
        return candidates.firstOrNull { it.inRegion(region[0], region[1], region[2], region[3]) }
    }
}

/**
 * 把脚本里的 `dismiss` / `advance` 段解析成可执行的匹配规则。
 *
 * 结构（与 vmharvest 的 flow.json 一致）：
 * ```
 * "dismiss": [
 *   { "mix": { "by": "ocr", "text": "微信公众号", "region": [150,210,560,290] }, "tap": [690, 100] },
 *   { "by": "ocr", "text": "跳过" },        // 简写：命中后点文字中心
 * ]
 * ```
 */
object MatchRule {

    data class Rule(
        val match: JSONObject,
        /** 命中后点哪里；null 表示点匹配到的文字中心。 */
        val tap: Pair<Int, Int>?,
    )

    fun parseDismiss(json: JSONObject?): List<Rule> {
        val arr: JSONArray = json?.optJSONArray("dismiss") ?: return emptyList()
        val out = mutableListOf<Rule>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            // 兼容两种写法：{match:{...}, tap:[x,y]} 和直接 {by,text}
            val match = item.optJSONObject("match") ?: item
            if (match.optString("by") != "ocr") continue
            val tapArr = item.optJSONArray("tap")
            val point = if (tapArr != null && tapArr.length() >= 2) {
                tapArr.optInt(0) to tapArr.optInt(1)
            } else null
            out.add(Rule(match, point))
        }
        return out
    }

    /**
     * 解析 `advance` 段：进游戏的推进序列。
     *
     * 与 dismiss 结构相同，但语义不同——dismiss 是"看到就关掉"，
     * advance 是"看到就往前走一步"。启动页的「踏入仙途」、账号面板的「登录」
     * 都属于 advance，**不点它游戏永远停在原地**。
     */
    fun parseAdvance(json: JSONObject?): List<Rule> {
        val arr: JSONArray = json?.optJSONArray("advance") ?: return emptyList()
        val out = mutableListOf<Rule>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val match = item.optJSONObject("match") ?: item
            if (match.optString("by") != "ocr") continue
            val tapArr = item.optJSONArray("tap")
            val point = if (tapArr != null && tapArr.length() >= 2) {
                tapArr.optInt(0) to tapArr.optInt(1)
            } else null
            out.add(Rule(match, point))
        }
        return out
    }

    /** 区域的 [x1,y1,x2,y2]；没有就返回 null。 */
    fun regionOf(match: JSONObject): List<Int>? {
        val arr = match.optJSONArray("region") ?: return null
        if (arr.length() < 4) return null
        return (0 until 4).map { arr.optInt(it) }
    }
}
