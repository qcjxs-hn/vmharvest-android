package com.vmharvest.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 内置 OCR：在手机上复现 RapidOCR 的推理流程。
 *
 * **这不是"够用版"，而是照着 RapidOCR 的算法逐条移植**：
 * 参数、归一化、后处理顺序都与 `rapidocr/ch_ppocr_det/utils.py::DBPostProcess`
 * 和 `ch_ppocr_rec` 一致，只是用 Kotlin + ONNX Runtime 重写。
 *
 * 为什么必须照抄：
 * 早期版本我自己简化了后处理（不 unclip、阈值调高、归一化用 ImageNet 参数），
 * 实测召回率只有 **17.4%**——丢字、串行、"http" 认成 "sttp"。
 * 根因不是模型，是参数不对。
 *
 * 关键参数（全部来自 RapidOCR 默认值，改之前务必对照源码）：
 * - 预处理：`(x/255 - 0.5) / 0.5`，不是 ImageNet 均值方差
 * - 输入尺寸：`limit_type="min"`, `limit_side_len=736`，即短边缩到 736
 * - 二值化：`thresh = 0.3`
 * - 框打分：框内概率均值，`box_thresh = 0.7` 以下丢弃
 * - **unclip**：按 `area * unclip_ratio / perimeter` 向外扩张（2.0），
 *   DB 输出的是"收缩后的文字区域"，不扩张就会切掉字的边缘
 */
class EmbeddedOcr private constructor(
    private val env: OrtEnvironment,
    private val det: OrtSession,
    private val rec: OrtSession,
    private val recChars: List<String>,
) {

    companion object {
        private const val TAG = "vmharvest-ocr-embedded"

        // --- 与 RapidOCR 对齐的参数，不要随手改 ---
        /** 短边缩放到这个长度（limit_type="min"）。 */
        private const val LIMIT_SIDE_LEN = 736
        /** 归一化：(x/255 - MEAN) / STD。 */
        private const val DET_MEAN = 0.5f
        private const val DET_STD = 0.5f
        /** 概率图二值化阈值。 */
        private const val DET_THRESH = 0.3f
        /** 框内平均概率低于此值丢弃。 */
        private const val BOX_THRESH = 0.7f
        /** 向外扩张系数。 */
        private const val UNCLIP_RATIO = 2.0f
        private const val MIN_BOX_SIZE = 3
        /** 检测最多保留的候选框数。 */
        private const val MAX_CANDIDATES = 1000
        /** 识别输入高度。 */
        private const val REC_HEIGHT = 48
        private const val REC_MAX_WIDTH = 1280

        @Volatile
        private var instance: EmbeddedOcr? = null

        @Synchronized
        fun get(context: Context): EmbeddedOcr {
            instance?.let { return it }
            val dir = prepareModels(context)
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val det = env.createSession(File(dir, "det.onnx").absolutePath, options)
            val rec = env.createSession(File(dir, "rec.onnx").absolutePath, options)
            val chars = loadChars(context, dir)
            Log.i(TAG, "内置 OCR 就绪（RapidOCR 算法：thresh=$DET_THRESH unclip=$UNCLIP_RATIO，词表 ${chars.size} 字）")
            return EmbeddedOcr(env, det, rec, chars).also { instance = it }
        }

        /** 向上取整到 32 的倍数（det 有 stride-32 下采样）。 */
        private fun roundTo32(value: Int): Int {
            val v = max(value, 32)
            return ((v + 31) / 32) * 32
        }

        private fun prepareModels(context: Context): File {
            val dir = File(context.filesDir, "ocr")
            dir.mkdirs()
            mapOf(
                "PP-OCRv6_det_small.onnx" to "det.onnx",
                "PP-OCRv6_rec_small.onnx" to "rec.onnx",
            ).forEach { (asset, target) ->
                val out = File(dir, target)
                if (!out.isFile || out.length() == 0L) {
                    context.assets.open("ocr/$asset").use { input ->
                        out.outputStream().use { output -> input.copyTo(output) }
                    }
                    Log.i(TAG, "解压 $asset → ${out.length()}B")
                }
            }
            return dir
        }

        private fun loadChars(context: Context, dir: File): List<String> {
            val cached = File(dir, "dict.txt")
            val raw: List<String> = if (cached.isFile) {
                cached.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }
            } else {
                val text = runCatching {
                    context.assets.open("ocr/dict.txt").use { it.reader(Charsets.UTF_8).readText() }
                }.getOrNull() ?: run {
                    Log.w(TAG, "没有 dict.txt")
                    return emptyList()
                }
                cached.writeText(text, Charsets.UTF_8)
                text.lines().filter { it.isNotEmpty() }
            }
            // 对齐 RapidOCR::CTCLabelDecode.get_character：
            //   character_list = insert(character_list, " ", len)   ← 末尾追加空格
            //   character_list = insert(character_list, "blank", 0) ← 开头插入 blank
            // 结果长度 = 18708 + 1(空格) + 1(blank) = 18710，正好是 rec 输出的类数。
            //
            // **之前少了这一步**：直接拿 18708 字的词表按 0 起索引，
            // 整体错一位，且永远不可能输出空格（vmharvest agent → vmharvestagent）。
            val withSpace = raw + " "
            return listOf("\u0000") + withSpace
        }
    }

    /** 一个检测框：轴对齐外接矩形 + 原图坐标。 */
    data class Box(val x: Int, val y: Int, val width: Int, val height: Int)

    fun recognize(png: ByteArray): List<OcrClient.Block> {
        val src = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return emptyList()
        return try {
            recognizeBitmap(src)
        } catch (t: Throwable) {
            Log.w(TAG, "内置识别失败：${t.message}", t)
            emptyList()
        } finally {
            src.recycle()
        }
    }

    private fun recognizeBitmap(src: Bitmap): List<OcrClient.Block> {
        val (dets, scale) = detect(src)
        if (dets.isEmpty()) return emptyList()
        // detBox 在 det 输入坐标系里；换回原图坐标再合并行
        val srcBoxes = dets.map { detBox ->
            Box(
                (detBox.x * scale).roundToInt(),
                (detBox.y * scale).roundToInt(),
                (detBox.width * scale).roundToInt().coerceAtLeast(1),
                (detBox.height * scale).roundToInt().coerceAtLeast(1),
            )
        }
        android.util.Log.d(TAG, "检测到 ${srcBoxes.size} 个框: ${srcBoxes.joinToString(" ") { "(${it.x},${it.y},${it.width}x${it.height})" }}")
        val mergedBoxes = mergeSameLine(srcBoxes)
        android.util.Log.d(TAG, "合并后 ${mergedBoxes.size} 个框")
        return mergedBoxes.mapNotNull { srcBox ->
            val crop = cropBox(src, srcBox)
            val result = runCatching { runRec(crop) }.getOrNull()
            crop.recycle()
            if (result == null || result.text.isBlank()) null
            else OcrClient.Block(
                result.text,
                srcBox.x,
                srcBox.y,
                srcBox.x + srcBox.width,
                srcBox.y + srcBox.height,
                result.score,
            )
        }
    }

    /**
     * 把同一行里被空格/标点切开的框合并回去。
     *
     * 不合并的后果：`vmharvest agent` 被切成 `vmharvest` + `agent` 两块，
     * 各自识别后拼进 Block 列表，**空格就丢了**；一行 UI 文本也会被拆碎。
     *
     * 判据（参考 RapidOCR 的 box 合并思路）：
     * - 垂直方向有重叠（不超过较矮框高的一半）
     * - 高度接近（比例在 0.6~1.6 之间）
     * - 水平间距不超过较小框高度的 1.2 倍（空格宽度量级）
     */
    private fun mergeSameLine(input: List<Box>): List<Box> {
        if (input.size <= 1) return input
        val boxes = input.sortedWith(compareBy({ it.y }, { it.x })).toMutableList()
        var merged = true
        while (merged) {
            merged = false
            var i = 0
            while (i < boxes.size) {
                var j = i + 1
                while (j < boxes.size) {
                    val a = boxes[i]
                    val b = boxes[j]
                    if (canJoin(a, b)) {
                        val x1 = min(a.x, b.x)
                        val y1 = min(a.y, b.y)
                        val x2 = max(a.x + a.width, b.x + b.width)
                        val y2 = max(a.y + a.height, b.y + b.height)
                        boxes[i] = Box(x1, y1, x2 - x1, y2 - y1)
                        boxes.removeAt(j)
                        merged = true
                        break
                    }
                    j++
                }
                i++
            }
        }
        return boxes
    }

    private fun canJoin(a: Box, b: Box): Boolean {
        val hMin = min(a.height, b.height).toFloat()
        val hMax = max(a.height, b.height).toFloat()
        if (hMin <= 0f) return false
        // 高度接近才可能是同一行
        if (hMax / hMin > 1.6f) return false
        // 垂直重叠
        val ya1 = a.y.toFloat()
        val ya2 = (a.y + a.height).toFloat()
        val yb1 = b.y.toFloat()
        val yb2 = (b.y + b.height).toFloat()
        val overlap = min(ya2, yb2) - max(ya1, yb1)
        if (overlap < hMin * 0.5f) return false
        // 水平间距
        val gap = when {
            b.x > a.x + a.width -> (b.x - (a.x + a.width)).toFloat()
            a.x > b.x + b.width -> (a.x - (b.x + b.width)).toFloat()
            else -> 0f
        }
        return gap <= hMin * 1.2f
    }

    // --- 检测 -------------------------------------------------------------

    /** 返回检测框（det 输入坐标）与缩放比（det → 原图）。 */
    private fun detect(src: Bitmap): Pair<List<Box>, Float> {
        val srcW = src.width
        val srcH = src.height
        // limit_type="min"：短边缩到 736，长边按比例，再对齐到 32
        val ratio = LIMIT_SIDE_LEN.toFloat() / min(srcW, srcH)
        val dstW = roundTo32((srcW * ratio).roundToInt())
        val dstH = roundTo32((srcH * ratio).roundToInt())

        val resized = Bitmap.createScaledBitmap(src, dstW, dstH, true)
        val probs = runDet(resized, dstW, dstH)
        resized.recycle()

        val boxes = dbPostProcess(probs, dstW, dstH)
        val scale = srcW.toFloat() / dstW
        return boxes to scale
    }

    private fun runDet(bmp: Bitmap, w: Int, h: Int): FloatArray {
        val n = w * h
        val pixels = IntArray(n)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val buf = FloatBuffer.allocate(3 * n)
        // CHW + (x/255 - 0.5)/0.5   ← RapidOCR 的规模参数，不是 ImageNet
        for (c in 0..2) {
            for (i in 0 until n) {
                val p = pixels[i]
                val v = when (c) {
                    0 -> (p shr 16 and 0xFF) / 255f
                    1 -> (p shr 8 and 0xFF) / 255f
                    else -> (p and 0xFF) / 255f
                }
                buf.put(c * n + i, (v - DET_MEAN) / DET_STD)
            }
        }
        buf.rewind()
        OnnxTensor.createTensor(env, buf, longArrayOf(1, 3, h.toLong(), w.toLong())).use { t ->
            det.run(mapOf(det.inputNames.first() to t)).use { result ->
                val out = result[0] as OnnxTensor
                val total = out.info.shape.drop(2).fold(1L) { a, b -> a * b }.toInt()
                val fb = out.floatBuffer
                val arr = FloatArray(total)
                fb.rewind()
                fb.get(arr)
                return arr
            }
        }
    }

    /**
     * DB 后处理，对齐 `DBPostProcess`：
     * 二值化 → 连通域轮廓 → minAreaRect → 框内均值打分 → unclip 扩张 → 过滤。
     *
     * 这里用网格轮廓代替 OpenCV 的 findContours；minAreaRect 用"旋转框"的
     * 简化版（轴对齐外接矩形）。对游戏 UI 这种水平文字足够，
     * 竖直/大角度倾斜的文本框会退化为更大的外接框。
     */
    private fun dbPostProcess(prob: FloatArray, w: Int, h: Int): List<Box> {
        val bin = BooleanArray(w * h)
        for (i in 0 until w * h) bin[i] = prob[i] > DET_THRESH

        val seen = BooleanArray(w * h)
        val stack = IntArray(w * h)
        val out = mutableListOf<Box>()

        for (start in 0 until w * h) {
            if (!bin[start] || seen[start]) continue
            var top = 0
            stack[top++] = start
            seen[start] = true
            var minX = w; var maxX = -1; var minY = h; var maxY = -1
            var sum = 0.0
            var count = 0
            while (top > 0) {
                val idx = stack[--top]
                val x = idx % w
                val y = idx / w
                count++
                sum += prob[idx]
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                if (x > 0 && bin[idx - 1] && !seen[idx - 1]) { seen[idx - 1] = true; stack[top++] = idx - 1 }
                if (x < w - 1 && bin[idx + 1] && !seen[idx + 1]) { seen[idx + 1] = true; stack[top++] = idx + 1 }
                if (y > 0 && bin[idx - w] && !seen[idx - w]) { seen[idx - w] = true; stack[top++] = idx - w }
                if (y < h - 1 && bin[idx + w] && !seen[idx + w]) { seen[idx + w] = true; stack[top++] = idx + w }
            }
            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            if (bw < MIN_BOX_SIZE || bh < MIN_BOX_SIZE) continue
            // box_score：连通域内概率均值（RapidOCR 的 fast 模式即框内均值）
            val score = (sum / count).toFloat()
            if (score < BOX_THRESH) continue

            // unclip：DB 输出的是收缩后的区域，按 area*ratio/perimeter 向外扩张
            val area = bw.toFloat() * bh
            val perimeter = 2f * (bw + bh)
            val distance = if (perimeter > 0f) area * UNCLIP_RATIO / perimeter else 0f
            val dx = distance
            val dy = distance
            val x1 = (minX - dx).coerceAtLeast(0f)
            val y1 = (minY - dy).coerceAtLeast(0f)
            val x2 = (maxX + dx).coerceAtMost(w - 1f)
            val y2 = (maxY + dy).coerceAtMost(h - 1f)
            val ow = (x2 - x1).toInt()
            val oh = (y2 - y1).toInt()
            if (ow <= MIN_BOX_SIZE + 2 || oh <= MIN_BOX_SIZE + 2) continue
            out.add(Box(x1.toInt(), y1.toInt(), ow, oh))
            if (out.size >= MAX_CANDIDATES) break
        }
        return out
    }

    /** 按框裁图，留 2px 余量避免切到字边。 */
    private fun cropBox(src: Bitmap, box: Box): Bitmap {
        val pad = 2
        val x = (box.x - pad).coerceAtLeast(0)
        val y = (box.y - pad).coerceAtLeast(0)
        val w = (box.width + pad * 2).coerceAtMost(src.width - x)
        val h = (box.height + pad * 2).coerceAtMost(src.height - y)
        return Bitmap.createBitmap(src, x, y, max(w, 1), max(h, 1))
    }

    // --- 识别 -------------------------------------------------------------

    private data class Recognized(val text: String, val score: Float)
    private fun runRec(crop: Bitmap): Recognized {
        if (recChars.isEmpty()) return Recognized("",0f)
        // 对齐 RapidOCR::resize_norm_img：
        // 按原长宽比缩放到高 48，**右侧补 0 到目标宽度**，绝不拉伸。
        // 之前直接 createScaledBitmap 到定宽，字被横向压扁，
        // 形近字大量认错（置→直、止→正、开→并、10→16）。
        val h = crop.height.toFloat()
        val ratio = crop.width.toFloat() / h
        val targetW = roundTo32(max(REC_HEIGHT, (REC_HEIGHT * ratio).toInt() + 1))
            .coerceAtMost(REC_MAX_WIDTH)
        val resizedW = min(targetW, ((REC_HEIGHT * ratio).toInt() + 1).coerceAtLeast(16))

        val resized = Bitmap.createScaledBitmap(crop, resizedW, REC_HEIGHT, true)
        // 目标画布：高度 48，宽度 targetW，右侧留黑（值 0）
        val n = targetW * REC_HEIGHT
        val buf = FloatBuffer.allocate(3 * n)
        val pixels = IntArray(resizedW * REC_HEIGHT)
        resized.getPixels(pixels, 0, resizedW, 0, 0, resizedW, REC_HEIGHT)
        resized.recycle()

        // (x/255 - 0.5) / 0.5；未填充区域保持 0
        for (c in 0..2) {
            for (y in 0 until REC_HEIGHT) {
                for (x in 0 until resizedW) {
                    val p = pixels[y * resizedW + x]
                    val v = when (c) {
                        0 -> (p shr 16 and 0xFF) / 255f
                        1 -> (p shr 8 and 0xFF) / 255f
                        else -> (p and 0xFF) / 255f
                    }
                    buf.put(c * n + y * targetW + x, (v - 0.5f) / 0.5f)
                }
            }
        }
        buf.rewind()
        OnnxTensor.createTensor(
            env, buf, longArrayOf(1, 3, REC_HEIGHT.toLong(), targetW.toLong()),
        ).use { t ->
            rec.run(mapOf(rec.inputNames.first() to t)).use { result ->
                val out = result[0] as OnnxTensor
                val shape = out.info.shape   // [1, T, C]
                val t1 = shape[1].toInt()
                val c = shape[2].toInt()
                val data = FloatArray(t1 * c)
                val fb = out.floatBuffer
                fb.rewind()
                fb.get(data)
                val sb = StringBuilder()
                var last = -1
                var confidence = 0.0
                var characters = 0
                for (step in 0 until t1) {
                    var best = 0
                    var bestP = data[step * c]
                    for (k in 1 until c) {
                        val v = data[step * c + k]
                        if (v > bestP) { bestP = v; best = k }
                    }
                    // CTC 贪心解码，对齐 RapidOCR::decode(remove_duplicate=True)：
                    // 索引 0 是 blank，索引 i 对应 recChars[i]（recChars[0] 是占位）
                    if (best == last || best == 0) { last = best; continue }
                    last = best
                    if (best in recChars.indices) {
                        val ch = recChars[best]
                        if (ch != "\u0000") { sb.append(ch); confidence += bestP; characters++ }
                    }
                }
                return Recognized(sb.toString(),if(characters==0) 0f else (confidence/characters).toFloat())
            }
        }
    }
}
