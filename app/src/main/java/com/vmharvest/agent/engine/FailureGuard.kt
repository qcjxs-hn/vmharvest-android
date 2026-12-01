package com.vmharvest.agent.engine

import android.util.Log
import com.vmharvest.agent.OcrClient

/**
 * 突发失败兜底。对应 `failure.json` 的 `failure.rules`。
 *
 * 与 `steps[].on_missing` 分工不同：那是**某一步**找不到怎么办，
 * 这里是**整体出岔子**时的兜底（卡加载、断线、黑屏、连续失败）。
 *
 * 语义（需求书 §2.4）：
 * - 规则**按顺序**试，**第一条命中就执行**，不再往下匹配；
 * - `wait` / `retry` 有次数上限，防止「卡→等→还卡→等」死循环；
 * - `relaunch` 用完 `rounds` 仍失败就放弃，不无限重试；
 * - `stop` 要写明是哪条规则命中的。
 */
class FailureGuard(
    private val rules: List<FailureRule>,
    private val log: (String) -> Unit,
) {

    companion object {
        private const val TAG = "vmharvest-failure"

        /** 单条规则最多命中几次，防止死循环。 */
        private const val MAX_HITS_PER_RULE = 3

        /** 判定 blank 时整屏亮度的最小极差（0~255）。 */
        private const val BLANK_RANGE_THRESHOLD = 24
    }

    /** 一条规则执行后，调用方该做什么。 */
    sealed class Verdict {
        /** 按原样重跑当前这一步。 */
        object Retry : Verdict()

        /** 跳过当前这一步，继续往下。 */
        object Skip : Verdict()

        /** 已经把游戏重新拉起，需要重新走到主界面。 */
        object Relaunch : Verdict()

        /** 已经关掉了弹窗，重跑当前这一步。 */
        object Dismissed : Verdict()

        /** 停下来，任务失败并上报。 */
        data class Stop(val ruleLabel: String) : Verdict()
    }

    private val hits = mutableMapOf<String, Int>()

    /** 连续失败步数；任一步成功由调用方清零。 */
    var failStreak: Int = 0
        private set

    val enabled: Boolean get() = rules.isNotEmpty()

    fun resetStreak() {
        failStreak = 0
    }

    /**
     * 一步执行完了，登记结果。成功会清零**连续**失败计数。
     */
    fun recordStep(success: Boolean) {
        if (success) failStreak = 0 else failStreak++
    }

    /**
     * 一步失败了：按规则顺序找第一条命中的，执行它并返回处置建议。
     *
     * @param stepReason 这一步失败的原因（含 `timeout` 时判定用）
     * @param blocks 当前帧的 OCR 结果（可能为空）
     * @param frame 当前帧 PNG（判定 blank 用）
     * @param recentFrames 最近几帧的指纹（判定 frozen 用）
     * @param relaunch 真正执行重新拉起的回调
     * @param dismissPopup 真正执行关弹窗的回调，返回是否关掉了
     * @return null 表示没有规则命中，按步骤本来的失败处理
     */
    fun onStepFailure(
        stepReason: String,
        blocks: List<OcrClient.Block>,
        frame: ByteArray?,
        recentFrames: List<String>,
        relaunch: () -> Unit,
        dismissPopup: () -> Boolean,
        shouldStop: () -> Boolean = { false },
    ): Verdict? {
        if (rules.isEmpty()) return null

        val text = blocks.joinToString("|") { it.text }
        for (rule in rules) {
            if (!matches(rule.whenDef, text, blocks, frame, recentFrames, stepReason)) continue

            val label = rule.label()
            val used = hits[rule.whenDef.describe()] ?: 0
            if (used >= MAX_HITS_PER_RULE) {
                // 次数用尽：跳过这条，继续试后面的规则（后面的通常是更狠的兜底）
                log("失败规则已用满 ${MAX_HITS_PER_RULE} 次，跳过：$label")
                continue
            }
            hits[rule.whenDef.describe()] = used + 1
            log("失败规则命中：$label")
            checkCaptureActive(shouldStop)
            return execute(rule, relaunch, dismissPopup, shouldStop).also { checkCaptureActive(shouldStop) }
        }
        return null
    }

    private fun execute(
        rule: FailureRule,
        relaunch: () -> Unit,
        dismissPopup: () -> Boolean,
        shouldStop: () -> Boolean,
    ): Verdict = when (val action = rule.action) {
        FailureAction.Retry -> Verdict.Retry
        FailureAction.Skip -> Verdict.Skip
        is FailureAction.Wait -> {
            log("等待 ${action.seconds} 秒后重试")
            waitForCapture((action.seconds * 1000).toLong(), shouldStop)
            Verdict.Retry
        }
        is FailureAction.Dismiss -> {
            val closed = runCatching { dismissPopup() }.getOrDefault(false)
            if (closed) {
                log("已按 ${action.press} 关掉弹窗，重试当前步骤")
                Verdict.Dismissed
            } else {
                log("按 ${action.press} 后没能关掉弹窗，重试当前步骤")
                Verdict.Retry
            }
        }
        is FailureAction.Relaunch -> {
            log("重新拉起游戏（最多 ${action.rounds} 轮）")
            checkCaptureActive(shouldStop)
            relaunch()
            Verdict.Relaunch
        }
        FailureAction.Stop -> Verdict.Stop(rule.label())
    }

    // --- 判定 -------------------------------------------------------------

    private fun matches(
        whenDef: FailureWhen,
        text: String,
        blocks: List<OcrClient.Block>,
        frame: ByteArray?,
        recentFrames: List<String>,
        stepReason: String,
    ): Boolean = when (whenDef) {
        is FailureWhen.Text -> squash(text).contains(squash(whenDef.text))
        is FailureWhen.FailStreak -> failStreak >= whenDef.count
        is FailureWhen.Frozen -> {
            val tail = recentFrames.takeLast(whenDef.frames)
            tail.size >= whenDef.frames && tail.distinct().size == 1
        }
        FailureWhen.Blank -> frame?.let { isBlank(it) } ?: false
        FailureWhen.Timeout -> stepReason.contains("timeout", ignoreCase = true)
                || stepReason.contains("超时")
        FailureWhen.EmptyOcr -> blocks.isEmpty()
    }

    private fun squash(value: String): String =
        value.replace(Regex("\\s+"), "").lowercase()

    /**
     * 全黑 / 全白判定：只看亮度极差。
     *
     * 完整解码 PNG 太重（每帧几十毫秒且要 Bitmap），这里用**字节采样**近似：
     * 全黑/全白截图压缩率极高、字节分布极窄。真正需要精确判定时再换 Bitmap。
     */
    private fun isBlank(png: ByteArray): Boolean {
        if (png.isEmpty()) return true
        // 采样中段（跳过 PNG 头与尾部 CRC），看字节是否几乎单一
        val start = minOf(png.size - 1, 256)
        val end = maxOf(start + 1, png.size - 64)
        val step = maxOf(1, (end - start) / 4096)
        var min = 255
        var max = 0
        var i = start
        while (i < end) {
            val v = png[i].toInt() and 0xFF
            if (v < min) min = v
            if (v > max) max = v
            i += step
        }
        return (max - min) <= BLANK_RANGE_THRESHOLD
    }

    fun describe(): String =
        if (rules.isEmpty()) "无失败规则"
        else rules.joinToString("；") { it.label() }
}
