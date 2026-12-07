package com.vmharvest.agent.engine

import android.graphics.BitmapFactory
import kotlin.math.abs

/** 从待保存的同一帧读取列表像素，避免动画和第二次抓屏干扰判定。 */
internal class ScrollFrame(png: ByteArray, refWidth: Int = 0, refHeight: Int = 0) {
    private val width: Int
    private val height: Int
    private val pixels: IntArray

    init {
        val raw = requireNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
        val bitmap = if (refWidth > 0 && refHeight > 0 && (raw.width != refWidth || raw.height != refHeight))
            android.graphics.Bitmap.createScaledBitmap(raw, refWidth, refHeight, true) else raw
        try {
            width = bitmap.width
            height = bitmap.height
            pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        } finally {
            bitmap.recycle()
            if (raw !== bitmap) raw.recycle()
        }
    }

    fun region(rect: Rect?): Rect {
        val value = rect ?: Rect(0, 0, width, height)
        require(value.left >= 0 && value.top >= 0 && value.right <= width &&
                value.bottom <= height && value.width > 0 && value.height > 0) { "滚动检测区域超出画面" }
        return value
    }

    fun signature(rect: Rect) = IntArray(96 * 64) { i ->
        val x = i % 96
        val y = i / 96
        val left = rect.left + x * rect.width / 96
        val top = rect.top + y * rect.height / 64
        val right = maxOf(left + 1, rect.left + (x + 1) * rect.width / 96)
        val bottom = maxOf(top + 1, rect.top + (y + 1) * rect.height / 64)
        var r = 0
        var g = 0
        var b = 0
        for (row in top until bottom) for (col in left until right) {
            val c = pixels[row * width + col]
            r += c ushr 16 and 255
            g += c ushr 8 and 255
            b += c and 255
        }
        val count = (right - left) * (bottom - top)
        ((r / count) shl 16) or ((g / count) shl 8) or (b / count)
    }

    fun hasItems(rect: Rect, colors: List<Int>): Boolean {
        if (colors.isEmpty()) return true
        for (y in rect.top until rect.bottom) for (x in rect.left until rect.right) {
            if (colors.any { close(pixels[y * width + x], it, 14) }) return true
        }
        return false
    }

    fun itemExtent(rect: Rect, colors: List<Int>, dx: Int, dy: Int): Double {
        if (colors.isEmpty()) return 1.0
        val vertical = abs(dy) >= abs(dx)
        val forward = (if (vertical) dy else dx) < 0
        val size = if (vertical) rect.height else rect.width
        var extent = 0
        for (y in rect.top until rect.bottom) for (x in rect.left until rect.right) {
            if (colors.any { close(pixels[y*width+x], it, 14) }) {
                val offset = if (vertical) y-rect.top else x-rect.left
                extent = maxOf(extent, if (forward) offset+1 else size-offset)
                if (extent == size) return 1.0
            }
        }
        return extent.toDouble() / size
    }

    fun hasMarker(rect: Rect, points: List<Triple<Int,Int,Int>>): Boolean {
        if (points.isEmpty()) return false
        val right = rect.right - points.maxOf { it.first }
        val bottom = rect.bottom - points.maxOf { it.second }
        for (y in rect.top until bottom) for (x in rect.left until right) {
            var misses = 0
            for ((dx, dy, color) in points) {
                if (!close(pixels[(y+dy)*width+x+dx], color, 38) && ++misses > 1) break
            }
            if (misses <= 1) return true
        }
        return false
    }

    companion object {
        private fun close(a: Int, b: Int, tolerance: Int): Boolean =
            abs((a ushr 16 and 255) - (b ushr 16 and 255)) <= tolerance &&
            abs((a ushr 8 and 255) - (b ushr 8 and 255)) <= tolerance &&
            abs((a and 255) - (b and 255)) <= tolerance

        fun same(a: IntArray, b: IntArray) =
            a.indices.count { !close(a[it], b[it], 16) } <= a.size * 0.006

        fun travel(previous: IntArray, current: IntArray, dx: Int, dy: Int): Double {
            val vertical = abs(dy) >= abs(dx)
            val length = if (vertical) 64 else 96
            val forward = (if (vertical) dy else dx) < 0
            val a = if (forward) previous else current
            val b = if (forward) current else previous
            fun error(shift: Int): Double {
                val offset = if (vertical) shift * 96 else shift
                var sum = 0L
                var count = 0
                for (i in 0 until a.size-offset) {
                    if (!vertical && i%96+shift >= 96) continue
                    val left = a[i+offset]
                    val right = b[i]
                    sum += abs((left and 255)-(right and 255)) + abs((left shr 8 and 255)-(right shr 8 and 255)) +
                        abs((left shr 16 and 255)-(right shr 16 and 255))
                    count++
                }
                return sum / (3.0*count)
            }
            val baseline = error(0)
            if (baseline == 0.0) return 0.0
            var lowest = baseline
            var shift = 0
            for (n in 1..length/2) {
                val score = error(n)
                if (score < lowest) { lowest = score; shift = n }
            }
            return if (lowest <= 16 && lowest < baseline/3) shift.toDouble()/length else 0.0
        }
    }
}
