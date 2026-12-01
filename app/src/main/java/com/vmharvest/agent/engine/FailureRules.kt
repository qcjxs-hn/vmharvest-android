package com.vmharvest.agent.engine

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * `dismiss` 规则与 `failure` 规则的数据模型。
 *
 * 对齐 `vmharvest/rules.py::_parse_dismiss` 与 `failure.json` 契约
 * （见 `vmharvest-studio/docs/android-failure-launch-spec.md`）。
 *
 * ## 为什么要单独建模
 *
 * 之前 `dismiss` 被解析成 `List<Match>`，**动作（press / key / tap）没有地方存**。
 * 结果就是 studio 推来的 `{"match":{...},"press":"esc"}` 取到内层 match、
 * `Match.parse` 找不到 `by` 抛异常，再被 `getOrNull()` 静默吞掉——
 * 「按 ESC 关弹窗」这类规则一条都读不出来，而且日志里一行都没有。
 */

/** 弹窗命中后要做什么。null 表示"点命中的文字本身"。 */
sealed class DismissAction {
    /** `{"press":"esc"}`——按真实按键。 */
    data class Press(val key: String) : DismissAction()

    /** `{"key":"back"}`——只允许 back / home。 */
    data class Key(val name: String) : DismissAction()

    /** `{"tap":[x,y]}`——点绝对坐标（整数像素，不是比例）。 */
    data class Tap(val x: Int, val y: Int) : DismissAction()

    fun describe(): String = when (this) {
        is Press -> "按键 $key"
        is Key -> "键 $name"
        is Tap -> "点 ($x,$y)"
    }
}

/** 一条弹窗规则：认到什么 → 做什么。 */
data class DismissRule(val match: Match, val action: DismissAction?) {
    fun label(): String = match.label() + (action?.let { " → ${it.describe()}" } ?: " → 点文字")
}

/**
 * 失败兜底的触发条件（`failure.rules[].when`）。
 *
 * 六种全部实现，不静默忽略任何一种。
 */
sealed class FailureWhen {
    /** 屏幕上出现某段文字（包含匹配）。 */
    data class Text(val text: String) : FailureWhen()

    /** 连续 N 步失败。 */
    data class FailStreak(val count: Int) : FailureWhen()

    /** 连拍 N 帧画面没变。 */
    data class Frozen(val frames: Int) : FailureWhen()

    /** 全黑 / 全白。 */
    object Blank : FailureWhen()

    /** 某一步超时。 */
    object Timeout : FailureWhen()

    /** OCR 一个字的没认出来。 */
    object EmptyOcr : FailureWhen()

    fun describe(): String = when (this) {
        is Text -> "画面出现「$text」"
        is FailStreak -> "连续 $count 步失败"
        is Frozen -> "画面连续 $frames 帧未变"
        Blank -> "画面全黑/全白"
        Timeout -> "步骤超时"
        EmptyOcr -> "OCR 未识别到文字"
    }

    companion object {
        fun parse(json: JSONObject): FailureWhen? = when (json.optString("when").trim()) {
            "text" -> {
                val text = json.optString("text").trim()
                if (text.isEmpty()) null else Text(text)
            }
            "fail_streak" -> FailStreak(json.optInt("count", 2).coerceAtLeast(1))
            "frozen" -> Frozen(json.optInt("frames", 3).coerceAtLeast(2))
            "blank" -> Blank
            "timeout" -> Timeout
            "empty_ocr" -> EmptyOcr
            else -> null
        }
    }
}

/** 失败兜底的处理动作（`failure.rules[].action`）。 */
sealed class FailureAction {
    /** 重新拉起游戏再跑，`rounds` 是用完几次仍失败才放弃。 */
    data class Relaunch(val rounds: Int) : FailureAction()

    object Retry : FailureAction()
    object Skip : FailureAction()

    /** 关掉弹窗再试，`press` 默认 esc。 */
    data class Dismiss(val press: String) : FailureAction()

    object Stop : FailureAction()

    data class Wait(val seconds: Double) : FailureAction()

    fun describe(): String = when (this) {
        is Relaunch -> "重新启动（最多 $rounds 轮）"
        Retry -> "重试当前步骤"
        Skip -> "跳过当前步骤"
        is Dismiss -> "按 $press 关弹窗"
        Stop -> "停止并上报"
        is Wait -> "等待 ${seconds}秒"
    }

    companion object {
        fun parse(json: JSONObject): FailureAction? = when (json.optString("action").trim()) {
            "relaunch" -> Relaunch(json.optInt("rounds", 1).coerceAtLeast(1))
            "retry" -> Retry
            "skip" -> Skip
            "dismiss" -> Dismiss(json.optString("press").trim().ifBlank { "esc" })
            "stop" -> Stop
            "wait" -> Wait(json.optDouble("seconds", 10.0).coerceAtLeast(0.0))
            else -> null
        }
    }
}

/** 一条完整的失败规则：什么时候 → 干什么。 */
data class FailureRule(val whenDef: FailureWhen, val action: FailureAction) {
    fun label(): String = "${whenDef.describe()} → ${action.describe()}"
}

/**
 * 解析 `dismiss` 数组。**逐条容错**，与桌面端"整份失败"不同——
 * 手机上一条坏规则不该把整个脚本干掉。
 */
internal fun parseDismissRules(array: JSONArray?, where: String = "dismiss"): List<DismissRule> {
    if (array == null) return emptyList()
    val rules = mutableListOf<DismissRule>()
    for (i in 0 until array.length()) {
        val item = array.optJSONObject(i) ?: run {
            Log.w(TAG, "$where[$i] 不是对象，已跳过")
            null
        } ?: continue
        val rule = runCatching { parseDismissItem(item) }
            .onFailure { Log.w(TAG, "$where[$i] 解析失败，已跳过：${it.message}（原文 ${item}）") }
            .getOrNull()
        if (rule != null) rules.add(rule) else Unit
    }
    return rules
}

private fun parseDismissItem(item: JSONObject): DismissRule {
    val hasMatch = item.has("match")
    val matchObj = item.optJSONObject("match")
    return when {
        item.has("press") -> {
            val match = Match.parse(requireMatch(matchObj, "press"))
            val key = item.optString("press").trim().lowercase()
            require(key.isNotEmpty()) { "press 不能为空" }
            DismissRule(match, DismissAction.Press(key))
        }
        item.has("key") -> {
            val match = Match.parse(requireMatch(matchObj, "key"))
            val name = item.optString("key").trim().lowercase()
            require(name == "back" || name == "home") { "key 只能是 back 或 home，收到 $name" }
            DismissRule(match, DismissAction.Key(name))
        }
        item.has("tap") -> {
            val match = Match.parse(requireMatch(matchObj, "tap"))
            val arr = item.optJSONArray("tap") ?: throw IllegalArgumentException("tap 必须是 [x,y]")
            require(arr.length() >= 2) { "tap 必须是 [x,y]" }
            // 必须是整数像素：写 0.5 会被截断成 0，等于点到左上角，所以明确拒绝
            val x = arr.opt(0)
            val y = arr.opt(1)
            require(x is Int && y is Int) { "tap 必须是两个整数像素（不是比例），收到 $x,$y" }
            DismissRule(match, DismissAction.Tap(x, y))
        }
        hasMatch -> throw IllegalArgumentException("有 match 但没有动作（press/key/tap），写法非法")
        else -> DismissRule(Match.parse(item), null)
    }
}

/** `{"match":{...}}` 里的 match 只有一种情况能省：写成了缺 match 的老式按键规则。 */
private fun requireMatch(matchObj: JSONObject?, action: String): JSONObject =
    matchObj ?: throw IllegalArgumentException("$action 规则缺少 match")

/**
 * 解析 `failure` 段：优先 `rules[]`，否则按老结构翻（`abort_after` / `relaunch` / `guard`…）。
 *
 * 老结构换算规则照抄需求书 §2.2（与 studio `model._legacy_rules` 一致）：
 * ```
 * { "abort_after": 2, "relaunch": true, "relaunch_rounds": 3,
 *   "guard": {"blank": true, "frozen": true}, "frozen_frames": 5 }
 * ```
 */
internal fun parseFailureRules(raw: JSONObject?): List<FailureRule> {
    if (raw == null) return emptyList()
    val rulesArray = raw.optJSONArray("rules")
    if (rulesArray != null) {
        val rules = mutableListOf<FailureRule>()
        for (i in 0 until rulesArray.length()) {
            val item = rulesArray.optJSONObject(i) ?: continue
            val whenDef = FailureWhen.parse(item)
            val action = FailureAction.parse(item)
            when {
                whenDef == null -> Log.w(TAG, "failure.rules[$i] 的 when 不认识，已跳过：${item.optString("when")}")
                action == null -> Log.w(TAG, "failure.rules[$i] 的 action 不认识，已跳过：${item.optString("action")}")
                else -> rules.add(FailureRule(whenDef, action))
            }
        }
        return rules
    }
    return legacyFailureRules(raw)
}

/** 老结构 → 新结构，语义等价，顺序与 studio 一致。 */
private fun legacyFailureRules(raw: JSONObject): List<FailureRule> {
    val rules = mutableListOf<FailureRule>()
    val abortAfter = raw.optInt("abort_after", 0)
    val relaunchRounds = raw.optInt("relaunch_rounds", 1).coerceAtLeast(1)
    if (abortAfter > 0 && raw.optBoolean("relaunch", false)) {
        rules.add(FailureRule(FailureWhen.FailStreak(abortAfter), FailureAction.Relaunch(relaunchRounds)))
    }
    val guard = raw.optJSONObject("guard")
    if (guard != null) {
        if (guard.optBoolean("blank", false)) {
            rules.add(FailureRule(FailureWhen.Blank, FailureAction.Stop))
        }
        if (guard.optBoolean("frozen", false)) {
            rules.add(
                FailureRule(
                    FailureWhen.Frozen(raw.optInt("frozen_frames", 5).coerceAtLeast(2)),
                    FailureAction.Stop,
                ),
            )
        }
    }
    if (rules.isNotEmpty()) {
        Log.i(TAG, "failure 段是老的固定字段结构，已换算成 ${rules.size} 条规则")
    }
    return rules
}

private const val TAG = "vmharvest-script"
