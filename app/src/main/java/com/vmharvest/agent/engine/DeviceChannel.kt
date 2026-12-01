package com.vmharvest.agent.engine

import com.vmharvest.agent.RootShell
import kotlin.math.roundToInt

/**
 * 设备通道：手机上唯一的实现是 root。
 *
 * 移植自 `vmharvest/vmharvest/channels.py::ControlChannel`，但砍掉了
 * 电脑端才有的 adb / key-window / accessibility 分支——手机上只走 `su`。
 *
 * **坐标换算**：脚本里的坐标按参考分辨率（通常 720×1280）写，
 * 实际设备分辨率可能不同，这里统一按比例换算，保证同一份脚本
 * 在 720p 和 1080p 上都能用。
 */
class DeviceChannel(
    private val root: RootShell,
    referenceWidth: Int = 720,
    referenceHeight: Int = 1280,
) {

    private var refWidth = referenceWidth
    private var refHeight = referenceHeight
    private var actualWidth = 0
    private var actualHeight = 0

    fun setReference(w: Int, h: Int) {
        refWidth = w
        refHeight = h
    }

    /** 连设备：读一次真实分辨率。 */
    fun connect() {
        val size = root.screenSize()
        actualWidth = size.first
        actualHeight = size.second
    }

    /** 参考坐标 → 实际坐标。 */
    private fun map(point: Pair<Int, Int>): Pair<Int, Int> {
        if (actualWidth <= 0 || actualHeight <= 0) return point
        if (actualWidth == refWidth && actualHeight == refHeight) return point
        val x = (point.first * actualWidth.toFloat() / refWidth).roundToInt()
        val y = (point.second * actualHeight.toFloat() / refHeight).roundToInt()
        return x to y
    }

    fun tap(x: Int, y: Int) {
        val (ax, ay) = map(x to y)
        root.tap(ax, ay)
    }

    fun longPress(x: Int, y: Int, durationMs: Int) {
        val (ax, ay) = map(x to y)
        root.longPress(ax, ay, durationMs)
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        val (ax1, ay1) = map(x1 to y1)
        val (ax2, ay2) = map(x2 to y2)
        root.swipe(ax1, ay1, ax2, ay2, durationMs)
    }

    fun key(code: String) = root.key(code)

    /** 直接发 Android 键码（`match.by="press"` 用，比如 Esc=111）。 */
    fun keyCode(code: Int) = root.keyCode(code)

    fun inputText(text: String) = root.inputText(text)

    fun screencap(): ByteArray = root.screenshot()

    fun launch(packageName: String, activity: String) =
        root.launch(packageName, activity)

    fun foregroundPackage(): String = root.foregroundPackage()

    fun screenSize(): Pair<Int, Int> = actualWidth to actualHeight
}
