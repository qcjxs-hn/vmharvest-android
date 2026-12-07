package com.vmharvest.agent.engine

import android.util.Log
import com.vmharvest.agent.RootShell

/**
 * 输入通道选择与自动回落。
 *
 * 脚本用 `input.mode` 指定用哪个通道；这里负责：
 * 1. 按指定顺序尝试，挑第一个可用的
 * 2. 运行期连续失败超过阈值就**单向**降级到 shell
 * 3. 每次切换都记日志，便于排查「为什么这次没走 uinput」
 *
 * 降级单向：退到 shell 就不再往上试。否则一个时好时坏的通道会让流程
 * 反复踩坑，而且问题极难定位。
 */
class InputChannels(
    private val root: RootShell,
    private val log: (String) -> Unit,
) {

    companion object {
        private const val TAG = "vmharvest-input"

        /** 连续失败这么多次就降级。 */
        private const val FAILURE_THRESHOLD = 3
    }

    /** shell 保底通道，永远存在、永远可用。 */
    private val shell = ShellInputChannel(root)

    /** 当前生效的通道，界面和日志读它。 */
    @Volatile
    var active: InputChannel = shell
        private set

    /** 已经降级到 shell 之后不再往上尝试。 */
    private var degraded = false

    private var failureStreak = 0

    /**
     * 按脚本指定的模式选通道。
     *
     * @return 实际生效的通道名（可能是降级后的）
     */
    fun connect(mode: InputMode): String {
        if (degraded) {
            log("输入通道已降级为 ${shell.name}，本次不再重试其他通道")
            active = shell
            return shell.name
        }
        val ordered: MutableList<InputChannel> = mutableListOf()
        when (mode) {
            InputMode.SHELL -> Unit
            InputMode.UINPUT -> ordered.add(uinputChannel())
            InputMode.SENDEVENT -> probeTouch()?.let { ordered.add(SendeventInputChannel(root, it)) }
            InputMode.AUTO -> {
                ordered.add(uinputChannel())
                probeTouch()?.let { ordered.add(SendeventInputChannel(root, it)) }
            }
        }
        ordered.add(shell)

        for (channel in ordered) {
            val available = runCatching { channel.isAvailable() }.getOrDefault(false)
            if (!available) {
                if (channel !== shell) {
                    val why = (channel as? UinputInputChannel)?.lastError
                    log("输入通道 ${channel.name} 不可用${if (why.isNullOrBlank()) "" else "（$why）"}，跳过")
                }
                continue
            }
            // 有副作用的通道要在这里真正建起来，建不起来就继续往下试
            val connected = runCatching { channel.connect() }.getOrDefault(false)
            if (!connected) {
                if (channel !== shell) {
                    val why = (channel as? UinputInputChannel)?.lastError
                    log("输入通道 ${channel.name} 建立失败${if (why.isNullOrBlank()) "" else "（$why）"}，跳过")
                }
                runCatching { channel.close() }
                continue
            }
            if (active.name != channel.name) {
                log("输入通道：${channel.name}（脚本要求 ${mode.wire}）")
                active.close()
                active = channel
            }
            failureStreak = 0
            return channel.name
        }
        active = shell
        return shell.name
    }

    /**
     * uinput 通道需要屏幕尺寸来定触摸范围。
     *
     * 分辨率读一次就缓存——`wm size` 每次要起进程，不值得反复问。
     * 同一个实例复用到 [close] 为止，避免建设备/销毁设备来回折腾。
     */
    private var uinput: UinputInputChannel? = null

    private fun uinputChannel(): UinputInputChannel {
        uinput?.let { return it }
        val size = screenSize() ?: (720 to 1280)
        val channel = UinputInputChannel(root, size.first, size.second)
        uinput = channel
        return channel
    }

    private var cachedSize: Pair<Int, Int>? = null

    private fun screenSize(): Pair<Int, Int>? {
        cachedSize?.let { return it }
        val text = runCatching { root.run("wm", "size").text }.getOrNull() ?: return null
        val match = Regex("""(\d+)x(\d+)""").find(text) ?: return null
        val size = match.groupValues[1].toInt() to match.groupValues[2].toInt()
        cachedSize = size
        return size
    }

    private fun probeTouch(): SendeventInputChannel.Companion.TouchDevice? =
        runCatching { SendeventInputChannel.probe(root) }
            .onFailure { Log.w(TAG, "触摸设备探测异常：${it.message}") }
            .getOrNull()

    /**
     * 执行一次输入，失败计数，超阈值降级。
     *
     * 注意：非点击类操作（key / inputText）shell 和 sendevent 走的是同一套
     * root 实现，失败时不该触发降级——降级只针对触摸类操作。
     */
    private fun execute(operation: String, touch: Boolean, action: (InputChannel) -> Boolean): Boolean {
        val channel = active
        val ok = runCatching { action(channel) }.getOrElse { e ->
            Log.w(TAG, "$operation 异常（${channel.name}）：${e.message}")
            false
        }
        if (ok) {
            failureStreak = 0
            return true
        }
        if (!touch) return false
        failureStreak++
        Log.w(TAG, "$operation 失败（${channel.name}），连续 $failureStreak 次")
        if (failureStreak >= FAILURE_THRESHOLD && channel.name != shell.name) {
            log("输入通道 ${channel.name} 连续失败 $failureStreak 次，降级到 ${shell.name}")
            runCatching { channel.close() }
            active = shell
            degraded = true
            failureStreak = 0
        }
        return false
    }

    fun tap(x: Int, y: Int): Boolean = execute("tap", touch = true) { it.tap(x, y) }

    fun timedTap(x: Int, y: Int, durationMs: Int): Boolean =
        execute("tap", touch = true) { it.timedTap(x, y, durationMs) }

    fun longPress(x: Int, y: Int, durationMs: Int): Boolean =
        execute("longPress", touch = true) { it.longPress(x, y, durationMs) }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean =
        execute("swipe", touch = true) { it.swipe(x1, y1, x2, y2, durationMs) }

    fun key(code: String): Boolean = execute("key", touch = false) { it.key(code) }

    fun keyCode(code: Int): Boolean = execute("keyCode", touch = false) { it.keyCode(code) }

    fun inputText(text: String): Boolean = execute("inputText", touch = false) { it.inputText(text) }

    /** 一次任务结束：释放资源，重置降级标记（下个任务重新按脚本选）。 */
    fun close() {
        runCatching { active.close() }
        // 被跳过但可能已经建设备的通道也要收掉，否则系统里会残留虚拟输入设备
        runCatching { uinput?.close() }
        uinput = null
        active = shell
        degraded = false
        failureStreak = 0
    }
}
