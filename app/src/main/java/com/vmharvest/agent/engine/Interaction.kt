package com.vmharvest.agent.engine

import org.json.JSONObject

data class Interaction(
    val naturalClick: Boolean = false,
    val adaptiveScroll: Boolean = false,
    val confirmScreen: Boolean = false,
    val contactMs: Int = 80,
    val sampleMs: Int = 200,
    val stableFrames: Int = 2,
) {
    companion object {
        fun parse(input: JSONObject?): Interaction {
            if (input == null) return Interaction()
            fun flag(key: String): Boolean {
                if (!input.has(key)) return false
                return input.opt(key) as? Boolean ?: error("input.$key 必须是布尔值")
            }
            fun number(key: String, default: Int, range: IntRange): Int {
                if (!input.has(key)) return default
                val value = input.opt(key)
                require(value is Int && value in range) { "input.$key 必须是 ${range.first} 到 ${range.last} 的整数" }
                return value
            }
            return Interaction(flag("natural_click"), flag("adaptive_scroll"), flag("confirm_screen"),
                number("contact_ms", 80, 20..200), number("sample_ms", 200, 50..2000),
                number("stable_frames", 2, 2..10))
        }
    }

    fun <T> settle(timeout: Double, wait: (Long) -> Unit, read: () -> Triple<T, IntArray, Boolean>): Pair<T, Boolean> {
        val end = System.nanoTime() + (timeout * 1e9).toLong()
        var previous: IntArray? = null
        var previousReady = false
        var count = 0
        while (true) {
            val (value, sample, ready) = read()
            count = if (previous != null && ready == previousReady && ScrollFrame.same(previous, sample)) count + 1 else 1
            if (count >= stableFrames && ready) return value to true
            val remaining = end - System.nanoTime()
            if (remaining <= 0) {
                check(count >= stableFrames) { "观察超时，画面仍未稳定" }
                return value to false
            }
            previous = sample
            previousReady = ready
            wait(minOf(sampleMs.toLong(), (remaining + 999999) / 1000000))
        }
    }
}
