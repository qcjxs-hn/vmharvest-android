package com.vmharvest.agent.engine

import com.vmharvest.agent.OcrClient
import com.vmharvest.agent.OcrEngine
import com.vmharvest.agent.RootShell
import java.io.File
import java.util.concurrent.CancellationException

/**
 * 采集引擎：把一份脚本跑成一次采集。
 *
 * 对应 vmharvest 的 `Agent.execute()` + `CaptureEngine.run()`，
 * 在手机上用 Kotlin 重写。流程是：
 *
 * ```
 * 启动游戏 → （按 advance 推进到主界面）→ 逐积木执行 → 收集截图 → 组装结果
 * ```
 *
 * **推进（进入游戏）也由脚本驱动**：`advance` 段给出「看到什么就点什么」，
 * `dismiss` 段给出「看到什么就关掉」。引擎不含任何游戏专属知识。
 */
class CaptureEngine(
    private val script: Script,
    private val channel: DeviceChannel,
    private val root: RootShell,
    private val ocr: OcrEngine,
    private val outputDir: File,
    private val log: (String) -> Unit,
    private val shouldStop: () -> Boolean,
    private val onShot: (String, String, String, String) -> Unit = { _, _, _, _ -> },
    private val businessMenu: ((List<String>) -> String?)? = null,
    /**
     * 视觉检测客户端。null = 没配/没开 → `detect` / `vision_sequence`
     * 步骤如实报 `vision_not_configured`（对齐桌面的 `session.vision`）。
     */
    private val vision: com.vmharvest.agent.VisionClient? = null,
    private val decisions: com.vmharvest.agent.CaptureDecisions = com.vmharvest.agent.CaptureDecisions(),
    private val reportStage: ((String) -> Boolean)? = null,
    private val taskFields: TaskFields = TaskFields(),
    private val awaitCode: ((Double) -> Boolean)? = null,
    private val python: ((Session) -> Result)? = null,
    private val recordProperty: (org.json.JSONObject,String)->Unit = { _,_ -> },
    private val reviewFailure: ((Session)->Unit)? = null,
) {

    companion object {
        private const val TAG = "vmharvest-engine"

        /** 等进入主界面最多多久（冷启动实测 60~120 秒）。 */
        private const val READY_TIMEOUT_MS = 120_000L

        /** 单轮里最多关几次弹窗，避免死循环。 */
        private const val MAX_DISMISS_ROUNDS = 4
    }

    data class Result(
        val status: String,
        val shots: Map<String, File>,
        val categories: Map<String, List<String>>,
        val reason: String,
        val steps: List<StepRunner.Outcome>,
    )

    private lateinit var session: Session

    fun run(flowName: String): Result {
        if (shouldStop()) return Result("failed", emptyMap(), emptyMap(), "cancel_requested", emptyList())
        outputDir.mkdirs()

        // 0) 脚本必须是手机端脚本：桌面端脚本（package 是 fy.exe 这种）
        //    在手机上根本起不来，早点报错比跑一半失败清楚。
        if (!isAndroidPackage(script.game.packageName)) {
            val reason = "script_not_for_android:${script.game.packageName}"
            log("脚本的游戏包名不是 Android 包名：${script.game.packageName}")
            return Result("failed", emptyMap(), emptyMap(), reason, emptyList())
        }

        channel.connect(script.inputMode)
        channel.setInputPace(script.paceLevel, shouldStop)
        channel.contactMs = if (script.interaction.naturalClick) script.interaction.contactMs else 0
        channel.setReference(script.game.width, script.game.height)
        log("输入通道：${channel.inputChannelName}（脚本要求 ${script.inputMode.wire}）")

        session = Session(
            root = root,
            channel = channel,
            ocr = ocr,
            keymap = script.keymap,
            log = log,
            shouldStop = shouldStop,
            interaction = script.interaction,
            speed = script.speed,
        )
        session.setReference(script.game.width, script.game.height)
        session.dismissRules = script.dismiss
        session.pressKeys = script.pressKeys
        session.vision = vision
        session.recordProperty = recordProperty

        val launchConfig = script.launch
        log("数据来源：${script.sources.describe()}")
        if (launchConfig != null && launchConfig.slots.isNotEmpty()) {
            log("launch.json 入口名单：${launchConfig.slots.joinToString(" / ")}")
        }

        // 1) 启动游戏
        val ready = try {
            if (launchGame(launchConfig)) advanceToMain() else "launch_failed"
        } catch (cancelled: CancellationException) {
            "cancel_requested"
        }
        if (ready != null) {
            log("未能进入主界面：$ready")
            return Result("failed", emptyMap(), emptyMap(), ready, emptyList())
        }

        // 3) 执行流程
        python?.let { reportStage?.invoke("capturing"); return it(session) }
        val selected = script.stepsOf(flowName)
        val markers = selected.indices.filter { selected[it].action == "business_action" }
        if (markers.isNotEmpty() && markers != listOf(0)) {
            return Result("failed", emptyMap(), emptyMap(), "business_action_requires_single_first_step", emptyList())
        }
        val steps = if (markers.isEmpty()) selected else selected.drop(1)
        if (steps.isEmpty()) {
            return Result("failed", emptyMap(), emptyMap(), "flow_empty:$flowName", emptyList())
        }
        if (markers.isNotEmpty()) {
            val perform = businessMenu ?: return Result("failed", emptyMap(), emptyMap(), "business_action_unavailable", emptyList())
            val reason = try { perform(script.mainHintCandidates()) } catch (_: Exception) { "business_action_unavailable" }
            if (reason != null) return Result("failed", emptyMap(), emptyMap(), reason, emptyList())
        }
        if (steps.none { it.reportsStage() }) reportStage?.invoke("capturing")
        log("执行流程 $flowName：${steps.size} 步")

        val guard = FailureGuard(script.failureRules, log)
        if (guard.enabled) log("失败兜底：${guard.describe()}")

        val runner = StepRunner(
            session = session,
            outputDir = outputDir,
            flowLoader = script::stepsOf,
            flowStack = listOf(flowName),
            checkpointRoot = File(outputDir.parentFile, ".progress/" + CollectionOps.hash(script.game.packageName + "/" + flowName)),
            log = log,
            guard = guard,
            relaunch = { relaunchForGuard(flowName) },
            onShot = onShot,
            reportStage = reportStage,
            decisions = decisions,
            taskFields = taskFields,
            awaitCode = awaitCode,
        )
        val outcomes = try {
            runner.run(steps)
        } catch (e: Exception) {
            listOf(StepRunner.Outcome(flowName, false, reason = "engine_exception:${e.javaClass.simpleName}"))
        }

        // 4) 组装结果
        val failed = outcomes.firstOrNull { !it.ok && !it.skipped }
        val categories = runner.shotCategories.entries.filter { it.value.isNotBlank() }
            .groupBy({ it.value }, { it.key })

        if(failed!=null && !shouldStop()) runCatching { reviewFailure?.invoke(session) }
            .onFailure { log("本地异常分析未完成：${it.javaClass.simpleName}") }
        val stepFailure = failed != null
        val status = when {
            stepFailure -> if (runner.shots.isEmpty()) "failed" else "partial"
            runner.shots.isEmpty() -> "failed"
            else -> "success"
        }
        // 命中 stop 规则时把规则原文带出去，用户才知道为什么停的
        val reason = when {
            failed?.stoppedBy?.isNotBlank() == true ->
                "stopped_by_rule:${failed.stoppedBy}"
            failed != null -> failed.reason
            runner.shots.isEmpty() -> "no_shots"
            else -> ""
        }
        return Result(
            status = status,
            shots = runner.shots,
            categories = categories,
            reason = reason,
            steps = outcomes,
        )
    }

    /**
     * 启动游戏。`launch.json` 存在时按它的配置走，否则保持今天的行为。
     *
     * 手机上和桌面的差别（需求书 §3）：
     * - `slots`：手机上不点"启动器按钮"，但会按名单在当前画面上找包含匹配的
     *   入口文字点一下（有些游戏先出一个"开始游戏"的界面）；
     * - `click_launcher=false`：不点任何入口，直接 `am start`；
     * - `check_after_click`：点完核对前台确实变成了游戏包名；
     * - `click_mode`：手机上没有 SendInput/PostMessage，只记一行日志，不报错。
     *
     * @return false 表示明确拉不起来
     */
    private fun launchGame(config: Script.LaunchConfig?): Boolean {
        log("启动 ${script.game.packageName}")
        session.ensureRunning()
        val launched = root.launch(script.game.packageName, script.game.activity)
        if (!launched) log("启动命令返回失败，仍继续等待前台变化")
        session.waitMs(3_000)

        if (config == null) return true
        if (config.clickMode != "auto") {
            log("click_mode=${config.clickMode} 在手机上无等价物，已忽略（按默认方式）")
        }
        if (!config.clickLauncher || config.slots.isEmpty()) return true

        val timeoutMs = (config.launchTimeoutSeconds * 1000).toLong()
        val deadline = System.currentTimeMillis() + timeoutMs
        for (slot in config.slots) {
            if (session.stopped()) return true
            val point = waitForSlot(slot, deadline)
            if (point == null) {
                // 某一项找不到只记日志，不影响其它项（需求书 §3.3）
                log("入口「$slot」没找到，跳过")
                continue
            }
            log("点启动入口「$slot」→ (${point.first},${point.second})")
            session.tap(point)
            session.waitMs(2_500)
            if (config.checkAfterClick) {
                val fg = root.foregroundPackage()
                if (fg.isNotBlank() && fg != script.game.packageName) {
                    log("点完仍在 $fg，游戏可能还没起来，继续等待")
                }
            }
        }
        return true
    }

    private fun waitForSlot(slot: String, deadline: Long): Pair<Int, Int>? {
        val wanted = slot.replace(Regex("\\s+"), "")
        while (System.currentTimeMillis() < deadline && !shouldStop()) {
            val blocks = runCatching { session.observe() }.getOrDefault(emptyList())
            blocks.firstOrNull { it.text.replace(Regex("\\s+"), "").contains(wanted) }
                ?.let { return it.centerX to it.centerY }
            session.waitMs(1_500)
        }
        return null
    }

    /**
     * 失败规则要求 `relaunch` 时由引擎执行：重新拉起游戏并走回主界面。
     *
     * 手机上的 `relaunch` 是「把游戏拉回前台 + 重新推进」，**不重启 App 自己**
     * （需求书 §2.5）——App 就是宿主，重启会丢掉采集上下文。
     */
    private fun relaunchForGuard(flowName: String) {
        log("失败兜底：重新拉起游戏（流程 $flowName 继续）")
        session.ensureRunning()
        root.forceStop(script.game.packageName)
        session.waitMs(1_500)
        session.ensureRunning()
        root.launch(script.game.packageName, script.game.activity)
        session.waitMs(3_000)
        val ready = advanceToMain()
        if (ready != null) log("重新拉起后仍未进入主界面：$ready")
    }

    /**
     * 进主界面：反复"看屏幕 → 关弹窗 → 点推进按钮"，直到出现主界面特征。
     *
     * 主界面特征的来源：各积木的 `requires` 文本（脚本作者已经写好的，
     * 例如 `requires: {by:"ocr", text:"修仙道"}`）。
     *
     * 每一步都按 `advance[i].offset` 修正点击位置——脚本里「踏入仙途」
     * 这类按钮的文字往往**不**在按钮中心，偏移必须照用。
     *
     * @return null 表示已进入；否则返回失败原因
     */
    private fun advanceToMain(): String? {
        val hints = script.mainHintCandidates()
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        var rounds = 0

        while (System.currentTimeMillis() < deadline && !shouldStop()) {
            rounds++
            val fg = root.foregroundPackage()
            if (fg.isNotBlank() && fg != script.game.packageName) {
                log("前台变成 $fg，重新拉起游戏")
                session.ensureRunning()
                root.launch(script.game.packageName, script.game.activity)
                session.waitMs(2_000)
                continue
            }

            val blocks = runCatching { session.observe() }.getOrDefault(emptyList())
            if (blocks.isEmpty()) {
                // OCR 关着或没识别出来：只能等，不能瞎点
                session.waitMs(2_000)
                continue
            }

            // 主界面特征出现就算就绪
            if (hints.isNotEmpty() && hintHit(blocks, hints)) {
                log("已进入主界面（第 $rounds 轮）")
                return null
            }

            // 先关弹窗
            val cover = script.dismiss.firstOrNull { session.findIn(blocks, it.match) != null }
            if (cover != null) {
                val point = session.findIn(blocks, cover.match)
                if (point != null) {
                    log("关闭弹窗：${cover.label()}")
                    session.applyDismiss(cover, point)
                    session.waitMs(1_500)
                    continue
                }
            }

            // 再点推进按钮（带 offset）
            val advance = script.advance.firstOrNull { session.findIn(blocks, it.match) != null }
            if (advance != null) {
                val base = session.findIn(blocks, advance.match)
                if (base != null) {
                    val target = (base.first + advance.offset.first) to (base.second + advance.offset.second)
                    log("推进：${advance.label()} → (${target.first},${target.second})")
                    session.tap(target)
                    session.waitMs(2_500)
                    continue
                }
            }

            session.waitMs(2_000)
        }
        return if (shouldStop()) "cancel_requested" else "main_not_reached:${hints.joinToString("/")}"
    }

    private fun hintHit(blocks: List<OcrClient.Block>, hints: List<String>): Boolean {
        val text = blocks.joinToString("|") { it.text }
        return hints.any { text.contains(it) }
    }

    private fun isAndroidPackage(name: String): Boolean =
        name.isNotBlank() &&
            !name.endsWith(".exe", ignoreCase = true) &&
            Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""").matches(name)
}
