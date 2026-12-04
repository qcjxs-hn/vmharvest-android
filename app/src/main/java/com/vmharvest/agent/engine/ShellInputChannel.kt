package com.vmharvest.agent.engine

import android.util.Log
import com.vmharvest.agent.RootShell

/**
 * 只用 `input` 命令的通道。**永远可用**，是所有其他通道的保底。
 *
 * 批量优化：连续的执行都塞进同一个 `su` 会话里跑，省掉每次重新 `su` 的
 * 进程启动开销。`input tap` 本身仍然是一个新进程，但 `su` 这一层省下来了。
 * 实测 `su` 启动约占单次点击总耗时的一半以上。
 */
class ShellInputChannel(private val root: RootShell) : InputChannel {

    companion object {
        private const val TAG = "vmharvest-input-shell"
    }

    override val name: String = "shell(input)"

    override fun isAvailable(): Boolean = true

    override fun tap(x: Int, y: Int): Boolean =
        run("input", "tap", x.toString(), y.toString())

    /**
     * 长按用 `input swipe` 原地不动实现。
     * 注意：部分 ROM 会把同起止点识别成单击，所以 uinput 通道优先时会在那边做真长按。
     */
    override fun longPress(x: Int, y: Int, durationMs: Int): Boolean =
        run(
            "input", "swipe", x.toString(), y.toString(), x.toString(), y.toString(),
            durationMs.coerceAtLeast(400).toString(),
        )

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean =
        run(
            "input", "swipe", x1.toString(), y1.toString(), x2.toString(), y2.toString(),
            durationMs.toString(),
        )

    override fun key(code: String): Boolean = run("input", "keyevent", code)

    override fun keyCode(code: Int): Boolean = run("input", "keyevent", code.toString())

    override fun inputText(text: String): Boolean {
        if (text.any { it.code > 127 }) {
            // input text 只接受 ASCII，中文要另想办法。
            // 如实失败，不静默吞掉——吞掉的话上层会以为填成功了。
            Log.w(TAG, "input text 不支持中文：$text")
            return false
        }
        return run("input", "text", text.replace(" ", "%s"))
    }

    private fun run(vararg args: String): Boolean =
        root.run(args[0], *args.drop(1).toTypedArray()).ok
}
