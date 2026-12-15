package com.vmharvest.agent.engine

import org.json.JSONObject

/** Shared flow.json speed presets. An explicit per-step value always wins. */
data class SpeedSpec(val preset: String = "normal", val afterWait: Double = 0.5,
                     val retries: Int = 3, val missingWait: Double = 1.0) {
    fun apply(step: Step): Step = step.copy(
        afterWait = if (step.explicitAfterWait || step.afterWait != 0.5) step.afterWait else afterWait,
        retries = if (step.explicitRetries || step.retries != 3) step.retries else retries,
    )

    companion object {
        fun parse(raw: Any?): SpeedSpec {
            if (raw == null || raw == JSONObject.NULL) return SpeedSpec()
            require(raw is JSONObject) { "speed 必须是对象" }
            require(raw.keys().asSequence().all { it in setOf("preset", "after_wait", "retries", "missing_wait") }) {
                "speed 含有不支持的字段"
            }
            val preset = raw.optString("preset", "normal").trim().lowercase()
            val defaults = when (preset) {
                "slow" -> SpeedSpec(preset, 1.0, 3, 1.5)
                "normal" -> SpeedSpec()
                "fast" -> SpeedSpec(preset, 0.2, 3, 0.4)
                "turbo" -> SpeedSpec(preset, 0.05, 2, 0.2)
                else -> error("speed.preset 只支持 slow / normal / fast / turbo")
            }
            fun number(key: String, fallback: Double, max: Double): Double {
                if (!raw.has(key)) return fallback
                val value = raw.opt(key)
                require(value is Number && value.toDouble().isFinite() && value.toDouble() in 0.0..max) {
                    "speed.$key 超出范围 0~$max"
                }
                return value.toDouble()
            }
            val retries = number("retries", defaults.retries.toDouble(), 10.0)
            require(retries % 1.0 == 0.0) { "speed.retries 必须是整数" }
            return defaults.copy(afterWait = number("after_wait", defaults.afterWait, 5.0),
                retries = retries.toInt(), missingWait = number("missing_wait", defaults.missingWait, 5.0))
        }
    }
}
