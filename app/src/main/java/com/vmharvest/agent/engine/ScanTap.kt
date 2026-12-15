package com.vmharvest.agent.engine

import com.vmharvest.agent.OcrClient

/** Re-observe after each contact. A target already in the list is not evidence of selection. */
internal object ScanTap {
    fun run(step: Step, observe: () -> List<OcrClient.Block>, tap: (Pair<Int, Int>) -> Boolean,
            scroll: () -> Boolean, wait: (Long) -> Unit, active: () -> Unit,
            now: () -> Long = { System.nanoTime() / 1_000_000 }): Boolean {
        val match = requireNotNull(step.match)
        val region = requireNotNull(match.region)
        require(match.text.isNotBlank()) { "scan_tap 缺少目标文字" }
        fun Rect.contains(x: Int, y: Int) = x in left until right && y in top until bottom
        fun target(b: OcrClient.Block) = b.score >= match.scoreMin &&
            if (match.contains) b.text.contains(match.text) else b.text == match.text
        val visited = mutableListOf<Rect>()
        var pages = 0
        val deadline = now() + (step.timeout * 1000).toLong()
        while (now() < deadline) {
            active()
            val candidates = observe().filter { b -> b.text.isNotBlank() && b.score >= match.scoreMin &&
                region.contains(b.centerX, b.centerY) &&
                step.scanSkip.none { it.contains(b.centerX, b.centerY) } &&
                visited.none { it.contains(b.centerX, b.centerY) }
            }.sortedWith(compareBy({ it.top }, { it.left }))
            val next = candidates.firstOrNull()
            if (next == null) {
                if (pages < step.scanMaxScroll && step.fromPoint != null && step.toPoint != null) {
                    active(); if (!scroll()) return false
                    pages++; visited.clear(); wait((step.afterWait * 1000).toLong()); continue
                }
                if (step.afterText.isNotBlank()) {
                    active()
                    val last = observe().firstOrNull { it.text.contains(step.afterText) &&
                        it.score >= match.scoreMin && region.contains(it.centerX, it.centerY) &&
                        visited.none { r -> r.contains(it.centerX, it.centerY) } }
                    if (last != null) {
                        active(); if (!tap(last.centerX to last.centerY)) return false
                        wait((step.afterWait * 1000).toLong()); return true
                    }
                }
                return false
            }
            active()
            if (!tap(next.centerX to next.centerY)) return false
            visited.add(Rect(next.left, next.top, next.right, next.bottom))
            wait((step.afterWait * 1000).toLong())
            active()
            if (observe().any { target(it) && !region.contains(it.centerX, it.centerY) }) return true
        }
        active()
        return false
    }
}
