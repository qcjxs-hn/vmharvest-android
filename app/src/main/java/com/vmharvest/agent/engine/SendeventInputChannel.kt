package com.vmharvest.agent.engine

import android.util.Log
import com.vmharvest.agent.RootShell

/**
 * 直接往真实触摸屏设备节点写事件的通道。
 *
 * 比 uinput 要求低（不用新建虚拟设备），比 `input` 命令快
 * （`sendevent` 是系统自带的小程序，不需要框架层派发）。
 *
 * 前提：能找到带 `ABS_MT_POSITION_X/Y` 的触摸设备。探测方式是读
 * `getevent -pl` 的能力报告——**不能靠设备名猜**，各家 ROM 命名完全不一样
 * （这台机器上就叫 `Game China Virtual Input Device.1`）。
 */
class SendeventInputChannel(
    private val root: RootShell,
    private val device: TouchDevice,
) : InputChannel {

    companion object {
        private const val TAG = "vmharvest-input-evdev"

        // Linux input 事件类型与码（linux/input-event-codes.h）
        private const val EV_SYN = 0
        private const val EV_KEY = 1
        private const val EV_ABS = 3
        private const val SYN_REPORT = 0
        private const val ABS_MT_SLOT = 0x2f
        private const val ABS_MT_TOUCH_MAJOR = 0x30
        private const val ABS_MT_POSITION_X = 0x35
        private const val ABS_MT_POSITION_Y = 0x36
        private const val ABS_MT_TRACKING_ID = 0x39
        private const val BTN_TOUCH = 0x14a

        /** 触摸设备的能力报告。 */
        data class TouchDevice(
            val path: String,
            val maxX: Int,
            val maxY: Int,
        )

        /**
         * 探测触摸设备。读 `getevent -pl`，找第一个同时具备
         * `ABS_MT_POSITION_X` 和 `ABS_MT_POSITION_Y` 的设备。
         *
         * @return null 表示没有可用触摸设备（调用方回落）
         */
        fun probe(root: RootShell): TouchDevice? {
            val text = runCatching { root.run("getevent", "-pl", timeoutMs = 15_000).text }
                .getOrNull()
            if (text.isNullOrBlank()) {
                Log.i(TAG, "getevent -pl 没有输出，无法探测触摸设备")
                return null
            }
            return parseDevices(text).firstOrNull()
        }

        /** 解析 getevent -pl 的输出。抽成独立函数是为了能离线单测。 */
        internal fun parseDevices(text: String): List<TouchDevice> {
            val devices = mutableListOf<TouchDevice>()
            var currentPath: String? = null
            var maxX = -1
            var maxY = -1

            fun flush() {
                val path = currentPath
                if (path != null && maxX > 0 && maxY > 0) {
                    devices.add(TouchDevice(path, maxX, maxY))
                }
                maxX = -1
                maxY = -1
            }

            for (line in text.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("add device")) {
                    flush()
                    // "add device 1: /dev/input/event3"
                    currentPath = trimmed.substringAfter(':').trim()
                    continue
                }
                if (trimmed.startsWith("ABS_MT_POSITION_X")) {
                    maxX = maxOf(maxX, parseMax(trimmed))
                } else if (trimmed.startsWith("ABS_MT_POSITION_Y")) {
                    maxY = maxOf(maxY, parseMax(trimmed))
                }
            }
            flush()
            return devices
        }

        /** 从 `ABS_MT_POSITION_X : value 0, min 0, max 720, ...` 里取 max。 */
        private fun parseMax(line: String): Int {
            val idx = line.indexOf("max")
            if (idx < 0) return -1
            val rest = line.substring(idx + 3).trimStart(':', ' ')
            return rest.takeWhile { it.isDigit() }.toIntOrNull() ?: -1
        }
    }

    override val name: String = "sendevent(${device.path})"

    override fun isAvailable(): Boolean = true

    // --- 手势 -------------------------------------------------------------

    /** 一次点击：按下 → 抬起，中间带 SYN_REPORT。 */
    override fun tap(x: Int, y: Int): Boolean = runSequence(
        down(x, y),
        up(),
    )

    /**
     * 真长按：按下后保持，到时间再抬起。
     *
     * 这比 shell 通道的「原地滑动」可靠——按住就是按住，
     * 不依赖系统把同起止点识别成长按。
     */
    override fun longPress(x: Int, y: Int, durationMs: Int): Boolean = timedTap(x, y, durationMs.coerceAtLeast(400))

    override fun timedTap(x: Int, y: Int, durationMs: Int): Boolean {
        val downOk = runSequence(down(x, y))
        if (!downOk) return false
        val released: Boolean
        try {
            Thread.sleep(durationMs.toLong())
        } finally {
            released = runSequence(up())
        }
        return released
    }

    /** 滑动：按下 → 若干中间点 → 抬起。 */
    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        val steps = 8
        val sleep = (durationMs.coerceAtLeast(100) / steps).toLong()
        val seq = mutableListOf<List<Triple<Int, Int, Int>>>()
        seq.add(down(x1, y1))
        for (i in 1 until steps) {
            val t = i.toFloat() / steps
            val x = (x1 + (x2 - x1) * t).toInt()
            val y = (y1 + (y2 - y1) * t).toInt()
            seq.add(listOf(
                Triple(EV_ABS, ABS_MT_POSITION_X, x),
                Triple(EV_ABS, ABS_MT_POSITION_Y, y),
                Triple(EV_SYN, SYN_REPORT, 0),
            ))
        }
        seq.add(up())
        for ((index, events) in seq.withIndex()) {
            if (!emit(events)) return false
            if (index in 1 until seq.size - 1) Thread.sleep(sleep)
        }
        return true
    }

    // --- 按键 / 文本 -------------------------------------------------------

    /**
     * sendevent 通道不负责按键：触摸设备上没有键码，而往键盘设备写键码
     * 又要另外探测设备。这里直接交给 shell 通道的 keyevent，
     * 行为与今天一致，也避免多一套探测。
     */
    override fun key(code: String): Boolean = root.key(code)

    override fun keyCode(code: Int): Boolean = root.keyCode(code)

    override fun inputText(text: String): Boolean = root.inputText(text)

    // --- 事件序列 ---------------------------------------------------------

    /** 手指按下：分配 tracking id，落点，报一次 SYN。 */
    private fun down(x: Int, y: Int): List<Triple<Int, Int, Int>> = listOf(
        Triple(EV_ABS, ABS_MT_SLOT, 0),
        Triple(EV_ABS, ABS_MT_TRACKING_ID, ++trackingId),
        Triple(EV_ABS, ABS_MT_POSITION_X, x.coerceIn(0, device.maxX)),
        Triple(EV_ABS, ABS_MT_POSITION_Y, y.coerceIn(0, device.maxY)),
        Triple(EV_ABS, ABS_MT_TOUCH_MAJOR, 6),
        Triple(EV_KEY, BTN_TOUCH, 1),
        Triple(EV_SYN, SYN_REPORT, 0),
    )

    /** 手指抬起：把 tracking id 置 -1 表示接触结束。 */
    private fun up(): List<Triple<Int, Int, Int>> = listOf(
        Triple(EV_ABS, ABS_MT_SLOT, 0),
        Triple(EV_ABS, ABS_MT_TRACKING_ID, -1),
        Triple(EV_KEY, BTN_TOUCH, 0),
        Triple(EV_SYN, SYN_REPORT, 0),
    )

    @Volatile
    private var trackingId = 0

    /** 把一串事件合成一次 `su` 调用发下去，减少进程启动次数。 */
    private fun runSequence(vararg groups: List<Triple<Int, Int, Int>>): Boolean {
        val all: List<Triple<Int, Int, Int>> = groups.flatMap { it.toList() }
        return emit(all)
    }

    private fun emit(events: List<Triple<Int, Int, Int>>): Boolean {
        if (events.isEmpty()) return true
        // 拼成一条 shell 命令：sendevent path type code value; ...
        val command = events.joinToString("; ") { (type, code, value) ->
            "sendevent ${device.path} $type $code $value"
        }
        val result = runCatching {
            root.run("sh", "-c", command, timeoutMs = 10_000)
        }.getOrElse { e ->
            Log.w(TAG, "sendevent 执行失败：${e.message}")
            return false
        }
        if (!result.ok) {
            Log.w(TAG, "sendevent 返回 ${result.code}：${result.stderr.take(120)}")
        }
        return result.ok
    }
}
