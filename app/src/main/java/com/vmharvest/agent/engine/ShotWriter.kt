package com.vmharvest.agent.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.roundToInt

/** Write only completed business screenshots into the task directory. */
internal fun saveShot(
    directory: File, name: String, png: ByteArray, regions: ShotRegions, refWidth: Int, refHeight: Int,
    decisions: com.vmharvest.agent.CaptureDecisions = com.vmharvest.agent.CaptureDecisions(),
): File {
    val root = directory.canonicalFile
    val file = File(root, name).canonicalFile
    require(file != root && file.toPath().startsWith(root.toPath())) { "截图路径超出任务目录" }
    val parent = requireNotNull(file.parentFile)
    parent.mkdirs()
    val temp = File.createTempFile(".shot-", ".tmp", parent)
    try {
        temp.outputStream().use { stream ->
            if (regions.crop == null && regions.masks.isEmpty()) stream.write(png)
            else writeProcessedShot(stream, png, regions, refWidth, refHeight, decisions)
        }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return file
    } finally {
        temp.delete()
    }
}

private fun writeProcessedShot(
    output: OutputStream, png: ByteArray, regions: ShotRegions, refWidth: Int, refHeight: Int,
    decisions: com.vmharvest.agent.CaptureDecisions,
) {
    val options = BitmapFactory.Options().apply { inMutable = true; inPreferredConfig = Bitmap.Config.ARGB_8888 }
    val original = requireNotNull(BitmapFactory.decodeByteArray(png, 0, png.size, options)) { "无法解析截图" }
    var bitmap = original
    try {
        val crop = regions.crop
        if (crop != null) {
            val area = crop.toPixels(refWidth, refHeight, original.width, original.height)
            bitmap = Bitmap.createBitmap(original, area.left, area.top, area.width, area.height)
        }
        if (regions.masks.isNotEmpty() && !bitmap.isMutable) {
            val frame = bitmap
            bitmap = requireNotNull(frame.copy(Bitmap.Config.ARGB_8888, true))
            if (frame !== original) frame.recycle()
        }
        val radius = decisions.maskRadius(original.width, (10.0 * original.width / 720).roundToInt().coerceAtLeast(3))
        for (mask in regions.masks) {
            val area = mask.toPixels(crop?.width ?: refWidth, crop?.height ?: refHeight, bitmap.width, bitmap.height)
            val pixels = IntArray(area.width * area.height)
            bitmap.getPixels(pixels, 0, area.width, area.left, area.top, area.width, area.height)
            blurShotRegion(pixels, area.width, area.height, radius)
            bitmap.setPixels(pixels, 0, area.width, area.left, area.top, area.width, area.height)
        }
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "无法编码截图" }
    } finally {
        if (bitmap !== original) bitmap.recycle()
        original.recycle()
    }
}

/** Three separable box blurs, clamping each sample to the selected mask. */
internal fun blurShotRegion(pixels: IntArray, width: Int, height: Int, radius: Int) {
    val work = IntArray(pixels.size)
    repeat(3) {
        blurLines(pixels, work, width, height, 1, width, radius)
        blurLines(work, pixels, height, width, width, 1, radius)
    }
}

private fun blurLines(
    src: IntArray, dst: IntArray, length: Int, lines: Int, stride: Int, lineStride: Int, radius: Int,
) {
    val count = 2 * radius + 1
    val sums = IntArray(4)
    repeat(lines) { line ->
        val start = line * lineStride
        sums.fill(0)
        for (offset in -radius..radius) {
            val pixel = src[start + offset.coerceIn(0, length - 1) * stride]
            for (ch in sums.indices) sums[ch] += (pixel ushr (8 * ch)) and 255
        }
        for (pos in 0 until length) {
            var result = 0
            val leaving = src[start + (pos - radius).coerceAtLeast(0) * stride]
            val entering = src[start + (pos + radius + 1).coerceAtMost(length - 1) * stride]
            for (ch in sums.indices) {
                val shift = 8 * ch
                result = result or (((sums[ch] + radius) / count) shl shift)
                sums[ch] += ((entering ushr shift) and 255) - ((leaving ushr shift) and 255)
            }
            dst[start + pos * stride] = result
        }
    }
}
