package com.vmharvest.agent.engine

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 脚本解析与展开。移植自 `vmharvest/vmharvest/blocks.py` + `flows.py`。
 *
 * 积木（blocks）是可复用的动作组，流程（flows）是积木的有序组合，
 * 通过 `@core` 引用片段（fragments）。展开后得到一串扁平 [Step]，
 * 引擎只认这个扁平列表。
 *
 * 展开规则严格对齐 `blocks.py::_expand_one`：
 * 1. 先展开积木自己的 `use` 依赖（前置积木）；
 * 2. 带上本积木的 `steps`；
 * 3. 有 `requires` 时在**最前面**插一步 `check`（`on_missing=skip`）；
 * 4. 积木有 `file` 时在**最后面**补一步 `shot`（文件名用积木的 `file`）；
 *    没有 `file` 但有 `expect` 时补一步 `check` 终判（`on_missing=skip`）。
 *
 * 第 3、4 步以前被漏掉了——脚本作者把"截哪张图"写在积木级 `file` 上，
 * 引擎只展开 `steps` 就永远不产图。
 */
class Script private constructor(
    val game: GameSpec,
    /** 命名键位 → 参考分辨率下的坐标。 */
    val keymap: Map<String, Pair<Int, Int>>,
    /** 进游戏的推进序列（点「踏入仙途」「登录」这类）。 */
    val advance: List<AdvanceRule>,
    /** 挡路弹窗，命中就点掉（含 press/key/tap 动作）。 */
    val dismiss: List<DismissRule>,
    /** 突发失败兜底规则，按顺序第一条命中就执行。 */
    val failureRules: List<FailureRule>,
    /** `launch.json` 的启动配置；没有该文件就是 null，走今天的行为。 */
    val launch: LaunchConfig?,
    private val blocks: Map<String, BlockDef>,
    private val flows: Map<String, FlowDef>,
    private val fragments: Map<String, List<FlowItem>>,
    val ocr: JSONObject?,
    /** 这两个文件的来源，展示/排查用。 */
    val sources: Sources = Sources(),
    /**
     * `keymap.<game>.json` 的按键表：动作名 → 要发的按键（如 `bag` → `b`）。
     *
     * 空表示没有这份文件，`by:"press"` 的行为保持不变（把 key 原样发出去）。
     */
    val pressKeys: Map<String, String> = emptyMap(),
    /**
     * 脚本要求的输入注入方式（`input.mode`）。
     *
     * `shell` / `uinput` / `sendevent` / `auto`，由 studio 侧选择。
     * 认不出的值按 AUTO 处理，**不报错**——多一个不认识的值不该让流程起不来。
     */
    val inputMode: InputMode = InputMode.AUTO,
    val paceLevel: Int = 0,
    val interaction: Interaction = Interaction(),
    val speed: SpeedSpec = SpeedSpec(),
    private val declaredFlow: String = "",

) {

    /** 各段数据分别来自哪个文件。 */
    data class Sources(
        val dismiss: String = "flow.json",
        val failure: String = "flow.json",
        val launch: String = "无",
    ) {
        fun describe(): String =
            "弹窗=${dismiss}；失败规则=${failure}；启动=${launch}"
    }

    /**
     * `launch.json`（可选）。手机上只用到其中一部分字段，见 [LaunchConfig]。
     */
    data class LaunchConfig(
        /** 要开的入口名单，按顺序逐个 OCR 包含匹配后点击。 */
        val slots: List<String> = emptyList(),
        val clickLauncher: Boolean = true,
        val checkAfterClick: Boolean = true,
        val launchTimeoutSeconds: Double = 120.0,
        /** 原始 click_mode 值，仅用于日志；手机上没有等价物。 */
        val clickMode: String = "auto",
    ) {
        companion object {
            fun parse(json: JSONObject): LaunchConfig {
                val section = json.optJSONObject("launch") ?: JSONObject()
                val slots = mutableListOf<String>()
                section.optJSONArray("slots")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val text = arr.optString(i).trim()
                        if (text.isNotEmpty()) slots.add(text)
                    }
                }
                return LaunchConfig(
                    slots = slots,
                    clickLauncher = section.optBoolean("click_launcher", true),
                    checkAfterClick = section.optBoolean("check_after_click", true),
                    launchTimeoutSeconds = section.optDouble("launch_timeout_s", 120.0)
                        .takeIf { it > 0 } ?: 120.0,
                    clickMode = section.optString("click_mode", "auto").trim().ifBlank { "auto" },
                )
            }
        }
    }

    companion object {
        private const val TAG = "vmharvest-script"

        /** 流程项能覆盖的**全部**参数名（白名单外的直接拒绝，不静默忽略）。 */
        private val OVERRIDE_FIELDS = setOf(
            "options", "scroll", "steps",
            "text", "region", "score_min", "contains", "timeout", "after_wait",
            "stage", "stage_route", "offset", "value", "file", "duration_ms", "seconds", "key", "masks", "crop",
        )

        /**
         * 每个动作允许被哪些参数覆盖。照抄 `blocks.py::OVERRIDABLE`。
         *
         * 核心边界：**只改参数，不能改动作**。把 `text` 覆盖到 `swipe` 上是配置错误。
         */
        private val OVERRIDABLE: Map<String, Set<String>> = CollectionOps.actions.associateWith { setOf("options") } + mapOf(
            "tap" to setOf("text", "region", "score_min", "contains", "timeout", "after_wait", "offset", "key"),
            "long_press" to setOf("text", "region", "score_min", "contains", "timeout", "after_wait", "offset"),
            "check" to setOf("text", "region", "score_min", "contains", "timeout", "offset"),
            "shot" to setOf("text", "region", "score_min", "contains", "timeout", "file", "masks", "crop"),
            "scroll_shots" to setOf("scroll", "after_wait"),
            "swipe" to setOf("duration_ms", "after_wait"),
            "swipe_to" to setOf("duration_ms", "after_wait"),
            "report_stage" to setOf("stage", "stage_route"),
            "wait" to setOf("seconds"),
            "key" to setOf("key", "after_wait"),
            "input" to setOf("value", "timeout", "after_wait"),
            "scan_tap" to setOf("text", "region", "score_min", "contains", "timeout", "after_wait", "offset"),
            "wait_code" to setOf("timeout"),
            "input_by_ocr" to setOf(
                "text", "region", "score_min", "contains", "timeout", "after_wait", "offset", "value",
            ),
        )

        /** `failure.json` / `launch.json` 要求的 schema；不认识就整个忽略。 */
        private const val SUPPORTED_SIDECAR_SCHEMA = 1

        /**
         * 解析脚本。
         *
         * @param flowText `flow.json` 原文
         * @param failureText `failure.json` 原文（可选）
         * @param launchText `launch.json` 原文（可选）
         */
        fun parse(
            flowText: String,
            failureText: String? = null,
            launchText: String? = null,
            keymapText: String? = null,
        ): Script {
            val root = JSONObject(flowText)
            val game = GameSpec.parse(root.getJSONObject("game"))

            val keymap = mutableMapOf<String, Pair<Int, Int>>()
            root.optJSONObject("keymap")?.let { obj ->
                obj.keys().asSequence().toList().forEach { key ->
                    val arr = obj.optJSONArray(key) ?: return@forEach
                    if (arr.length() >= 2) keymap[key] = arr.optInt(0) to arr.optInt(1)
                }
            }

            val python = com.vmharvest.agent.PythonFlowPackage.descriptors(root)
            val display = root.optJSONObject("flows") ?: JSONObject().also { root.put("flows", it) }
            python.keys().forEach { key -> if (!display.has(key)) display.put(key, JSONObject().put("blocks", JSONArray())) }
            val blocks = mutableMapOf<String, BlockDef>()
            root.optJSONObject("blocks")?.let { obj ->
                obj.keys().asSequence().toList().forEach { key ->
                    val item = obj.optJSONObject(key) ?: return@forEach
                    blocks[key] = BlockDef.parse(key, item)
                }
            }

            val flows = mutableMapOf<String, FlowDef>()
            root.optJSONObject("flows")?.let { obj ->
                obj.keys().asSequence().toList().forEach { key ->
                    val item = obj.optJSONObject(key) ?: return@forEach
                    flows[key] = FlowDef.parse(key, item)
                }
            }

            val fragments = mutableMapOf<String, List<FlowItem>>()
            root.optJSONObject("fragments")?.let { obj ->
                obj.keys().asSequence().toList().forEach { key ->
                    val arr = obj.optJSONArray(key) ?: return@forEach
                    fragments[key] = (0 until arr.length()).flatMap { FlowItem.parse(arr.get(it)) }
                }
            }

            // --- 可选的 failure.json / launch.json ------------------------
            // 优先级：failure.json > flow.json 的同名段（需求书 §4.2）。
            // 文件缺失、schema 不认、解析炸了，一律退回 flow.json，不打挂任务。
            val failureSidecar = parseSidecar(failureText, "failure.json")
            val launchSidecar = parseSidecar(launchText, "launch.json")

            val dismiss = when {
                failureSidecar?.has("dismiss") == true ->
                    parseDismissRules(failureSidecar.optJSONArray("dismiss"), "failure.json.dismiss")
                else -> parseDismissRules(root.optJSONArray("dismiss"), "dismiss")
            }
            val failureSource = when {
                failureSidecar?.has("dismiss") == true -> "failure.json"
                else -> "flow.json"
            }

            val failureRules = when {
                failureSidecar?.optJSONObject("failure") != null ->
                    parseFailureRules(failureSidecar.optJSONObject("failure"))
                else -> parseFailureRules(root.optJSONObject("failure"))
            }
            val ruleSource = when {
                failureSidecar?.optJSONObject("failure") != null -> "failure.json"
                root.optJSONObject("failure") != null -> "flow.json"
                else -> "无"
            }

            return Script(
                game = game,
                keymap = keymap,
                advance = parseAdvance(root.optJSONArray("advance")),
                dismiss = dismiss,
                failureRules = failureRules,
                launch = launchSidecar?.let {
                    runCatching { parseLaunchConfig(it) }
                        .onFailure { e -> Log.w(TAG, "launch.json 解析失败，忽略：${e.message}") }
                        .getOrNull()
                },
                blocks = blocks,
                flows = flows,
                fragments = fragments,
                ocr = root.optJSONObject("ocr")
                    ?: root.optJSONObject("runtime")?.optJSONObject("ocr"),
                sources = Sources(
                    dismiss = if (dismiss.isEmpty()) "$failureSource（无规则）" else failureSource,
                    failure = ruleSource,
                    launch = if (launchSidecar != null) "launch.json" else "无",
                ),
                pressKeys = parsePressKeys(keymapText),
                inputMode = parseInputMode(root),
                paceLevel = parsePaceLevel(root),
                interaction = Interaction.parse(root.optJSONObject("input")),
                speed = SpeedSpec.parse(root.opt("speed")),
                declaredFlow = root.optString("flow").trim(),
            )
        }

        private fun parsePaceLevel(root: JSONObject): Int {
            val input = root.optJSONObject("input") ?: return 0
            if (!input.has("pace_level")) return 0
            val value = when (val raw = input.opt("pace_level")) {
                is Int -> raw.toLong()
                is Long -> raw
                else -> -1L
            }
            require(value in 0L..20L) {
                "input.pace_level 必须是 0 到 20 的整数"
            }
            return value.toInt()
        }

        /**
         * 解析脚本要求的输入通道。
         *
         * **层级要认清**：studio 的 `input` 段装的是两套互不相干的东西
         * （见 `studio/model.py::InputSetting`）：
         *
         * ```json
         * "input": {"mode": "send", "lock_cursor": true,
         *           "android": {"mode": "sendevent"}}
         * ```
         *
         * - `input.mode` = **桌面端**点击方式（`auto` / `send` / `post`），
         *   讲的是 Win32 SendInput 还是 PostMessage，和手机无关；
         * - `input.android.mode` = **app** 该用哪条注入通道
         *   （`auto` / `shell` / `sendevent` / `uinput`）。
         *
         * 早先的实现直接读 `input.mode`，于是设备上这份
         * `{"mode":"send", "lock_cursor":true}` 被当作"认不出的值"静默降级成
         * auto——看着能跑，实际从来没用上脚本要的通道。
         *
         * 没写 `android` 段时按 AUTO（这也是 studio 的默认：默认不写出去，
         * 老脚本保持原文不变）。
         */
        private fun parseInputMode(root: JSONObject): InputMode {
            val section = root.optJSONObject("input") ?: return InputMode.AUTO
            val android = section.optJSONObject("android")
            val arm = android ?: section
            val raw = arm.optString("mode").trim()
            if (raw.isEmpty()) return InputMode.AUTO
            if (InputMode.isDesktopOnly(raw)) {
                // 只有桌面值可选 → 这份脚本没指定 app 通道，用默认。
                // send/post 是正常取值，不报 warning。
                return InputMode.AUTO
            }
            val mode = InputMode.of(raw)
            if (mode == null) {
                Log.w(TAG, "input.android.mode=$raw 不认识，按 auto 处理")
                return InputMode.AUTO
            }
            return mode
        }

        /**
         * 解析 `keymap.<game>.json` 的按键表。
         *
         * ```json
         * {"game":"mhxzx","keys":{"bag":"b"},"labels":{"bag":"背包"}}
         * ```
         *
         * 缺失/坏掉都只是返回空表——**没有这张表时行为必须和今天完全一样**。
         */
        private fun parsePressKeys(text: String?): Map<String, String> {
            if (text.isNullOrBlank()) return emptyMap()
            val json = runCatching { JSONObject(text) }.getOrElse { e ->
                Log.w(TAG, "keymap 文件不是合法 JSON，已忽略：${e.message}")
                return emptyMap()
            }
            val keys = json.optJSONObject("keys") ?: return emptyMap()
            val out = mutableMapOf<String, String>()
            keys.keys().asSequence().toList().forEach { name ->
                val value = keys.optString(name).trim()
                if (value.isNotEmpty()) out[name] = value
            }
            if (out.isNotEmpty()) Log.i(TAG, "按键表已加载：${out.size} 项")
            return out
        }

        private fun parseLaunchConfig(json: JSONObject): LaunchConfig = LaunchConfig.parse(json)

        /**
         * 读一份可选附属文件。**任何问题都只记日志并返回 null**——
         * 这两个文件是可选增强，不能让采集起不来。
         */
        private fun parseSidecar(text: String?, name: String): JSONObject? {
            if (text.isNullOrBlank()) return null
            val json = runCatching { JSONObject(text) }.getOrElse { e ->
                Log.w(TAG, "$name 不是合法 JSON，已忽略：${e.message}")
                return null
            }
            val schema = json.optInt("schema", -1)
            if (schema != SUPPORTED_SIDECAR_SCHEMA) {
                Log.w(TAG, "$name 的 schema=$schema 不受支持，已忽略")
                return null
            }
            return json
        }

        /** `[{match:{...}, offset:[dx,dy]}]`——offset 是相对文字框中心的位移。 */
        private fun parseAdvance(array: JSONArray?): List<AdvanceRule> {
            if (array == null) return emptyList()
            return (0 until array.length()).mapNotNull { i ->
                val item = array.optJSONObject(i) ?: return@mapNotNull null
                val matchObj = item.optJSONObject("match") ?: item
                val match = runCatching { Match.parse(matchObj) }.getOrNull() ?: return@mapNotNull null
                val offset = item.optJSONArray("offset")?.let { it.optInt(0) to it.optInt(1) } ?: (0 to 0)
                AdvanceRule(match, offset)
            }
        }
    }

    /** 一条推进规则：认到哪段文字，就点它的中心加一个偏移。 */
    data class AdvanceRule(val match: Match, val offset: Pair<Int, Int>) {
        fun label(): String = match.label()
    }

    /** 可选的流程名列表。 */
    fun flowNames(): List<String> = flows.keys.toList()

    /**
     * 默认流程。
     *
     * 显式 flow 优先，其次 full；不自动执行第一个草稿流程。
     * 声明不存在的默认流程会报错，不静默改跑其它流程。
     */
    fun defaultFlowName(): String = when {
        declaredFlow.isNotEmpty() -> declaredFlow.also { require(it in flows) { "默认流程不存在：$it" } }
        flows.containsKey("full") -> "full"
        else -> ""
    }

    /**
     * 把流程展开成扁平的步骤列表。
     *
     * 对齐 `blocks.py::BlockLibrary.expand` + `flows.py::_apply`：
     * 1. `@core` 形式引用片段 → 展开
     * 2. 每个流程项 → [_expandOne]，套用该项自己的 `overrides`
     * 3. 对象形式 `{block:"xxx", disabled:true}` → **禁用前面最近同名的项**，
     *    本身不产生步骤（不是简单地"丢掉自己"）
     */
    fun stepsOf(flowName: String): List<Step> {
        val flow = flows[flowName] ?: return emptyList()
        val calls = applyDisabled(flow.items)
        val flattened = mutableListOf<Step>()
        for (call in calls) {
            flattened.addAll(expandCall(call))
        }
        return flattened
    }

    /**
     * `disabled: true` 的语义：把**前面最近的一个同名项**标记为禁用。
     *
     * 桌面 `flows.py::_apply` 就是这样。之前 app 直接把自己丢掉，
     * 于是 `["open_bag", {block:"open_bag",disabled:true}, "close_bag"]`
     * 在手机上会跑成 `open_bag, close_bag`（多开一次背包），
     * 桌面却是 `close_bag`。
     */
    private fun applyDisabled(items: List<FlowItem>): List<FlowItem> {
        val out = mutableListOf<FlowItem>()
        for (item in expandFragments(items)) {
            if (item.disabled) {
                // 从后往前找第一个同名且未禁用的
                for (i in out.indices.reversed()) {
                    if (out[i].block == item.block && !out[i].disabled) {
                        out[i] = out[i].copy(disabled = true)
                        break
                    }
                }
                continue
            }
            out.add(item)
        }
        return out.filterNot { it.disabled }
    }

    /** `@core` 这类片段引用就地展开成真实的流程项。 */
    private fun expandFragments(items: List<FlowItem>, parents: Set<String> = emptySet()): List<FlowItem> = items.flatMap { item ->
        if (item.block.startsWith("@")) {
            val fragName = item.block.substring(1)
            require(fragName !in parents) { "循环片段 @$fragName" }
            expandFragments(fragments[fragName].orEmpty(), parents + fragName)
        } else {
            listOf(item)
        }
    }

    /** 一个流程项 → 步骤，并套用它的 `overrides`。 */
    private fun expandCall(call: FlowItem): List<Step> {
        // 步骤序号只数积木定义中的步骤，不包含 use 前置、确认和自动截图。
        val stageFields = setOf("stage", "stage_route")
        val expanded = expandOne(call.block, call.label, call.file, call.shotRegions,
            call.overrides.filterKeys { it in stageFields || it == "steps" })
        val flat = call.overrides - stageFields - "steps"
        val body = if (flat.isEmpty()) expanded else overrideSteps(call.copy(overrides = flat), expanded)
        val tapIndex = body.indexOfFirst { it.action == "tap" && it.match?.by == "ocr" }
        require(call.fallbackText.isEmpty() || tapIndex >= 0) { "备用文字需要 OCR 点击步骤" }
        val configured = body.mapIndexed { index, step ->
            step.copy(
                dynamicField = call.dynamicField.ifBlank { step.dynamicField },
                whenMatch = if (index == 0) call.whenMatch ?: step.whenMatch else step.whenMatch,
                unless = call.unless.takeIf { call.attempts == 1 } ?: step.unless,
                fallbackText = if (index == tapIndex) call.fallbackText.ifBlank { step.fallbackText } else step.fallbackText,
                imageGroup = call.imageGroup.ifBlank { step.imageGroup },
                name = if (body.size == 1 && call.label.isNotBlank()) call.label else step.name,
            )
        }
        if (call.attempts == 1) return configured
        val key = configured.singleOrNull()
        require(call.attempts in 2..20 && call.unless != null && key != null &&
            (key.action == "key" || key.action == "tap" && key.match?.by == "press")) {
            "多次按键需要单步按键和停止条件 unless"
        }
        var rest = emptyList<Step>()
        for (attempt in call.attempts downTo 1) {
            rest = listOf(Step(name = "${key.name}（$attempt/${call.attempts}）", action = "branch",
                match = call.unless, elseSteps = listOf(key) + rest, originBlock = call.block))
        }
        return listOf(rest.single().copy(confirmAttempts = call.attempts))
    }

    /** 单个积木 → 步骤。对齐 `blocks.py::_expand_one`。 */
    private fun expandOne(
        name: String,
        label: String = "",
        file: String = "",
        shotRegions: ShotRegions = ShotRegions(),
        stepOverrides: Map<String, Any?> = emptyMap(),
    ): List<Step> {
        val block = blocks[name] ?: run {
            Log.w(TAG, "流程引用了不存在的积木：$name")
            return emptyList()
        }
        val displayLabel = label.ifBlank { block.label.ifBlank { block.name } }
        val requires = block.requires ?: block.callWhen

        val steps = mutableListOf<Step>()
        // 1) 前置积木（有自己的 overrides 吗？没有——overrides 只作用于本项）
        if (block.use.isNotBlank()) steps.addAll(expandOne(block.use))

        // 2) 本体积木的步骤；requires 且首步没有 when 时插入一条"检查"
        val body = block.steps.toMutableList()
        if (stepOverrides.containsKey("steps")) {
            val groups = stepOverrides["steps"] as? JSONObject ?: error("overrides.steps 必须是对象")
            for (key in groups.keys()) {
                val index = key.toIntOrNull()
                require(index != null && index in 1..body.size) { "积木 $name 没有第 $key 步" }
                val group = groups.optJSONObject(key) ?: error("第 $key 步的参数必须是对象")
                val changes = group.keys().asSequence().associateWith { group.opt(it) }
                body[index - 1] = overrideSteps(FlowItem(name, overrides = changes), listOf(body[index - 1])).single()
            }
        }
        val stageFields = stepOverrides - "steps"
        if (stageFields.isNotEmpty()) {
            val index = body.indexOfFirst { it.action == "report_stage" }
            require(index >= 0) { "积木 $name 没有上报阶段步骤" }
            body[index] = overrideSteps(FlowItem(name, overrides = stageFields), listOf(body[index])).single()
        }
        if (requires != null && (body.isEmpty() || body[0].whenMatch == null)) {
            body.add(
                0,
                Step(
                    name = "$displayLabel-检查",
                    action = "check",
                    match = requires,
                    timeout = 8.0,
                    onMissing = "skip",
                ),
            )
        }
        steps.addAll(body)

        // 3) 产图：积木级 file 决定文件名（流程项 call.file 覆盖它）
        val shotFile = file.ifBlank { block.file }
        if (shotFile.isNotBlank()) {
            val confirm = block.expect ?: requires ?: body.firstOrNull()?.match
            steps.add(
                Step(
                    name = displayLabel,
                    action = "shot",
                    match = confirm,
                    shotName = shotFile,
                    shotRegions = shotRegions.withDefaults(block.shotRegions),
                    timeout = 10.0,
                    onMissing = "skip",
                    afterWait = 0.5,
                ),
            )
        } else if (block.expect != null) {
            steps.add(
                Step(
                    name = "$displayLabel-确认",
                    action = "check",
                    match = block.expect,
                    timeout = 8.0,
                    onMissing = "skip",
                ),
            )
        }
        // 记下来源积木，分支跳转的第三级匹配要用
        return steps.map { it.copy(originBlock = name) }
    }

    /**
     * 把流程项的 `overrides` 落到**本次展开出来的副本**上。
     *
     * 对齐 `blocks.py::_apply_overrides`，三条规则：
     * 1. 只改副本，不污染积木库（同一个积木在两个流程里带不同参数要互不影响）；
     * 2. 每个参数只能落到**动作允许它的那一步**上；
     * 3. 有参数一个都没落地 → 报错，不静默忽略（否则用户以为改了其实没生效）。
     */
    private fun overrideSteps(call: FlowItem, body: List<Step>): List<Step> {
        val overrides = call.overrides
        // 白名单外的字段直接拒绝，别让人以为改了
        val unknown = overrides.keys.filter { it !in OVERRIDE_FIELDS }
        if (unknown.isNotEmpty()) {
            throw IllegalArgumentException(
                "流程项 ${call.block} 的 overrides 里有不认识的字段 $unknown；" +
                    "可覆盖的有 $OVERRIDE_FIELDS",
            )
        }

        val used = mutableSetOf<String>()
        val nested = overrides["steps"] as? JSONObject
        val result = body.mapIndexed { index, step ->
            var current = step
            val allowed = OVERRIDABLE[current.action].orEmpty()
            val perStep = nested?.optJSONObject((index + 1).toString())
            if (perStep != null) for (key in perStep.keys()) {
                require(key in allowed)
                current = requireNotNull(applyOne(current, key, perStep.get(key)))
            }
            for ((key, value) in overrides) {
                if (key !in allowed || key in used) continue
                current = applyOne(current, key, value) ?: continue
                used.add(key)
            }
            current
        }

        if (nested != null) {
            require(nested.keys().asSequence().all { it.toIntOrNull() in 1..body.size })
            used.add("steps")
        }
        val missing = overrides.keys - used
        if (missing.isNotEmpty()) {
            val actions = body.map { it.action }.distinct().sorted()
            throw IllegalArgumentException(
                "流程项 ${call.block} 的 overrides 里 ${missing} 没能落到任何一步上。" +
                    "这个积木的动作是 $actions；参数只能覆盖到对应动作的那一步" +
                    "（例如 text/region 只能覆盖 tap/check/shot 步骤）。",
            )
        }
        return result
    }

    /** 应用单个覆盖参数；返回 null 表示这个参数对这一步不适用。 */
    private fun applyOne(step: Step, key: String, value: Any?): Step? {
        // input 要填的值叫 value，与 tap 的 text（要识别的文字）分开
        if (key == "options") {
            require(step.action in CollectionOps.actions && value is JSONObject)
            val merged = JSONObject(step.options?.toString() ?: "{}")
            value.keys().forEach { k -> merged.put(k, value.get(k)) }
            return step.copy(options = merged)
        }
        if (key == "value") {
            if (step.action != "input" && step.action != "input_by_ocr") return null
            return step.copy(inputValue = value?.toString().orEmpty())
        }
        return when (key) {
            "text" -> {
                val match = step.match ?: return null
                // 名字跟着改：积木里写的是示例，覆盖后日志还显示原名会让人以为跑错流程
                step.copy(match = match.copy(text = value?.toString().orEmpty()),
                    name = "点「${value}」")
            }
            "region" -> {
                val match = step.match ?: return null
                val arr = value as? JSONArray ?: return null
                step.copy(match = match.copy(region = Rect.parse(arr)))
            }
            "score_min" -> {
                val match = step.match ?: return null
                step.copy(match = match.copy(scoreMin = (value as? Number)?.toFloat() ?: return null))
            }
            "contains" -> {
                val match = step.match ?: return null
                step.copy(match = match.copy(contains = value as? Boolean ?: return null))
            }
            "timeout" -> step.copy(timeout = (value as? Number)?.toDouble() ?: return null)
            "after_wait" -> step.copy(afterWait = (value as? Number)?.toDouble() ?: return null, explicitAfterWait = true)
            "duration_ms" -> step.copy(durationMs = (value as? Number)?.toInt() ?: return null)
            "stage" -> step.copy(stage = value as? String ?: return null)
            "stage_route" -> step.copy(stageRoute = value as? String ?: return null)
            "seconds" -> step.copy(seconds = (value as? Number)?.toDouble() ?: return null)
            "key" -> when {
                step.action == "key" -> step.copy(key = value?.toString().orEmpty())
                step.match?.by in setOf("key", "press") -> step.copy(match = step.match?.copy(key = value?.toString().orEmpty()))
                else -> null
            }
            "scroll" -> step.withScroll(value as? JSONObject ?: return null)
            "file" -> step.copy(shotName = value?.toString().orEmpty())
            "masks" -> step.copy(shotRegions = step.shotRegions.copy(masks = ShotRegions.rectangles(value)))
            "crop" -> step.copy(shotRegions = step.shotRegions.copy(crop = ShotRegions.rectangle(value)))
            "offset" -> {
                val arr = value as? JSONArray ?: return null
                step.copy(offset = arr.optInt(0) to arr.optInt(1))
            }
            else -> null
        }
    }

    /** 一个积木：一组步骤，可能带 `use` 依赖、`requires` 前提和 `file` 产图。 */
    data class BlockDef(
        val name: String,
        val label: String,
        val use: String,
        val steps: List<Step>,
        val file: String,
        /** 积木自己的判定文字（有 `file` 时用它确认"页面到位了"再截图）。 */
        val expect: Match? = null,
        /** 进这个面板的前提条件（通常就是"在主界面"）。 */
        val requires: Match? = null,
        /** 调用级 `when`（一般没有，留着兼容）。 */
        val callWhen: Match? = null,
        val shotRegions: ShotRegions = ShotRegions(),
    ) {
        companion object {
            fun parse(name: String, json: JSONObject): BlockDef {
                val stepsArr = json.optJSONArray("steps")
                val steps = if (stepsArr == null) emptyList() else (0 until stepsArr.length()).map { i ->
                    Step.parse(stepsArr.getJSONObject(i))
                }
                return BlockDef(
                    name = name,
                    label = json.optString("label").ifBlank { name },
                    use = json.optString("use").removePrefix("@"),
                    steps = steps,
                    file = json.optString("file"),
                    shotRegions = ShotRegions.parse(json),
                    expect = json.optJSONObject("expect")?.let {
                        runCatching { Match.parse(it) }.getOrNull()
                    },
                    requires = json.optJSONObject("requires")?.let {
                        runCatching { Match.parse(it) }.getOrNull()
                    },
                    callWhen = json.optJSONObject("when")?.let {
                        runCatching { Match.parse(it) }.getOrNull()
                    },
                )
            }
        }
    }

    /**
     * 主界面特征候选文字。
     *
     * 脚本里没有专门的 `main_hints` 字段，但每个积木的 `requires` 已经
     * 表达了"在主界面才能开这个面板"——比如 `requires: {by:"ocr", text:"修仙道"}`。
     * 取所有积木 requires 里的文字，就是现成的主界面特征。
     */
    fun mainHintCandidates(): List<String> = blocks.values
        .mapNotNull { it.requires?.takeIf { m -> m.by == "ocr" }?.text }
        .filter { it.isNotBlank() }
        .distinct()

    /**
     * 流程项。字符串写法只是 `FlowItem(block=名字)` 的简写；
     * 对象写法能带 `label` / `file` / `overrides` / `disabled`。
     *
     * 之前 `items` 是 `List<String>`，对象形式只取 `block`，
     * 用户在 studio 流程项弹窗里改的每一个字都被丢掉了。
     */
    data class FlowItem(
        val block: String,
        val label: String = "",
        val file: String = "",
        val overrides: Map<String, Any?> = emptyMap(),
        /** 这一项是否被后续的 `{block:X, disabled:true}` 关掉。 */
        val disabled: Boolean = false,
        val shotRegions: ShotRegions = ShotRegions(),
        val unless: Match? = null,
        val whenMatch: Match? = null,
        val attempts: Int = 1,
        val imageGroup: String = "",
        val fallbackText: String = "",
        val dynamicField: String = "",
    ) {
        companion object {
            fun parse(raw: Any?): List<FlowItem> = when (raw) {
                is String -> listOf(FlowItem(raw))
                is JSONObject -> {
                    val block = raw.optString("block").trim()
                    if (block.isEmpty()) emptyList() else listOf(
                        FlowItem(
                            block = block,
                            label = raw.optString("label").trim(),
                            file = raw.optString("file").trim(),
                            overrides = parseOverrides(raw.optJSONObject("overrides")),
                            disabled = raw.optBoolean("disabled", false),
                            shotRegions = ShotRegions.parse(raw),
                            unless = raw.optJSONObject("unless")?.let { Match.parse(it) },
                            whenMatch = raw.optJSONObject("when")?.let { Match.parse(it) },
                            attempts = raw.optInt("attempts", 1),
                            imageGroup = raw.optString("image_group").trim(),
                            fallbackText = raw.optString("fallback_text").trim(),
                            dynamicField = raw.optJSONObject("dynamic")?.optString("field").orEmpty(),
                        ),
                    )
                }
                else -> emptyList()
            }

            private fun parseOverrides(obj: JSONObject?): Map<String, Any?> {
                if (obj == null) return emptyMap()
                val out = mutableMapOf<String, Any?>()
                obj.keys().asSequence().toList().forEach { key ->
                    out[key] = obj.opt(key)
                }
                return out
            }
        }
    }

    /** 一个流程：积木引用列表。 */
    data class FlowDef(
        val name: String,
        val label: String,
        val items: List<FlowItem>,
    ) {
        companion object {
            fun parse(name: String, json: JSONObject): FlowDef {
                val arr = json.optJSONArray("blocks")
                val items = mutableListOf<FlowItem>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        // @core 引用片段：展开成 FlowItem 列表
                        val raw = arr.opt(i)
                        if (raw is String && raw.startsWith("@")) {
                            items.add(FlowItem(raw))
                            continue
                        }
                        items.addAll(FlowItem.parse(raw))
                    }
                }
                return FlowDef(name, json.optString("label").ifBlank { name }, items)
            }
        }
    }
}
