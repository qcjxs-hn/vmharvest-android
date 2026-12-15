package com.vmharvest.agent.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * 采集脚本的强类型模型——`flow.json`（vmharvest schema 2）的 Kotlin 侧表示。
 *
 * 移植自 `vmharvest/vmharvest/rules.py`。字段与校验规则保持一致，
 * 这样配置端（vmharvest-studio）产出的脚本在这里能原样解析。
 */

/** 矩形区域，坐标是参考分辨率下的像素。 */
data class Rect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    /** 两个矩形是否有交集（对齐 Python 版 `Rect.intersects`）。 */
    fun intersects(other: Rect): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    companion object {
        /** 解析 `[x1, y1, x2, y2]`。 */
        fun parse(array: JSONArray): Rect = Rect(
            array.optInt(0), array.optInt(1), array.optInt(2), array.optInt(3),
        )
    }
}

/**
 * 定位规则：怎么在画面上找到要点的东西。
 *
 * 五种 `by`：
 * - `ocr`   按文字找（用 OCR 结果）
 * - `coords` 直接给坐标
 * - `key`   查 keymap 里的命名坐标（如 `bag_entry`）
 * - `press` 发真实按键（只有模拟器/键位通道支持）
 * - `id`    按无障碍节点 resource-id 找（手机端不支持，按"找不到"处理）
 */
data class Match(
    val by: String,
    val text: String = "",
    val contains: Boolean = true,
    val region: Rect? = null,
    val scoreMin: Float = 0.6f,
    val x: Int = 0,
    val y: Int = 0,
    val resourceId: String = "",
    val key: String = "",
    // --- color 判据（对齐桌面 rules.py::bright_ratio）----------------------
    /** 亮度 ≥ 这个值的像素占比 ≤ [brightRatioMax] 时认为命中。 */
    val brightRatioMax: Float = 0.08f,
    val brightRatio: Float? = null,
    val ratioTolerance: Float = 0.12f,
    /** 亮度阈值（0~255）。 */
    val brightness: Int = 120,
) {
    companion object {
        private val KEY_NAME = Regex("[a-z][a-z0-9_]{0,47}")

        fun parse(json: JSONObject): Match {
            val by = json.optString("by").trim()
            val region = json.optJSONArray("region")?.let { Rect.parse(it) }
            return when (by) {
                "coords" -> Match("coords", region = region, x = json.optInt("x"), y = json.optInt("y"))
                "key" -> {
                    val key = json.optString("key").trim()
                    require(KEY_NAME.matches(key)) { "key 名字不合法：$key" }
                    Match("key", region = region, key = key)
                }
                "press" -> {
                    val key = json.optString("key").trim()
                    require(KEY_NAME.matches(key)) { "press 名字不合法：$key" }
                    Match("press", region = region, key = key)
                }
                "id" -> Match("id", region = region, resourceId = json.optString("resource_id").trim())
                "ocr" -> Match(
                    by = "ocr",
                    text = json.optString("text"),
                    contains = json.optBoolean("contains", true),
                    region = region,
                    scoreMin = json.optDouble("score_min", 0.6).toFloat(),
                )
                "color" -> {
                    // 颜色判据必须有区域，否则没法统计
                    require(region != null) { "color 判据需要 region" }
                    require(region.right > region.left && region.bottom > region.top) {
                        "color 的 region 非法：${region.left},${region.top},${region.right},${region.bottom}"
                    }
                    Match(
                        by = "color",
                        region = region,
                        brightRatio = if (json.has("bright_ratio")) json.getDouble("bright_ratio").toFloat() else null,
                        ratioTolerance = json.optDouble("ratio_tolerance", 0.12).toFloat(),
                        brightRatioMax = json.optDouble("bright_ratio_max", 0.08)
                            .toFloat().coerceIn(0f, 1f),
                        brightness = json.optInt("brightness", 120).coerceIn(0, 255),
                    )
                }
                else -> throw IllegalArgumentException("match.by 不支持：$by")
            }
        }
    }

    /** 给日志用的可读描述。 */
    fun label(): String = when (by) {
        "ocr" -> "文字「$text」"
        "key" -> "坐标键 $key"
        "press" -> "按键 $key"
        "coords" -> "坐标 ($x,$y)"
        else -> "节点 $resourceId"
    }
}

/**
 * 一步动作。移植自 `rules.py::Step`。
 *
 * 完整的 action 集合（与 vmharvest 一致）：
 * `tap` `long_press` `shot` `scroll_shots` `swipe` `swipe_to` `navigate`
 * `wait` `key` `input` `check` `launch` `home` `stop`
 *
 * 默认值全部对齐 `rules.py::Step` 的 dataclass 默认值——之前几处默认值
 * 被写成了别的数（`after_wait` 1.0 / `seconds` 0 / `max_steps` 4），
 * 会让脚本里省略字段的步骤跑出完全不同的节奏。
 */
data class Step(
    val name: String,
    val action: String,
    val match: Match? = null,
    val expect: Match? = null,
    val whenMatch: Match? = null,
    val key: String = "",
    val text: String = "",
    /**
     * `input` 步骤要填写的内容。
     *
     * 和 [text] 分开是因为 `overrides.value` 只能改"填什么"，不能顺手把
     * `match.text`（"要找哪个输入框"）也改掉——桌面版 `_apply_overrides`
     * 就是这么区分的。
     */
    val inputValue: String = "",
    val seconds: Double = 1.0,
    val afterWait: Double = 0.5,
    /** 单步定位超时（秒）。 */
    val timeout: Double = 10.0,
    val shotName: String = "",
    val shotRegions: ShotRegions = ShotRegions(),
    val category: String = "",
    val fromPoint: Pair<Int, Int>? = null,
    val toPoint: Pair<Int, Int>? = null,
    val durationMs: Int = 300,
    val reason: String = "",
    /** navigate 专用：按键序列（只能是 back / home）。 */
    val navKeys: List<String> = listOf("back"),
    val maxSteps: Int = 4,
    val onMissing: String = "retry",
    val retries: Int = 3,
    /** swipe_to 专用：方向 up/down/left/right 与距离（占屏比例）。 */
    val direction: String = "up",
    val distance: Double = 0.5,
    /** scroll_shots 专用。 */
    val scrollMax: Int = 4,
    val scrollSame: Int = 2,
    val listRegion: Rect? = null,
    val itemRegion: Rect? = null,
    val firstItemRegion: Rect? = null,
    val continueColors: List<Int> = emptyList(),
    val endMarker: List<Triple<Int, Int, Int>> = emptyList(),
    /**
     * 点击点相对识别结果中心的位移（流程项 `overrides.offset`）。
     *
     * 典型用法：识别「我已详细阅读并同意」这段文字，再往左挪到复选框上。
     * 对齐桌面 `Step.offset`。
     */
    val offset: Pair<Int, Int>? = null,
    // --- branch 专用（对齐 runner.py::_run_branch）-----------------------
    /** 命中 [`match`] 后依次执行的内联子步骤。 */
    val thenSteps: List<Step> = emptyList(),
    /** 没命中时依次执行的内联子步骤。 */
    val elseSteps: List<Step> = emptyList(),
    /** 跑完子步骤后跳回本积木里名为该名字的步骤重新开始。 */
    val jumpTo: String = "",
    /** 命中后跳到流程里名为该名字的项继续（真 if）。 */
    val thenTo: String = "",
    /** 没命中后跳到流程里名为该名字的项继续（真 else）。 */
    val elseTo: String = "",
    /** `jump_to` 的次数上限，防死循环。 */
    val maxLoops: Int = 3,
    /**
     * 这一步来自哪个积木（展开时填）。
     *
     * 分支跳转的第三级匹配要用：studio 导出流程项没配 `label` 时只写积木名，
     * 展开后步骤名是积木内部的原子名，既不含积木 key 也不含 label，
     * 没有这一级指向这种流程项的跳转会全部落空。
     */
    val originBlock: String = "",
    val unless: Match? = null,
    val imageGroup: String = "",
    val fallbackText: String = "",
    val confirmAttempts: Int = 0,
    // --- 视觉检测（对齐 vmharvest/rules.py 的 detect / detect_tap）---------
    /**
     * `detect` / `detect_tap` 要找的类别名，对应模型清单里的 `labels`。
     *
     * 空 = 任何类别都算命中。注意它是**步骤顶层字段**，不是 `match`——
     * 视觉检测不做文字匹配，写成 match 引擎和 app 都不认。
     */
    val detectLabel: String = "",
    /** 只看画面哪一块；null = 整屏。 */
    val detectRegion: Rect? = null,
    // --- 有序多点（对齐 runner.py::_run_vision_sequence）------------------
    /** `vision_sequence` 跑哪种任务，目前只有 `ordered_match`。 */
    val visionTask: String = "ordered_match",
    /** 两个点之间等多久：第一下点完界面要反应，太快会打在还没换好的一屏上。 */
    val perPointWait: Double = 0.35,
    val stage: String = "",
    val stageRoute: String = "auto",
    val options: JSONObject? = null,
    val explicitAfterWait: Boolean = false,
    val explicitRetries: Boolean = false,
    val dynamicField: String = "",
    val scanSkip: List<Rect> = emptyList(),
    val scanMaxScroll: Int = 3,
    val afterText: String = "",

) {
    fun withScroll(json: JSONObject): Step {
        fun region(key: String, previous: Rect?) =
            if (json.has(key)) json.optJSONArray(key)?.let(Rect::parse) else previous
        val colors = json.optJSONArray("continue_colors")
        val marker = json.optJSONArray("end_marker")
        val next = copy(
            fromPoint = json.optJSONArray("from")?.let { it.getInt(0) to it.getInt(1) } ?: fromPoint,
            toPoint = json.optJSONArray("to")?.let { it.getInt(0) to it.getInt(1) } ?: toPoint,
            durationMs = json.optInt("duration_ms", durationMs),
            shotName = json.optString("file", shotName),
            scrollMax = json.optInt("max", scrollMax), scrollSame = json.optInt("same", scrollSame),
            listRegion = region("list_region", listRegion), itemRegion = region("item_region", itemRegion),
            firstItemRegion = region("first_item_region", firstItemRegion),
            continueColors = colors?.let { arr -> (0 until arr.length()).map { rgb(arr.getString(it)) } } ?: continueColors,
            endMarker = marker?.let { arr -> (0 until arr.length()).map { i ->
                val p = arr.getJSONArray(i)
                Triple(p.getInt(0), p.getInt(1), rgb(p.getString(2)))
            } } ?: endMarker,
        )
        require(next.scrollMax in 1..20 && next.scrollSame in 1..next.scrollMax)
        require(next.shotName.contains("{n}") && next.shotName.replace("{n}", "1").matches(Regex("[A-Za-z0-9_.-]+[.]png")))
        require(next.endMarker.isEmpty() || (next.endMarker.size in 4..36 &&
            next.endMarker.all { (x, y, _) -> x in 0..64 && y in 0..64 }))
        return next
    }

    private fun rgb(text: String): Int {
        require(text.matches(Regex("#[0-9a-fA-F]{6}")))
        return text.drop(1).toInt(16)
    }

    fun reportsStage(): Boolean = action == "report_stage" ||
        thenSteps.any { it.reportsStage() } || elseSteps.any { it.reportsStage() }

    /** 这一步会产出的文件名（滚动截图按 max 展开）。 */
    fun shotTemplates(): List<String> = when (action) {
        "scroll_shots" -> (1..maxOf(1, scrollMax)).map { shotName.replace("{n}", pad(it)) }
        "shot" -> listOf(shotName)
        else -> emptyList()
    }

    /** `file` 里的 `{n}` 用两位补零，和桌面版 `format(n=1)` 的产物名一致。 */
    private fun pad(n: Int): String = n.toString().padStart(2, '0')

    companion object {
        fun parse(json: JSONObject): Step {
            val action = json.optString("action").trim()
            val name = json.optString("name").ifBlank { action }
            val step = Step(
                name = name,
                action = action,
                options = json.optJSONObject("options"),
                explicitAfterWait = json.has("after_wait"),
                explicitRetries = json.has("retries"),
                dynamicField = json.optJSONObject("dynamic")?.optString("field").orEmpty(),
                scanSkip = json.optJSONArray("skip")?.let(ShotRegions::rectangles) ?: emptyList(),
                scanMaxScroll = json.optInt("max_scroll", 3),
                afterText = json.optString("after_text"),
                stage = json.optString("stage").trim(),
                stageRoute = json.optString("stage_route", "auto"),
                match = json.optJSONObject("match")?.let { Match.parse(it) },
                expect = json.optJSONObject("expect")?.let { Match.parse(it) },
                whenMatch = json.optJSONObject("when")?.let { Match.parse(it) },
                unless = json.optJSONObject("unless")?.let { Match.parse(it) },
                imageGroup = json.optString("image_group").trim(),
                fallbackText = json.optString("fallback_text").trim(),
                key = json.optString("key"),
                text = json.optString("text"),
                // input 的填写内容也接受 text（老写法），新写法用 value
                inputValue = json.optString("value").ifBlank { json.optString("text") },
                seconds = json.optDouble("seconds", 1.0),
                afterWait = json.optDouble("after_wait", 0.5),
                timeout = json.optDouble("timeout", if (action == "wait_code") 120.0 else if (action == "scan_tap") 30.0 else 10.0),
                shotName = json.optString("file"),
                shotRegions = ShotRegions.parse(json),
                category = json.optString("category"),
                fromPoint = json.optJSONArray("from")?.let { it.optInt(0) to it.optInt(1) },
                toPoint = json.optJSONArray("to")?.let { it.optInt(0) to it.optInt(1) },
                durationMs = json.optInt("duration_ms", 300),
                reason = json.optString("reason"),
                navKeys = json.optJSONArray("keys")?.let { arr ->
                    (0 until arr.length()).map { arr.optString(it) }
                } ?: listOf("back"),
                maxSteps = json.optInt("max_steps", 4),
                onMissing = json.optString("on_missing", "retry"),
                retries = json.optInt("retries", 3),
                direction = json.optString("direction", "up").lowercase(),
                distance = json.optDouble("distance", 0.5),
                scrollMax = json.optInt("max", 4),
                scrollSame = json.optInt("same", 2),
                offset = json.optJSONArray("offset")?.let { it.optInt(0) to it.optInt(1) },
                // branch：子步骤是内联的，递归解析
                thenSteps = parseStepArray(json.optJSONArray("then") ?: json.optJSONArray("then_steps")),
                elseSteps = parseStepArray(json.optJSONArray("else") ?: json.optJSONArray("else_steps")),
                jumpTo = json.optString("jump_to").trim(),
                thenTo = json.optString("then_to").trim(),
                elseTo = json.optString("else_to").trim(),
                maxLoops = json.optInt("max_loops", 3).coerceAtLeast(1),
                // 视觉检测：label / region 是步骤顶层字段（不是 match）
                detectLabel = json.optString("label").trim(),
                detectRegion = json.optJSONArray("region")?.let { arr ->
                    if (arr.length() < 4) null else {
                        val rect = Rect(arr.optInt(0), arr.optInt(1),
                                        arr.optInt(2), arr.optInt(3))
                        // 和桌面 parse_rect 一致：右<=左 或 下<=上 视为写错，
                        // 当"没限定区域"处理，别用一个翻转的框去筛
                        rect.takeIf { it.right > it.left && it.bottom > it.top }
                    }
                },
                visionTask = json.optString("task").trim().ifBlank { "ordered_match" },
                perPointWait = json.optDouble("per_point_wait", 0.35)
                    .takeIf { !it.isNaN() }?.coerceIn(0.0, 5.0) ?: 0.35,
            )
            // 文件名兜底，与 rules.py 一致：普通截图取 name.png，连拍取 name_{n}.png
            val shotName = step.shotName.ifBlank {
                when (action) {
                    "shot" -> "$name.png"
                    "scroll_shots" -> "${name}_{n}.png"
                    else -> ""
                }
            }
            if (action == "scan_tap") {
                require(step.match?.by == "ocr" && step.match.region != null && step.match.text.isNotBlank()) {
                    "scan_tap 需要 OCR match、region 和目标文字"
                }
                require((step.fromPoint == null) == (step.toPoint == null)) { "scan_tap 的 from/to 必须一起提供" }
                require(step.scanMaxScroll in 1..20) { "max_scroll 必须在 1~20" }
                require(!json.has("wheel") || json.optInt("wheel") == 0) { "Android scan_tap 翻页请使用 from/to 滑动" }
            }
            if (action == "input_by_ocr") require(step.match?.by == "ocr") { "input_by_ocr 需要 OCR match" }
            require(step.timeout.isFinite() && step.timeout >= 0 && step.afterWait.isFinite() && step.afterWait >= 0) {
                "步骤 timeout/after_wait 必须为非负有限数"
            }
            val named = step.copy(shotName = shotName)
            return if (action == "scroll_shots") named.withScroll(json) else named
        }

        /** 解析 `then_steps` / `else_steps` 这类内联子步骤数组。 */
        private fun parseStepArray(array: JSONArray?): List<Step> {
            if (array == null) return emptyList()
            return (0 until array.length()).map { i -> parse(array.getJSONObject(i)) }
        }
    }
}

/** 游戏元信息。 */
data class GameSpec(
    val key: String,
    val name: String,
    val packageName: String,
    val activity: String,
    val width: Int,
    val height: Int,
) {
    companion object {
        fun parse(json: JSONObject): GameSpec = GameSpec(
            key = json.optString("key"),
            name = json.optString("name"),
            packageName = json.optString("package"),
            activity = json.optString("activity"),
            width = json.optInt("width", 720),
            height = json.optInt("height", 1280),
        )
    }
}
