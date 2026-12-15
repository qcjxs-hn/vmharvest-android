package com.vmharvest.agent.engine

import android.util.Log
import com.vmharvest.agent.OcrClient
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * 步骤执行器。移植自 `vmharvest/vmharvest/runner.py::run_steps` + `_run_step`。
 *
 * 关键语义（全部照搬，不擅自简化）：
 * - 每步先看 `when`：不满足就**跳过**（不算失败）
 * - `match.by="press"` 的点击不是屏幕坐标，而是**真实按键**（Esc 开/关主菜单就靠它）
 * - OCR 定位有超时与重试（`timeout` / `retries`），不是看一眼就放弃
 * - 点击前先关掉挡路弹窗；关不掉就不点（避免点到弹窗里的东西）
 * - 执行后用 `expect` 验证：不符合就算这步失败
 * - 失败默认**中断整个流程**（除非 `on_missing=skip`）
 */
class StepRunner(
    private val session: Session,
    private val outputDir: File,
    private val log: (String) -> Unit,
    /** 失败兜底；为空表示没有配置 `failure.rules`，按原样中断流程。 */
    private val guard: FailureGuard? = null,
    /** `relaunch` 动作要的执行器，由引擎注入（它才知道怎么拉起游戏）。 */
    private val relaunch: (() -> Unit)? = null,
    private val onShot: (String, String, String, String) -> Unit = { _, _, _, _ -> },
    private val decisions: com.vmharvest.agent.CaptureDecisions = com.vmharvest.agent.CaptureDecisions(),
    private val reportStage: ((String) -> Boolean)? = null,
    private val checkpointRoot: File = File(outputDir, ".progress"),
    private val flowLoader: ((String) -> List<Step>)? = null,
    private val flowStack: List<String> = emptyList(),
    private val collageDir: File = outputDir,
    private val collectionVariables: MutableMap<String,String> = mutableMapOf(),
    private val taskFields: TaskFields = TaskFields(),
    private val awaitCode: ((Double) -> Boolean)? = null,
) {

    companion object {
        private const val TAG = "vmharvest-runner"

        /** 一轮定位里最多关几次挡路弹窗（对齐 runner.MAX_DISMISS）。 */
        private const val MAX_DISMISS = 3

        /** 判定 frozen 需要回看的帧数上限。 */
        private const val FRAME_HISTORY = 8

        /** 一次步骤失败后，兜底最多替它重跑几轮。 */
        private const val MAX_GUARD_ROUNDS = 4
    }

    data class Outcome(
        val name: String,
        val ok: Boolean,
        val skipped: Boolean = false,
        val reason: String = "",
        val shot: File? = null,
        val category: String = "",
        /** 命中 `stop` 规则时，写明是哪条规则。 */
        val stoppedBy: String = "",
    )

    /** 截图清单：文件名 → 文件。按分类交给上层打包。 */
    val shots = mutableMapOf<String, File>()
    val shotCategories = mutableMapOf<String, String>()

    private fun recordShot(name: String, file: File, step: Step) {
        shots[name] = file
        shotCategories[name] = step.imageGroup.ifBlank { step.category }
        onShot(name, step.category, listOf(step.imageGroup, step.originBlock, step.name).joinToString(" "), step.imageGroup)
    }

    /** 最近几帧的画面指纹，判定 frozen 用。 */
    private val frameHistory = ArrayDeque<String>()

    /** 分支名 → 上次判断命中与否（跳转时据此选 then_to / else_to）。 */
    private val branchHit = mutableMapOf<String, Boolean>()
    private var pageTarget = ""
    private var targets = emptyMap<String, Int>()
    private val collection by lazy {
        CollectionOps(session, outputDir, checkpointRoot, decisions, ::recordShot, collectionVariables, taskFields) { key, dir ->
            require(key !in flowStack && flowStack.size < 8) { "子流程循环或嵌套过深 $key" }
            val steps = requireNotNull(flowLoader) { "缺少子流程库" }(key)
            require(steps.isNotEmpty()) { "子流程没有可执行的积木 $key" }
            val runner = StepRunner(session, dir, log, decisions=decisions, reportStage=reportStage,
                checkpointRoot=checkpointRoot,flowLoader=flowLoader,flowStack=flowStack+key,
                collectionVariables=collectionVariables,collageDir=collageDir,
                taskFields=taskFields,awaitCode=awaitCode)
            val failure = runner.run(steps).firstOrNull { !it.ok && !it.skipped }
            require(failure == null) { "子流程 $key / " + failure?.reason }
            runner.shots.mapValues { (name,file) -> file to runner.shotCategories[name].orEmpty() }
        }
    }

    /**
     * 跑一串步骤。
     *
     * 用**下标循环**而不是 `for`，因为 `branch` 的 `then_to` / `else_to` /
     * `jump_to` 需要往后或往回跳（对齐 `runner.py::_run_branch` 的
     * `_resolve_branch_jump`）。
     */
    fun run(steps: List<Step>): List<Outcome> {
        val outcomes = mutableListOf<Outcome>()
        val indexOf = buildJumpIndex(steps)
        targets = indexOf
        val jumpUsed = mutableMapOf<Pair<String, String>, Int>()
        var i = 0
        while (i < steps.size) {
            val step = steps[i]
            if (session.stopped()) {
                outcomes.add(Outcome(step.name, false, reason = "cancel_requested"))
                break
            }
            log("步骤 ${step.name}（${step.action}）")
            val outcome = try {
                runWithGuard(step).also { session.ensureRunning() }
            } catch (cancelled: CancellationException) {
                Outcome(step.name, false, reason = "cancel_requested")
            }
            outcomes.add(outcome)
            guard?.recordStep(outcome.ok && !outcome.skipped)
            if (!outcome.ok && !outcome.skipped) {
                log("步骤 ${step.name} 失败：${outcome.reason}")
                break
            }
            // 分支跳转：命中看 then_to，未命中看 else_to，都没有才退回 jump_to
            val target = if (outcome.skipped) null else resolveJump(step, indexOf, jumpUsed)
            i = target ?: (i + 1)
        }
        return outcomes
    }

    /**
     * 名字 → 下标，供分支跳转定位。
     *
     * 三级匹配（照抄 `runner.py::_build_jump_index`）：
     * 1. 精确：`step.name == target`
     * 2. 前缀：`step.name` 以 `target + " · "` 开头 → 落到第一个命中
     * 3. 来源积木：`origin` 等于 target
     *
     * 前缀必须带 `" · "` 分隔符，不能用裸 `startsWith`——
     * 否则「选服」会误中「选服面板 · …」。
     */
    private fun buildJumpIndex(steps: List<Step>): Map<String, Int> {
        val indexOf = mutableMapOf<String, Int>()
        for ((i, step) in steps.withIndex()) {
            if (step.name.isNotBlank() && step.name !in indexOf) indexOf[step.name] = i
        }
        for ((i, step) in steps.withIndex()) {
            val head = step.name.split(" · ", limit = 2).firstOrNull().orEmpty()
            if (head.isNotBlank() && head != step.name && head !in indexOf) indexOf[head] = i
        }
        for ((i, step) in steps.withIndex()) {
            val origin = step.originBlock
            if (origin.isNotBlank() && origin !in indexOf) indexOf[origin] = i
        }
        return indexOf
    }

    /**
     * 算这一步该跳去哪；null 表示继续往下。
     *
     * 计数 key 是 `(分支名, 目标名)`：多个分支跳同一个目标时各有各的配额，
     * 否则 A 跳满之后 B 一次都跳不动。
     */
    private fun resolveJump(
        step: Step,
        indexOf: Map<String, Int>,
        jumpUsed: MutableMap<Pair<String, String>, Int>,
    ): Int? {
        if (step.action in CollectionOps.actions) {
            if (pageTarget.isEmpty()) return null
            return indexOf[pageTarget]
        }
        if (step.action != "branch") return null
        val hit = branchHit[step.name] ?: false
        var target = if (hit) step.thenTo else step.elseTo
        var field = if (hit) "then_to" else "else_to"
        if (target.isBlank()) {
            target = step.jumpTo
            field = "jump_to"
        }
        if (target.isBlank()) return null
        val index = indexOf[target] ?: run {
            // 用户改了名字/删了积木不该让脚本报废：记一句，接着往下走
            log("分支 ${step.name}：$field 找不到目标 $target，继续往下")
            return null
        }
        val key = step.name to target
        val used = jumpUsed[key] ?: 0
        if (used >= step.maxLoops) {
            log("分支 ${step.name}：跳到 $target 已用满 ${step.maxLoops} 次，继续往下")
            return null
        }
        jumpUsed[key] = used + 1
        log("分支 ${step.name}：$field → 跳到 $target（第 ${used + 1}/${step.maxLoops} 次）")
        return index
    }

    /**
     * 跑一步；失败时交给失败兜底。
     *
     * 对齐需求书 §2.4：规则第一条命中就执行，`retry`/`wait`/`dismiss` 会
     * 重跑本步，`skip` 直接放过，`relaunch` 由引擎重新走启动流程，
     * `stop` 立刻失败并写明命中的规则。
     */
    private fun runWithGuard(step: Step): Outcome {
        var outcome = runOne(step)
        session.ensureRunning()
        val activeGuard = guard
        if (outcome.ok || outcome.skipped || activeGuard == null || !activeGuard.enabled) {
            return outcome
        }
        // 兜底自身最多重跑次数，防止规则互推打死循环
        repeat(MAX_GUARD_ROUNDS) {
            val blocks = runCatching { session.observe() }.getOrDefault(emptyList())
            val frame = runCatching { session.screencap() }.getOrNull()
            frame?.let { fn -> rememberFrame(fingerprintOf(fn, blocks)) }

            val verdict = activeGuard.onStepFailure(
                stepReason = outcome.reason,
                blocks = blocks,
                frame = frame,
                recentFrames = frameHistory.toList(),
                relaunch = { relaunch?.invoke() ?: log("没有配置 relaunch 能力，跳过重新启动") },
                dismissPopup = { dismissOnce() },
                shouldStop = session::stopped,
            ) ?: return outcome
            session.ensureRunning()

            when (verdict) {
                is FailureGuard.Verdict.Stop -> {
                    log("命中 stop 规则：${verdict.ruleLabel}")
                    return Outcome(
                        step.name, false,
                        reason = "stopped_by_rule:${verdict.ruleLabel}",
                        stoppedBy = verdict.ruleLabel,
                    )
                }
                FailureGuard.Verdict.Skip -> {
                    log("按失败规则跳过 ${step.name}")
                    return Outcome(step.name, true, skipped = true, reason = "failure_rule_skip")
                }
                FailureGuard.Verdict.Relaunch -> {
                    // 引擎已经重新拉起并回到主界面，这一步重新试一次
                    outcome = runOne(step)
                }
                FailureGuard.Verdict.Retry, FailureGuard.Verdict.Dismissed -> {
                    outcome = runOne(step)
                }
            }
            if (outcome.ok || outcome.skipped) return outcome
        }
        log("失败兜底已重试 $MAX_GUARD_ROUNDS 次仍未成功，放弃")
        return outcome
    }

    /** 关掉当前画面上命中规则的一条弹窗。 */
    private fun dismissOnce(): Boolean {
        val blocks = runCatching { session.observe() }.getOrDefault(emptyList())
        val closed = dismissCover(blocks) ?: return false
        log("已关掉弹窗（$closed）")
        return true
    }

    private fun rememberFrame(fingerprint: String) {
        frameHistory.addLast(fingerprint)
        while (frameHistory.size > FRAME_HISTORY) frameHistory.removeFirst()
    }

    /** 画面指纹：有文字用文字，没有文字就退化成 PNG 长度。 */
    private fun fingerprintOf(png: ByteArray, blocks: List<com.vmharvest.agent.OcrClient.Block>): String =
        if (blocks.isEmpty()) "size:${png.size}"
        else blocks.map { "${it.text}@${it.left / 40},${it.top / 40}" }.sorted().joinToString("|")

    private fun runOne(raw: Step): Outcome {
        val original = try { session.speed.apply(taskFields.apply(raw)) } catch (error: IllegalArgumentException) {
            return Outcome(raw.name, false, reason = error.message.orEmpty())
        }
        session.ensureRunning()
        val step = if (session.interaction.confirmScreen && original.expect == null && original.unless != null &&
            (original.action == "key" || original.action == "tap" && original.match?.by == "press"))
            original.copy(expect = original.unless) else original
        return try {
            // 1) when 条件：不满足就跳过
            if (session.interaction.confirmScreen && step.expect != null &&
                step.action in setOf("key", "tap", "long_press")) session.requireObservable(step.expect)
            if (step.unless != null || step.whenMatch != null) session.observe()
            if (step.unless != null && session.has(step.unless)) {
                return Outcome(step.name, true, skipped = true, reason = "unless_matched")
            }
            if (step.whenMatch != null && !session.has(step.whenMatch)) {
                log("跳过 ${step.name}：当前画面没有 ${step.whenMatch.label()}")
                return Outcome(step.name, true, skipped = true, reason = "when_unmet")
            }

            if (step.action == "image_collage") {
                com.vmharvest.agent.ImageCollage.register(collageDir, requireNotNull(step.options))
                return Outcome(step.name, true)
            }
            if (step.action in CollectionOps.actions) {
                pageTarget = collection.run(step).orEmpty()
                require(pageTarget.isEmpty() || targets.containsKey(pageTarget)) { "页面出口未找到：$pageTarget" }
                return Outcome(step.name, true)
            }
            when (step.action) {
                "report_stage" -> {
                    require(step.stageRoute in setOf("auto", "mobile")) {
                        "上报通道不匹配（流程 ${step.stageRoute}，当前 mobile）"
                    }
                    require(step.stage.matches(Regex("[a-z][a-z0-9_]{0,31}"))) { "阶段名无效：${step.stage}" }
                    if (reportStage?.invoke(step.stage) == true) {
                        log("已上报阶段 ${step.stage}（手机心跳）")
                        Outcome(step.name, true)
                    } else {
                        log("手机心跳未确认阶段 ${step.stage}")
                        Outcome(step.name, true, skipped = true, reason = "stage_unconfirmed")
                    }
                }
                "wait" -> {
                    session.waitMs((step.seconds * 1000).toLong())
                    Outcome(step.name, true)
                }
                "launch" -> {
                    if (step.text.isNotBlank()) session.launch(step.text, "")
                    session.waitMs(ms(step.afterWait))
                    Outcome(step.name, true)
                }
                "home" -> {
                    session.key("home")
                    session.waitMs(ms(step.afterWait))
                    Outcome(step.name, true)
                }
                "input" -> {
                    session.inputText(step.inputValue)
                    session.waitMs(ms(step.afterWait))
                    Outcome(step.name, true)
                }
                "wait_code" -> {
                    val wait = awaitCode ?: return Outcome(step.name, false, reason = "验证码来源未配置")
                    if (wait(step.timeout)) Outcome(step.name, true) else missing(step)
                }
                "input_by_ocr" -> {
                    if (clearCovers()) return Outcome(step.name, false, reason = "covered_by_popup")
                    val point = locate(step) ?: return missing(step)
                    check(session.tap(point)) { "设备未接收输入框点击" }
                    session.waitMs(ms(step.afterWait))
                    session.inputText(step.inputValue)
                    session.waitMs(ms(step.afterWait))
                    if (step.expect != null && !checkExpected(step, step.expect))
                        Outcome(step.name, false, reason = "输入后未出现预期画面") else Outcome(step.name, true)
                }
                "scan_tap" -> {
                    val success = ScanTap.run(step, { session.observe() }, session::tap,
                        { session.swipe(requireNotNull(step.fromPoint), requireNotNull(step.toPoint), step.durationMs) },
                        session::waitMs, session::ensureRunning)
                    if (success) Outcome(step.name, true) else missing(step)
                }
                "key" -> {
                    val sent = session.key(step.key.ifBlank { "back" })
                    if (!sent && session.interaction.confirmScreen) return Outcome(step.name, false, reason = "按键未被接收")
                    session.waitMs(ms(step.afterWait))
                    if (session.interaction.confirmScreen && step.expect != null && !confirmTarget(step, step.expect))
                        return Outcome(step.name, false, reason = "按键后未确认预期画面")
                    Outcome(step.name, true)
                }
                "swipe" -> {
                    val from = step.fromPoint ?: return Outcome(step.name, false, reason = "missing_from")
                    val to = step.toPoint ?: return Outcome(step.name, false, reason = "missing_to")
                    session.swipe(from, to, step.durationMs)
                    session.waitMs(ms(step.afterWait))
                    Outcome(step.name, true)
                }
                "swipe_to" -> {
                    val (from, to) = swipePoints(step)
                    session.swipe(from, to, step.durationMs)
                    session.waitMs(ms(step.afterWait))
                    Outcome(step.name, true)
                }
                "check" -> {
                    val hit = locate(step)
                    if (hit == null) missing(step) else {
                        log("确认画面：${step.match?.label()}")
                        Outcome(step.name, true)
                    }
                }
                "stop" -> {
                    val hit = locate(step)
                    if (hit == null) missing(step)
                    else Outcome(step.name, false, reason = step.reason.ifBlank { "stopped" })
                }
                "tap" -> tap(step, longPress = false)
                "long_press" -> tap(step, longPress = true)
                "shot" -> shot(step)
                "navigate" -> navigate(step)
                "scroll_shots" -> scrollShots(step)
                "branch" -> branch(step)
                "detect" -> detect(step, tap = false)
                "detect_tap" -> detect(step, tap = true)
                "vision_sequence" -> visionSequence(step)
                else -> Outcome(step.name, false, reason = "未实现的动作：${step.action}")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.w(TAG, "步骤 ${step.name} 异常", t)
            Outcome(step.name, false, reason = "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // --- 具体动作 ---------------------------------------------------------

    private fun tap(step: Step, longPress: Boolean): Outcome {
        // 1) 开新面板前先关掉挡路弹窗；关不掉就不点（对齐 runner.clear_covers）
        if (clearCovers()) {
            return Outcome(step.name, false, reason = "covered_by_popup")
        }

        // 2) press：发真实按键，不是点坐标。这是 Esc 开/关菜单的关键路径。
        val match = step.match
        if (match != null && match.by == "press") {
            return press(step, match)
        }

        val point = locate(step) ?: return missing(step)
        log((if (longPress) "长按" else "点击") + " (${point.first},${point.second})")
        val sent = if (longPress) session.longPress(point) else session.tap(point)
        if (!sent && session.interaction.confirmScreen) return Outcome(step.name, false, reason = "点击未被接收")
        session.waitMs(ms(step.afterWait))

        // 3) expect 验证
        val expect = step.expect
        if (expect != null && !checkExpected(step, expect)) {
            return Outcome(step.name, false, reason = "操作后未出现预期画面：${expect.label()}")
        }
        return Outcome(step.name, true)
    }

    /** 真实按键（press）。失败时退回 keymap 同名坐标，和桌面版一致。 */
    private fun press(step: Step, match: Match): Outcome {
        val pressed = try {
            session.pressKey(match.key)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            false
        }
        if (pressed) {
            session.waitMs(ms(step.afterWait))
            if (step.expect != null && !checkExpected(step, step.expect)) {
                return Outcome(step.name, false, reason = "按键后未出现预期画面：${step.expect.label()}")
            }
            return Outcome(step.name, true)
        }
        val fallback = session.keymap[match.key]
            ?: return Outcome(
                step.name,
                false,
                reason = ("通道不支持按键 ${match.key}，且 keymap 里没有同名坐标。"
                    + "请在脚本 keymap 段补一个同名坐标。"),
            )
        log("按键 ${match.key} 不可用，改用坐标 (${fallback.first},${fallback.second})")
        if (!session.tap(fallback) && session.interaction.confirmScreen)
            return Outcome(step.name, false, reason = "备用坐标点击未被接收")
        session.waitMs(ms(step.afterWait))
        if (step.expect != null && !checkExpected(step, step.expect)) {
            return Outcome(step.name, false, reason = "点击后未出现预期画面：${step.expect.label()}")
        }
        return Outcome(step.name, true)
    }

    private fun shot(step: Step): Outcome {
        if (step.match != null && locate(step) == null) return missing(step)
        val png = decisions.frame(session::stopped, session::screencap)
        val name = step.shotName.ifBlank { "${step.name}.png" }
        val file = saveShot(outputDir, name, png, step.shotRegions, session.width, session.height, decisions)
        recordShot(name, file, step)
        log("截图已保存：$name（${file.length() / 1024} KB）")
        return Outcome(step.name, true, shot = file, category = step.category)
    }

    /**
     * 滚动连续截图：每翻一屏存一张，连续 N 帧文字没变就认为到底。
     * 移植自 `runner.py::_scroll_shots`（原来只比 PNG 字节数，列表页几乎不变，
     * 一滚到底永远判不出来）。
     */
    private fun scrollShots(step: Step): Outcome {
        val template = step.shotName.ifBlank { return Outcome(step.name, false, reason = "missing_file") }
        if (!template.contains("{n}")) {
            return Outcome(step.name, false, reason = "scroll_shots 的 file 里必须有 {n}")
        }
        if (step.match != null && locate(step) == null) return missing(step)

        val from = step.fromPoint
        val to = step.toPoint
        val seen = mutableListOf<IntArray>()
        val adaptive = session.interaction.adaptiveScroll
        val width = if (adaptive) session.width else 0
        val height = if (adaptive) session.height else 0
        var settled: ByteArray? = null
        var previousSample: IntArray? = null
        var fullTravel = 0.0
        var lastDistance = 1.0
        var repeats = 0
        val saved = mutableListOf<String>()
        for (index in 1..step.scrollMax) {
            if (session.stopped()) return Outcome(step.name, false, reason = "cancel_requested")
            val png = settled ?: decisions.frame(session::stopped, session::screencap)
            val frame = ScrollFrame(png, width, height)
            val listing = frame.region(step.listRegion)
            val end = frame.hasMarker(listing, step.endMarker)
            if (end && step.firstItemRegion?.let { frame.hasMarker(frame.region(it), step.endMarker) } == true) {
                log("首项已出现结束标记，不保存本页")
                break
            }
            val signature = frame.signature(listing)
            val itemArea = frame.region(step.itemRegion ?: step.listRegion)
            var distance = if (adaptive && from != null && to != null)
                frame.itemExtent(itemArea, step.continueColors, to.first-from.first, to.second-from.second) else 1.0
            if (adaptive && distance == 0.0) {
                log("物品检测区已空，结束采集")
                break
            }
            if (adaptive && previousSample != null && from != null && to != null) {
                val moved = ScrollFrame.travel(previousSample, signature, to.first-from.first, to.second-from.second)
                if (moved > 0) {
                    if (fullTravel > 0) distance = minOf(distance, moved/fullTravel)
                    fullTravel = maxOf(fullTravel, moved/lastDistance)
                }
            }
            if (seen.any { ScrollFrame.same(it, signature) }) {
                repeats++
                if (repeats + 1 >= step.scrollSame) {
                    log("列表画面重复，停止滚动")
                    break
                }
            } else {
                repeats = 0
                val name = template.replace("{n}", (saved.size + 1).toString().padStart(2, '0'))
                val file = saveShot(outputDir, name, png, step.shotRegions, session.width, session.height, decisions)
                recordShot(name, file, step)
                saved += name
                seen += signature
                log("截图 ${saved.size}：$name")
            }
            if (end || !adaptive && !frame.hasItems(itemArea, step.continueColors)) {
                log("达到滚动停止条件")
                break
            }
            if (index < step.scrollMax && from != null && to != null) {
                if (session.stopped()) return Outcome(step.name, false, reason = "cancel_requested")
                val dx = to.first - from.first
                val dy = to.second - from.second
                var delta = (dx*distance).roundToInt() to (dy*distance).roundToInt()
                if (delta == (0 to 0)) delta = dx.sign to dy.sign
                val sent = session.swipe(from, (from.first+delta.first) to (from.second+delta.second), step.durationMs)
                previousSample = signature
                lastDistance = distance
                if (adaptive && !sent) return Outcome(step.name, false, reason = "滚动未被接收")
                session.waitMs(ms(step.afterWait))
                if (adaptive) {
                    settled = session.interaction.settle(step.timeout, session::waitMs) {
                        val data = decisions.frame(session::stopped, session::screencap)
                        val next = ScrollFrame(data, width, height)
                        val sample = next.signature(next.region(step.listRegion))
                        Triple(data, sample, !ScrollFrame.same(signature, sample))
                    }.first
                }
            }
        }
        if (saved.isEmpty()) return Outcome(step.name, true, skipped = true, reason = "end_marker")
        return Outcome(step.name, true, shot = File(outputDir, saved.first()), category = step.category)
    }

    /**
     * 导航：反复尝试回到目标画面。移植自 `runner.py::navigate`。
     *
     * 真机踩过的坑：这个游戏的 back 键会在「聊天 / 队伍 / 设置」之间循环，
     * 连续按只会原地打转。所以这里按顺序做三件事：
     * 1. 先点左下角的返回箭头（只有图形，OCR 认不出，按位置推断）；
     * 2. 没有箭头再按键（`keys`，默认 back）；
     * 3. 画面指纹连续两次相同就放弃——再按也没用。
     */
    private fun navigate(step: Step): Outcome {
        val target = step.match ?: return Outcome(step.name, false, reason = "navigate 需要 match")
        val seen = ArrayDeque<String>()
        var attempts = 0

        while (attempts < step.maxSteps) {
            if (session.stopped()) return Outcome(step.name, false, reason = "cancel_requested")
            val blocks = session.observe()
            if (session.findIn(blocks, target) != null) {
                log("已回到目标画面（尝试 $attempts 次）")
                return Outcome(step.name, true)
            }
            val fingerprint = frameFingerprint(blocks)
            if (seen.isNotEmpty() && seen.last() == fingerprint) {
                log("画面没有变化，按键无效，停止尝试")
                break
            }
            seen.addLast(fingerprint)
            if (seen.size > 2) seen.removeFirst()

            attempts++
            val arrow = backButton(blocks)
            if (arrow != null) {
                log("点返回按钮 (${arrow.first},${arrow.second})")
                session.tap(arrow)
                session.waitMs(ms(step.afterWait))
                continue
            }
            val key = step.navKeys.getOrElse(attempts - 1) { step.navKeys.lastOrNull() ?: "back" }
            log("按 $key（第 $attempts 次）")
            runCatching { session.key(key) }
            session.waitMs(ms(step.afterWait))
        }
        return if (session.has(target)) Outcome(step.name, true) else missing(step)
    }

    /**
     * 条件分支。移植自 `runner.py::_run_branch`。
     *
     * 语义（必须和桌面完全一致，否则同一份脚本两端跑出两种结果）：
     * - 认到 `match` 走 `then_steps`，否则走 `else_steps`；
     * - 两段跑完都继续主流程的下一步（子步骤是内联的，不"跳走"）；
     * - **子步骤失败不上抛**：每步按自己的 `on_missing` 处理，否则用户配的
     *   `skip` 会被分支吞掉，一段可选步骤失败能把整条流程带崩；
     * - 子步骤为空是允许的，只提示不报错（半成品脚本也得能推出去）。
     */
    private fun branch(step: Step): Outcome {
        val match = step.match ?: return Outcome(step.name, false, reason = "branch 需要 match")
        if (session.interaction.confirmScreen && step.confirmAttempts > 0) {
            session.requireObservable(match)
            val action = step.elseSteps.first()
            repeat(step.confirmAttempts) {
                if (hasFresh(match)) return Outcome(step.name, true)
                val result = runOne(action)
                if (!result.ok || result.skipped) return result
                if (confirmTarget(action, match)) return Outcome(step.name, true)
            }
            return Outcome(step.name, false, reason = "达到尝试上限，仍未确认目标")
        }
        // 分支只想知道「有没有」，不关弹窗、不重试——那些是 locate() 的副作用
        val hit = runCatching { hasFresh(match) }.getOrElse { e ->
            if (e is CancellationException) throw e
            log("分支 ${step.name}：判断时出错（按未命中处理）${e.javaClass.simpleName}: ${e.message}")
            false
        }
        branchHit[step.name] = hit
        val children = if (hit) step.thenSteps else step.elseSteps
        val which = if (hit) "then" else "else"
        log(
            "分支 ${step.name}：${if (hit) "命中" else "未命中"}「${match.text}」" +
                " → 走 $which（${children.size} 步）",
        )

        if (children.isEmpty()) {
            log("分支 ${step.name}：$which 是空的，直接继续")
            return Outcome(step.name, true)
        }

        val failed = mutableListOf<String>()
        for (child in children) {
            if (session.stopped()) {
                failed.add("${child.name}:cancel_requested")
                break
            }
            log("  ${step.name} › ${child.name}")
            val outcome = runWithGuard(child)
            if (!outcome.ok && !outcome.skipped) failed.add("${child.name}:${outcome.reason}")
        }
        if (failed.isNotEmpty()) {
            // 分支本身算"跑过"，但把子步骤失败如实带出去，别让它悄悄绿了
            return Outcome(step.name, false, reason = "branch_child_failed:" + failed.joinToString("、"))
        }
        return Outcome(step.name, true)
    }

    // --- 公共辅助 ---------------------------------------------------------

    /** `swipe_to` 的起止点：以屏幕中心为基准，按方向铺开占屏比例。 */
    private fun swipePoints(step: Step): Pair<Pair<Int, Int>, Pair<Int, Int>> {
        val cx = session.width / 2
        val cy = session.height / 2
        return if (step.direction == "up" || step.direction == "down") {
            val span = (session.height * step.distance).toInt() / 2
            val start = cx to (cy + span)
            val end = cx to (cy - span)
            if (step.direction == "down") end to start else start to end
        } else {
            val span = (session.width * step.distance).toInt() / 2
            val start = (cx + span) to cy
            val end = (cx - span) to cy
            if (step.direction == "right") end to start else start to end
        }
    }

    /**
     * 定位：带超时和重试，期间尝试关掉挡路弹窗。
     * 移植自 `runner.py::locate`。
     */
    private fun locate(step: Step): Pair<Int, Int>? {
        val match = step.match ?: return null
        val tapAction = step.action in setOf("tap", "long_press", "input_by_ocr")
        val offset = step.offset ?: (0 to 0)
        fun finalPoint(point: Pair<Int, Int>): Pair<Int, Int> =
            if (tapAction) (point.first + offset.first) to (point.second + offset.second) else point
        // 最快路径：坐标与映射表不需要看屏幕
        if (match.by == "coords" || match.by == "key") {
            val point = session.find(match)
            if (point == null) log("${match.label()} 不在映射表里")
            return point?.let(::finalPoint)
        }
        if (match.by == "press") return null     // 由调用方按"按键"处理

        val deadline = System.currentTimeMillis() + (step.timeout * 1000).toLong()
        var attempts = 0
        var dismissed = 0
        while (true) {
            if (session.stopped()) return null
            attempts++
            val blocks = session.observe()
            val forTap = tapAction && offset == (0 to 0)
            val point = session.findIn(blocks, match, forTap)
                ?: step.fallbackText.takeIf { it.isNotEmpty() && match.by == "ocr" }
                    ?.let { session.findIn(blocks, match.copy(text = it), forTap) }
            if (point != null) return finalPoint(point)
            if (dismissed < MAX_DISMISS) {
                val closed = dismissCover(blocks)
                if (closed != null) {
                    dismissed++
                    log("关掉挡路弹窗（$closed）")
                    continue
                }
            }
            if (attempts > step.retries || System.currentTimeMillis() >= deadline) return null
            session.waitMs(ms(session.speed.missingWait))
        }
    }

    private fun missing(step: Step): Outcome {
        if (step.onMissing == "skip") {
            log("跳过 ${step.name}：目标未出现")
            return Outcome(step.name, true, skipped = true, reason = "target_missing")
        }
        val reason = if (step.onMissing == "retry") "step_target_missing" else "step_target_missing_stop"
        return Outcome(step.name, false, reason = reason)
    }

    // ------------------------------------------------------------------
    // 视觉检测（对齐桌面 runner.py 的 _run_detect / _run_vision_sequence）
    // ------------------------------------------------------------------
    /**
     * `detect` 只判断有没有；`detect_tap` 找到就点它的中心。
     *
     * 没配视觉时如实报 `vision_not_configured`——**不静默成功**，
     * 否则流程会继续在错画面上往下跑，比直接报错难查得多。
     */
    private fun detect(step: Step, tap: Boolean): Outcome {
        val vision = session.vision
            ?: return Outcome(step.name, false, reason = "vision_not_configured")

        val deadline = System.currentTimeMillis() + (step.timeout * 1000).toLong()
        var attempts = 0
        val limit = maxOf(1, step.retries + 1)
        var lastError = ""
        while (attempts < limit && System.currentTimeMillis() < deadline) {
            attempts++
            val boxes = try {
                vision.detect(session.observationFrame())
            } catch (error: Exception) {
                lastError = "${error.javaClass.simpleName}: ${error.message}"
                log("  视觉检测失败（第 $attempts 次）：$lastError")
                session.waitMs(ms(step.afterWait.coerceAtLeast(0.3)))
                continue
            }
            // 只留想要的类别；label 留空 = 任何类别都算
            var candidates = if (step.detectLabel.isNotBlank()) {
                boxes.filter { it.label == step.detectLabel }
            } else boxes
            // 只看限定区域（框的中心落在里面就算）
            step.detectRegion?.let { region ->
                candidates = candidates.filter {
                    it.centerX in region.left..region.right &&
                        it.centerY in region.top..region.bottom
                }
            }
            if (candidates.isEmpty()) {
                log("  没检测到「${step.detectLabel.ifBlank { "任何目标" }}」" +
                    "（本轮 ${boxes.size} 个框）")
                session.waitMs(ms(step.afterWait.coerceAtLeast(0.3)))
                continue
            }
            // 多个命中取置信度最高的（和桌面一致）
            val best = candidates.maxByOrNull { it.score }!!
            log("  检测到 ${best.describe()}" +
                if (candidates.size > 1) "（共 ${candidates.size} 个）" else "")
            if (tap) {
                if (clearCovers()) {
                    log("${step.name}：弹窗关不掉，跳过点击")
                    return Outcome(step.name, false, reason = "covered_by_popup")
                }
                session.tap(session.landing(Rect(best.left,best.top,best.right,best.bottom), step.detectRegion))
                session.waitMs(ms(step.afterWait))
            }
            return Outcome(step.name, true)
        }
        return if (lastError.isNotEmpty()) {
            Outcome(step.name, false, reason = "vision_error: $lastError")
        } else {
            Outcome(step.name, false,
                    reason = "detect_target_missing: ${step.detectLabel.ifBlank { "任何目标" }}")
        }
    }

    /**
     * 有序多点：一次算出**一组有顺序**的点，按 order 逐个点。
     *
     * 和 detect_tap 的区别：那个是"在一堆无顺序的框里挑一个"，
     * 这个是"按题目给的顺序点三下"（极验看图选图标）。
     *
     * 点之间要等：第一下点完界面要反应，第二点太快会打在还没换好的一屏上。
     */
    private fun visionSequence(step: Step): Outcome {
        val vision = session.vision
            ?: return Outcome(step.name, false, reason = "vision_not_configured")

        val deadline = System.currentTimeMillis() + (step.timeout * 1000).toLong()
        var attempts = 0
        val limit = maxOf(1, step.retries + 1)
        var lastError = ""
        var hits: List<com.vmharvest.agent.VisionClient.SequenceHit> = emptyList()
        while (attempts < limit && System.currentTimeMillis() < deadline) {
            attempts++
            try {
                hits = vision.select(session.screencap(), step.visionTask)
            } catch (error: Exception) {
                lastError = "${error.javaClass.simpleName}: ${error.message}"
                log("  有序选择失败（第 $attempts 次）：$lastError")
                session.waitMs(ms(step.afterWait.coerceAtLeast(0.3)))
                hits = emptyList()
                continue
            }
            if (hits.isNotEmpty()) break
            log("  有序选择没有结果（第 $attempts 次）")
            session.waitMs(ms(step.afterWait.coerceAtLeast(0.3)))
        }
        if (hits.isEmpty()) {
            return if (lastError.isNotEmpty()) {
                Outcome(step.name, false, reason = "vision_error: $lastError")
            } else {
                Outcome(step.name, false, reason = "vision_sequence_empty: ${step.visionTask}")
            }
        }
        log("  算出 ${hits.size} 个点：" +
            hits.joinToString("，") { "#${it.order}@(${it.centerX},${it.centerY})" })

        if (clearCovers()) {
            log("${step.name}：弹窗关不掉，跳过点击")
            return Outcome(step.name, false, reason = "covered_by_popup")
        }
        hits.sortedBy { it.order }.forEachIndexed { index, hit ->
            try {
                session.tap(hit.centerX to hit.centerY)
            } catch (error: Exception) {
                return Outcome(step.name, false,
                               reason = "tap_failed: ${error.message}")
            }
            if (index + 1 < hits.size) {
                session.waitMs((step.perPointWait * 1000).toLong().coerceAtLeast(0L))
            }
        }
        session.waitMs(ms(step.afterWait))
        return Outcome(step.name, true)
    }


    /**
     * 点击前清弹窗。返回 true 表示**还有弹窗关不掉，必须放弃点击**
     * （对齐 `runner.clear_covers` 的返回值语义）。
     */
    private fun clearCovers(rounds: Int = 2): Boolean {
        val rules = session.dismissRules
        if (rules.isEmpty()) return false
        repeat(maxOf(1, rounds)) {
            val blocks = session.observe()
            val found = rules.firstOrNull { session.findIn(blocks, it.match) != null } ?: return false
            val closed = dismissCover(blocks) ?: return true
            log("点击前先关掉弹窗（$closed）")
        }
        return true
    }

    /** 用已有的一帧观察去关弹窗（省一次截图 + OCR）。 */
    private fun dismissCover(blocks: List<OcrClient.Block>): String? {
        for (rule in session.dismissRules) {
            val hit = session.findIn(blocks, rule.match) ?: continue
            session.applyDismiss(rule, hit)
            session.waitMs(1200)
            return rule.label()
        }
        return null
    }

    /** 重新截一帧再判断，避免拿"上一步之前"的旧 OCR 结果做验证。 */
    private fun hasFresh(match: Match): Boolean {
        session.observe()
        return session.has(match)
    }

    private fun checkExpected(step: Step, match: Match) =
        if (session.interaction.confirmScreen) confirmTarget(step, match) else hasFresh(match)

    private fun confirmTarget(step: Step, match: Match): Boolean {
        return session.interaction.settle(step.timeout, session::waitMs) {
            val found = hasFresh(match)
            val frame = ScrollFrame(requireNotNull(session.lastFrame))
            Triple(Unit, frame.signature(frame.region(match.region)), found)
        }.second
    }

    /** 画面指纹：文字 + 大致位置。比字节数可靠，比逐像素比较稳。 */
    private fun frameFingerprint(blocks: List<OcrClient.Block>): String =
        blocks.map { "${it.text}@${it.left / 40},${it.top / 40}" }.sorted().joinToString("|")

    /**
     * 屏幕左下角找返回按钮：这一小块区域**没有**可读文字时，
     * 大概率就是只有图标的返回箭头。
     */
    private fun backButton(blocks: List<OcrClient.Block>): Pair<Int, Int>? {
        val box = Rect(0, (session.height * 0.88).toInt(), (session.width * 0.18).toInt(), session.height)
        val occupied = blocks.any { block ->
            box.intersects(Rect(block.left, block.top, block.right, block.bottom))
        }
        if (occupied) return null
        return (box.left + box.width / 2) to (box.top + box.height / 2)
    }

    private fun ms(seconds: Double): Long = (seconds * 1000).toLong().coerceAtLeast(0)
}
