package com.vmharvest.agent.engine

import com.vmharvest.agent.RootShell
import kotlin.math.roundToInt
import kotlin.random.Random

internal class InputPacer(
    level: Int,
    private val shouldStop: () -> Boolean = { false },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wait: (Long) -> Unit = { waitForCapture(it, shouldStop) },
) {
    private val intervalMs = level * 100L
    private var lastInput: Long? = null

    @Synchronized
    fun beforeInput() {
        if (intervalMs == 0L) return
        checkCaptureActive(shouldStop)
        val now = nowMs()
        val missing = lastInput?.let { it + intervalMs - now } ?: 0L
        if (missing > 0) wait(missing + Random.nextLong(missing / 5 + 1))
        lastInput = nowMs()
    }
}

/**
 * 设备通道：把脚本坐标换算成设备坐标，再交给 [InputChannels] 里的具体通道。
 *
 * 移植自 `vmharvest/vmharvest/channels.py::ControlChannel`，砍掉了电脑端才有的
 * adb / key-window 分支。
 *
 * **坐标换算**：脚本里的坐标按参考分辨率（通常 720×1280）写，实际设备分辨率
 * 可能不同，这里统一按比例换算，保证同一份脚本在 720p 和 1080p 上都能用。
 *
 * **输入注入**拆到了 [InputChannels]：`input` 命令 / uinput / sendevent 各有
 * 实现，由脚本 `input.mode` 选择，连接时决定，运行期失败会自动降级。
 * 截图、启动、取前台包仍然是 root shell（这几项没有替代方案）。
 */
class DeviceChannel(
    private val root: RootShell,
    referenceWidth: Int = 720,
    referenceHeight: Int = 1280,
    /** 输入通道。传 null 时只建 shell 保底通道。 */
    inputChannels: InputChannels? = null,
    private val log: (String) -> Unit = {},
) {

    private var refWidth = referenceWidth
    private var refHeight = referenceHeight
    private var actualWidth = 0
    private var actualHeight = 0

    /** 输入注入通道。 */
    private val inputs: InputChannels = inputChannels ?: InputChannels(root, log)
    private var inputPacer = InputPacer(0)
    var contactMs = 0

    fun setInputPace(level: Int, shouldStop: () -> Boolean) {
        inputPacer = InputPacer(level, shouldStop)
    }

    /** 当前实际生效的输入通道名（界面/日志展示用）。 */
    val inputChannelName: String get() = inputs.active.name

    fun setReference(w: Int, h: Int) {
        refWidth = w
        refHeight = h
    }

    /**
     * 连设备：读一次真实分辨率，并按脚本要求选好输入通道。
     *
     * @param mode 脚本 `input.mode`；默认 AUTO
     */
    fun connect(mode: InputMode = InputMode.AUTO) {
        val size = root.screenSize()
        actualWidth = size.first
        actualHeight = size.second
        inputs.connect(mode)
    }

    /** 参考坐标 → 实际坐标。 */
    private fun map(point: Pair<Int, Int>): Pair<Int, Int> {
        if (actualWidth <= 0 || actualHeight <= 0) return point
        if (actualWidth == refWidth && actualHeight == refHeight) return point
        val x = (point.first * actualWidth.toFloat() / refWidth).roundToInt()
        val y = (point.second * actualHeight.toFloat() / refHeight).roundToInt()
        return x to y
    }

    fun tap(x: Int, y: Int): Boolean {
        inputPacer.beforeInput()
        val (ax, ay) = map(x to y)
        return if (contactMs > 0) inputs.timedTap(ax, ay, contactMs) else inputs.tap(ax, ay)
    }

    fun longPress(x: Int, y: Int, durationMs: Int): Boolean {
        inputPacer.beforeInput()
        val (ax, ay) = map(x to y)
        return inputs.longPress(ax, ay, durationMs)
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        inputPacer.beforeInput()
        val (ax1, ay1) = map(x1 to y1)
        val (ax2, ay2) = map(x2 to y2)
        return inputs.swipe(ax1, ay1, ax2, ay2, durationMs)
    }

    fun key(code: String): Boolean {
        inputPacer.beforeInput()
        return inputs.key(code)
    }

    /** 直接发 Android 键码（`match.by="press"` 用，比如 Esc=111）。 */
    fun keyCode(code: Int): Boolean {
        inputPacer.beforeInput()
        return inputs.keyCode(code)
    }

    fun inputText(text: String): Boolean {
        inputPacer.beforeInput()
        return inputs.inputText(text)
    }

    // --- 以下仍走 root shell：这些没有别的实现 ---------------------------

    fun motion(phase: String, point: Pair<Int,Int>) {
        require(phase in setOf("DOWN","MOVE","UP"))
        if (phase == "DOWN") inputPacer.beforeInput()
        val (x,y) = map(point)
        check(root.run("input","motionevent",phase,x.toString(),y.toString()).ok) { "设备未接收触摸手势 $phase" }
    }

    fun screencap(): ByteArray = root.screenshot()

    fun launch(packageName: String, activity: String) =
        root.launch(packageName, activity)

    fun foregroundPackage(): String = root.foregroundPackage()

    fun screenSize(): Pair<Int, Int> = actualWidth to actualHeight

    /** 任务结束释放通道资源。 */
    fun close() = inputs.close()
}
