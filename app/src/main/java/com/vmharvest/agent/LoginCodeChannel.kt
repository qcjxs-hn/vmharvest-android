package com.vmharvest.agent

import java.io.Closeable
import java.util.UUID
import java.util.concurrent.CancellationException

/** Short-lived, task-bound SMS channel. Codes are held only in memory and never logged. */
internal class LoginCodeChannel(
    private val claim: DispatcherClient.Claim,
    private val client: DispatcherClient,
    private val active: () -> Unit,
    private val wait: (Long) -> Unit,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) : Closeable {
    private val challenge = UUID.randomUUID().toString().replace("-", "")
    private var opened = false
    private var value = ""
    fun current(): String = value

    fun await(seconds: Double): Boolean {
        active()
        if (value.isNotEmpty()) return true
        require(claim.gameId in setOf(9004, 9005)) { "本游戏未提供手机验证码通道" }
        require(seconds.isFinite() && seconds > 0) { "验证码等待时间必须大于零" }
        val limit = if (claim.gameId == 9004) 180_000L else 300_000L
        val budget = (seconds * 1000).toLong().coerceAtMost(limit)
        val deadline = now() + budget
        // Mark it before sending: if the response is lost, finally still closes the same challenge.
        opened = true
        client.loginChallenge(claim, challenge, budget)
        while (now() < deadline) {
            active()
            val reply = client.loginCode(claim, challenge)
            active()
            if (reply.optBoolean("expired")) return false
            val code = reply.optString("code")
            if (code.isNotEmpty()) {
                require(reply.optString("task_id") == claim.taskId && reply.optString("challenge_id") == challenge &&
                    code.matches(Regex("[0-9]{6}"))) { "验证码回执与当前任务不匹配" }
                value = code
                return true
            }
            wait(minOf(1000L, (deadline - now()).coerceAtLeast(0)))
        }
        return false
    }

    override fun close() {
        value = ""
        if (opened) {
            opened = false
            try { client.closeLoginCode(claim, challenge) } catch (_: Exception) { /* server also enforces expiry */ }
        }
    }
}
