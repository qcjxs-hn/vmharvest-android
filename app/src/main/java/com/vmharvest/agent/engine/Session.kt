package com.vmharvest.agent.engine

import android.util.Log
import com.vmharvest.agent.OcrClient
import com.vmharvest.agent.OcrEngine
import com.vmharvest.agent.RootShell
import com.vmharvest.agent.VisionClient
import java.util.concurrent.CancellationException

internal fun checkCaptureActive(shouldStop: () -> Boolean) {
    if (shouldStop() || Thread.currentThread().isInterrupted) throw CancellationException("cancel_requested")
}

internal fun waitForCapture(ms: Long, shouldStop: () -> Boolean) {
    var remaining = ms
    while (true) {
        checkCaptureActive(shouldStop)
        if (remaining <= 0) return
        val slice = minOf(remaining, 100L)
        try {
            Thread.sleep(slice)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("cancel_requested")
        }
        remaining -= slice
    }
}

/**
 * 执行会话：把"看屏幕、找东西、点"这些动作封装起来。
 *
 * 移植自 `vmharvest/vmharvest/runner.py::Session`。核心是 [find]——
 * 把 [Match] 解析成屏幕坐标，这是所有动作的公共步骤。
 */
class Session(
    private val root: RootShell,
    private val channel: DeviceChannel,
    private val ocr: OcrEngine,
    val keymap: Map<String, Pair<Int, Int>>,
    private val log: (String) -> Unit,
    private val shouldStop: () -> Boolean,
    val interaction: Interaction = Interaction(),
    val speed: SpeedSpec = SpeedSpec(),
) {
    private var lastContact: Pair<Int, Int>? = null

    fun landing(bounds: Rect, region: Rect? = null): Pair<Int, Int> {
        if (!interaction.naturalClick) return bounds.centerX to bounds.centerY
        val box = if (region == null) bounds else Rect(maxOf(bounds.left,region.left), maxOf(bounds.top,region.top),
            minOf(bounds.right,region.right), minOf(bounds.bottom,region.bottom))
        if (box.width <= 0 || box.height <= 0) return bounds.centerX to bounds.centerY
        val (x,y) = lastContact ?: return box.centerX to box.centerY
        return (box.centerX + x.coerceIn(box.left,box.right-1))/2 to (box.centerY + y.coerceIn(box.top,box.bottom-1))/2
    }

    companion object {
        private const val TAG = "vmharvest-session"
    }

    /** 最近一次观察到的画面文字。 */
    @Volatile
    var lastBlocks: List<OcrClient.Block> = emptyList()
        private set

    /** OCR 是否可用；关着的时候 observe() 返回空列表，只能靠坐标/按键。 */
    private val ocrEnabled: Boolean = !ocr.describe().startsWith("OCR=off")

    /** 参考分辨率（脚本里的坐标按这个算）。 */
    var width: Int = 720
        private set
    var height: Int = 1280
        private set

    /** 弹窗规则，进会话时由引擎塞进来。 */
    var dismissRules: List<DismissRule> = emptyList()

    /**
     * 视觉检测客户端，进会话时由引擎塞进来。
     *
     * 为 null = 这个 app 没配视觉（或没开）→ `detect` / `detect_tap` /
     * `vision_sequence` 步骤会如实报 `vision_not_configured`。
     * 和桌面 `session.vision` 的语义一致：**不静默成功**。
     */
    var vision: VisionClient? = null
    var recordProperty: (org.json.JSONObject,String)->Unit = { _,_ -> }

    /** 按键表（`keymap.<game>.json` 的 keys）；空表示没有这张表。 */
    var pressKeys: Map<String, String> = emptyMap()

    fun setReference(w: Int, h: Int) {
        width = w
        height = h
        channel.setReference(w, h)
    }

    fun stopped(): Boolean = shouldStop()

    fun ensureRunning() = checkCaptureActive(shouldStop)
    fun waitMs(ms: Long) = waitForCapture(ms, shouldStop)

    // --- 观察 -------------------------------------------------------------

    /** 截一张图并跑 OCR，更新 [lastBlocks]。 */
    fun observe(region: Rect? = null): List<OcrClient.Block> {
        val png = observationFrame()
        lastFrame = png
        ensureRunning()
        val blocks = if (!ocrEnabled) emptyList() else if (region == null) ocr.recognize(png) else {
            val image = requireNotNull(android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size))
            try {
                val l = region.left.coerceIn(0, image.width)
                val t = region.top.coerceIn(0, image.height)
                val r = region.right.coerceIn(l, image.width)
                val b = region.bottom.coerceIn(t, image.height)
                require(r > l && b > t) { "OCR 区域超出画面" }
                val crop = android.graphics.Bitmap.createBitmap(image, l, t, r-l, b-t)
                try {
                    val bytes = java.io.ByteArrayOutputStream().use { out ->
                        check(crop.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)); out.toByteArray()
                    }
                    ocr.recognize(bytes).map { it.copy(left=it.left+l, right=it.right+l, top=it.top+t, bottom=it.bottom+t) }
                } finally { if (crop !== image) crop.recycle() }
            } finally { image.recycle() }
        }
        lastBlocks = blocks
        return blocks
    }

    fun recognize(png: ByteArray): List<OcrClient.Block> = ocr.recognize(png)

    /** 最近一帧原始 PNG，`color` 判据要用。 */
    @Volatile
    internal var lastFrame: ByteArray? = null
        private set

    /**
     * 统计 `region` 里亮度 ≥ [threshold] 的像素占比；占比 ≤ [maxRatio] 算命中。
     *
     * 对齐桌面 `rules.py::bright_ratio`：复选框未勾选时框内是深色，
     * 勾选后被浅色填充，所以"框里亮不亮"比"平均什么颜色"更稳定
     * （后者会被大面积背景色稀释）。
     */
    private fun brightRatioHit(
        png: ByteArray?,
        region: Rect,
        threshold: Int,
        maxRatio: Float,
        target: Float?, tolerance: Float,
    ): Boolean {
        if (png == null) return false
        val bitmap = runCatching {
            android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size)
        }.getOrNull() ?: return false
        return try {
            val left = region.left.coerceIn(0, bitmap.width - 1)
            val top = region.top.coerceIn(0, bitmap.height - 1)
            val right = region.right.coerceIn(left + 1, bitmap.width)
            val bottom = region.bottom.coerceIn(top + 1, bitmap.height)
            val w = right - left
            val h = bottom - top
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, left, top, w, h)
            var bright = 0
            for (color in pixels) {
                // 亮度用整数近似（0.299R + 0.587G + 0.114B），不引入浮点开销
                val lum = (color shr 16 and 0xFF) * 299 +
                    (color shr 8 and 0xFF) * 587 +
                    (color and 0xFF) * 114
                if (lum / 1000 >= threshold) bright++
            }
            val ratio = bright.toFloat() / pixels.size
            if (target == null) ratio <= maxRatio else kotlin.math.abs(ratio - target) <= tolerance
        } catch (t: Throwable) {
            Log.w(TAG, "颜色判据失败，按未命中处理：${t.message}")
            false
        } finally {
            bitmap.recycle()
        }
    }

    fun find(match: Match): Pair<Int, Int>? = findIn(lastBlocks, match)

    /**
     * 在一帧既有的观察结果里定位。移植自 `Match.resolve()`：
     * 多候选取最靠上、再靠左的那个（文字排版的自上而下顺序）。
     */
    fun findIn(blocks: List<OcrClient.Block>, match: Match, forTap: Boolean = false): Pair<Int, Int>? {
        return when (match.by) {
            "coords" -> match.x to match.y
            "key" -> keymap[match.key]
            "press" -> null          // 按键没有屏幕坐标
            "id" -> null             // 手机端不做无障碍节点定位
            "color" -> {
                // 颜色判据：裁 region 统计亮像素占比，占比够小就算命中。
                // 命中时返回区域中心（供点击用），不命中返回 null。
                val region = match.region ?: return null
                val hit = brightRatioHit(lastFrame, region, match.brightness, match.brightRatioMax,
                    match.brightRatio, match.ratioTolerance)
                if (hit) region.centerX to region.centerY else null
            }
            "ocr" -> {
                val source = if (blocks.isEmpty() && lastBlocks.isNotEmpty()) lastBlocks else blocks
                val wanted = normalize(match.text)
                source.filter { block ->
                    // 区域判定用重叠而不是中心点，文本框边缘贴边时更稳
                    val regionOk = match.region?.let { r ->
                        Rect(block.left, block.top, block.right, block.bottom).intersects(r)
                    } ?: true
                    if (!regionOk) return@filter false
                    if (block.score < match.scoreMin) return@filter false
                    val haystack = normalize(block.text)
                    if (match.contains) haystack.contains(wanted) else haystack == wanted
                }.minWithOrNull(compareBy({ it.top }, { it.left }))
                    ?.let { if (forTap) landing(Rect(it.left,it.top,it.right,it.bottom), match.region)
                            else it.centerX to it.centerY }
            }
            else -> null
        }
    }

    /** 只查询不求证：画面里有没有这个东西。 */
    fun has(match: Match): Boolean = find(match) != null

    fun requireObservable(match: Match) {
        if (match.by == "ocr") check(ocrEnabled) { "配置了文字确认条件，当前 OCR 未启用" }
    }

    /**
     * 执行一条弹窗规则的动作。
     *
     * 对齐 `runner._dismiss_hit`：有动作就按动作做，没动作才点命中的文字。
     * 之前只能按 `match.by` 分支，「按 ESC 关弹窗」根本没地方表达。
     */
    fun applyDismiss(rule: DismissRule, hit: Pair<Int, Int>) {
        ensureRunning()
        when (val action = rule.action) {
            null -> channel.tap(hit.first, hit.second)
            is DismissAction.Press -> pressKey(action.key)
            is DismissAction.Key -> channel.key(action.name)
            is DismissAction.Tap -> channel.tap(action.x, action.y)
        }
    }

    /** 轮询等待某个东西出现。 */
    fun waitFor(match: Match, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !stopped()) {
            observe()
            if (find(match) != null) return true
            waitMs(800)
        }
        return false
    }

    // --- 动作 -------------------------------------------------------------

    fun tap(point: Pair<Int, Int>): Boolean {
        ensureRunning()
        return channel.tap(point.first, point.second).also { if (it) lastContact = point }
    }

    fun longPress(point: Pair<Int, Int>, durationMs: Int = 800): Boolean {
        ensureRunning()
        return channel.longPress(point.first, point.second, durationMs)
    }

    fun swipe(from: Pair<Int, Int>, to: Pair<Int, Int>, durationMs: Int): Boolean {
        ensureRunning()
        return channel.swipe(from.first, from.second, to.first, to.second, durationMs)
    }

    fun gesture(path: List<Pair<Pair<Int,Int>,Int>>) {
        ensureRunning()
        var point = path.first().first
        channel.motion("DOWN",point)
        try {
            waitMs(path.first().second.toLong())
            for ((next, hold) in path.drop(1)) {
                ensureRunning()
                point = next
                channel.motion("MOVE",point)
                waitMs(hold.toLong())
            }
        } finally { channel.motion("UP",point) }
    }

    fun key(code: String): Boolean {
        ensureRunning()
        return channel.key(code)
    }

    /**
     * 真实按键（`match.by="press"` 走这里）。
     *
     * 手机上按键就是 Android 键码，没有桌面版"键位通道"那层。
     *
     * **先查按键表**（`keymap.<game>.json` 的 `keys`）：`bag` → `b`。
     * 表里有这个动作就用表里的键；表里没有、或者整个表不存在时，
     * 才把 key 当成键名/单字符本身处理。
     *
     * 返回 false 表示这个键名映射不出来（调用方会退回 keymap 坐标）。
     */
    fun pressKey(name: String): Boolean {
        // 1) 命名映射：bag → b
        val mapped = pressKeys[name] ?: pressKeys[name.lowercase()]
        if (!mapped.isNullOrBlank()) {
            return sendMappedKey(mapped)
        }

        // 2) 没有映射表就按原值（保持老脚本行为不变）
        val lower = name.lowercase()
        val code = when (lower) {
            "esc", "escape" -> 111          // KEYCODE_ESCAPE
            "enter", "return" -> 66         // KEYCODE_ENTER
            "back" -> 4                     // KEYCODE_BACK
            "home" -> 3                     // KEYCODE_HOME
            "del", "delete" -> 67           // KEYCODE_DEL
            "tab" -> 61                     // KEYCODE_TAB
            "space" -> 62                   // KEYCODE_SPACE
            // 单个字母 / 数字：直接当键码发（A-Z、0-9）
            else -> singleCharKeyCode(lower)
        }
        if (code == null) {
            // 有按键表但这个动作不在表里：明确报错，别把动作名当键码发出去
            // （`bag` 这种名字发出去不会有任何效果，静默失败最难查）
            if (pressKeys.isNotEmpty()) {
                log("按键表里没有「$name」，无法发送；表里现有：${pressKeys.keys.sorted()}")
            }
            return false
        }
        ensureRunning()
        return channel.keyCode(code)
    }

    /** 表里的值 → 键码。支持单字符和少数命名键。 */
    private fun sendMappedKey(value: String): Boolean {
        val lower = value.lowercase()
        val code = when (lower) {
            "esc", "escape" -> 111
            "enter", "return" -> 66
            "back" -> 4
            "home" -> 3
            "tab" -> 61
            "space" -> 62
            else -> singleCharKeyCode(lower)
        } ?: return false
        ensureRunning()
        return channel.keyCode(code)
    }

    /** `a`~`z` → 29~54，`0`~`9` → 7~16；其它返回 null。 */
    private fun singleCharKeyCode(text: String): Int? {
        if (text.length != 1) return null
        val ch = text[0]
        return when {
            ch in 'a'..'z' -> 29 + (ch - 'a')
            ch in '0'..'9' -> 7 + (ch - '0')
            else -> null
        }
    }

    fun inputText(text: String) {
        ensureRunning()
        check(channel.inputText(text)) { "设备未接收文本输入" }
    }

    fun launch(packageName: String, activity: String) {
        ensureRunning()
        root.launch(packageName, activity)
    }

    fun screencap(): ByteArray {
        ensureRunning()
        return channel.screencap()
    }

    fun observationFrame(): ByteArray {
        val png = screencap()
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size, options)
        if (options.outWidth == width && options.outHeight == height) return png
        val raw = requireNotNull(android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size))
        try {
            val scaled = android.graphics.Bitmap.createScaledBitmap(raw, width, height, true)
            try {
                return java.io.ByteArrayOutputStream().use {
                    check(scaled.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                    it.toByteArray()
                }
            } finally { if (scaled !== raw) scaled.recycle() }
        } finally { raw.recycle() }
    }

    /** 等画面稳定：连续两帧大小接近（不跑 OCR）。 */
    fun settle() {
        var last = 0
        repeat(6) {
            val size = screencap().size
            if (last > 0 && size.coerceAtMost(last) * 10 >= last * 8) return
            last = size
            waitMs(300)
        }
    }

    private fun normalize(text: String): String =
        text.replace(Regex("\\s+"), "").lowercase()
}
