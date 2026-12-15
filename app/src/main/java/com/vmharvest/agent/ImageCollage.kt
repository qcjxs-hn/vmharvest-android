package com.vmharvest.agent

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal object ImageCollage {
    private const val JOURNAL = "collage-rules.json"

    fun rules(root: File): List<JSONObject> {
        val file = File(root, JOURNAL)
        if (!file.isFile) return emptyList()
        val array = JSONArray(file.readText())
        return (0 until array.length()).map(array::getJSONObject)
    }

    fun register(root: File, options: JSONObject) {
        val group = options.optString("group").trim()
        val rule = JSONObject().put("group", group)
        for ((key, range, initial) in listOf(Triple("threshold", 0..9999, 5), Triple("columns", 1..12, 3),
                Triple("width", 80..1280, 640))) {
            val value = if (options.has(key)) options.get(key) else initial
            require(value is Int && value in range) { "无效的拼图参数 $key" }
            rule.put(key, value)
        }
        val fill = options.optString("fill", "solid")
        val color = options.optString("color", "#20242c")
        require(fill in setOf("solid", "transparent", "repeat") && color.matches(Regex("#[0-9a-fA-F]{6}")))
        rule.put("fill", fill).put("color", color)
        val array = JSONArray()
        rules(root).filter { it.getString("group") != group }.forEach(array::put)
        root.mkdirs()
        val temp = File.createTempFile(".collage-", ".tmp", root)
        try {
            temp.writeText(array.put(rule).toString())
            Files.move(temp.toPath(), File(root, JOURNAL).toPath(), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE)
        } finally { temp.delete() }
    }

    /** Only the selected category is composed. The journal and OCR continue to refer to original files. */
    fun plan(root: File, category: String, files: List<String>, groupOf: (String) -> String,
             rules: List<JSONObject>, failed: (String) -> Unit): List<File> {
        if (rules.isEmpty()) return files.map { File(root, it) }
        val result = mutableListOf<File>()
        val digits = Regex("[0-9]+")
        for ((group, names) in files.groupBy(groupOf)) {
            val rule = rules.lastOrNull { it.getString("group").let { g -> g.isEmpty() || g == group } }
            if (rule == null || names.size <= rule.getInt("threshold")) {
                result.addAll(names.map { File(root, it) })
                continue
            }
            try {
                val ordered = names.sortedWith(compareBy<String>(
                    { digits.replace(it.lowercase()) { n -> n.value.trimStart('0').padStart(255, '0') } }, { it }))
                val sources = ordered.map { File(root, it) }
                require(sources.all { it.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()) })
                val tag = MessageDigest.getInstance("SHA-256").digest((category + "/" + group).toByteArray())
                    .take(8).joinToString("") { "%02x".format(it) }
                val out = File(root, ".collages").apply { mkdirs() }
                val file = File(out, "01_collage_$tag.png")
                render(sources, rule, file)
                result.add(file)
            } catch (e: Exception) { failed("分类 $group 拼图失败：${e.message}") }
            catch (e: OutOfMemoryError) { failed("分类 $group 拼图内存不足") }
        }
        return result
    }

    private fun bounds(file: File) = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
        BitmapFactory.decodeFile(file.path, this)
        require(outWidth > 0 && outHeight > 0) { "无法读取 ${file.name}" }
    }

    private fun render(files: List<File>, rule: JSONObject, target: File) {
        val cols = rule.getInt("columns")
        val rows = (files.size + cols - 1) / cols
        val base = bounds(files.first())
        val width = rule.getInt("width")
        val height = (width.toDouble() * base.outHeight / base.outWidth).roundToInt().coerceAtLeast(1)
        val scale = minOf(1.0, 8192.0/(cols*width), 8192.0/rows/height, sqrt(4194304.0/cols/width/rows/height))
        val w = (width*scale).toInt().coerceAtLeast(1)
        val h = (height*scale).toInt().coerceAtLeast(1)
        require(rows.toLong()*h <= 8192 && cols.toLong()*w*rows*h <= 4194304)
        val image = Bitmap.createBitmap(cols*w, rows*h, Bitmap.Config.ARGB_8888)
        val temp = File.createTempFile(".render-", ".tmp", target.parentFile)
        try {
            val canvas = Canvas(image)
            val fill = rule.getString("fill")
            canvas.drawColor(if (fill == "transparent") Color.TRANSPARENT else Color.parseColor(rule.getString("color")))
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            files.forEachIndexed { i, file ->
                val size = bounds(file)
                val fit = minOf(w.toDouble()/size.outWidth, h.toDouble()/size.outHeight)
                val tw = (size.outWidth*fit).roundToInt().coerceIn(1,w)
                val th = (size.outHeight*fit).roundToInt().coerceIn(1,h)
                val opts = BitmapFactory.Options()
                while (size.outWidth / opts.inSampleSize.coerceAtLeast(1) / 2 >= tw &&
                        size.outHeight / opts.inSampleSize.coerceAtLeast(1) / 2 >= th) {
                    opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1) * 2
                }
                val tile = requireNotNull(BitmapFactory.decodeFile(file.path, opts)) { "无法读取 ${file.name}" }
                try {
                    val last = if (fill == "repeat" && i == files.lastIndex) rows*cols-1 else i
                    for (slot in i..last) {
                        val x = slot % cols*w + (w-tw)/2
                        val y = slot / cols*h + (h-th)/2
                        canvas.drawBitmap(tile, null, Rect(x,y,x+tw,y+th), paint)
                    }
                } finally { tile.recycle() }
            }
            temp.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally { image.recycle(); temp.delete() }
    }
}
