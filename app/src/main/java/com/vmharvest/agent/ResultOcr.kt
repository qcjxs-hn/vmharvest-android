package com.vmharvest.agent

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.Normalizer

internal class ResultOcr(private val rules: JSONArray?, private val ocr: OcrEngine) {
    fun onImage(name: String, delivery: ClaimDelivery) {
        val fields = rules ?: return
        for (i in 0 until fields.length()) {
            val rule = fields.getJSONObject(i)
            val fallbacks = rule.optJSONArray("fallbackSources")
            val ranked = (fallbacks?.length() ?: 0) > 0
            val file = File(delivery.photos, name)
            val items = rule.optJSONObject("items")
            var firstMiss: Page? = null
            for (rank in 0..(fallbacks?.length() ?: 0)) {
                val candidate = if (rank == 0) rule else fallbacks!!.getJSONObject(rank - 1)
                val sources = candidate.getString("source").split(';').map { it.trim() }
                if (sources.none { pattern ->
                    pattern == name || ("{n}" in pattern && Regex(pattern.split("{n}")
                        .joinToString("[0-9]+") { Regex.escape(it) }).matches(name))
                }) continue
                require(file.canonicalFile.toPath().startsWith(delivery.photos.canonicalFile.toPath()))
                val values = mutableListOf<String>()
                val failed = mutableListOf<String>()
                val problem = runCatching { read(rule, candidate, file, items, values, failed) }.exceptionOrNull()
                val message = when {
                    problem != null -> "OCR 字段读取失败（" + problem.javaClass.simpleName + "）"
                    failed.isNotEmpty() -> "未读出行,列 " + failed.joinToString(" / ")
                    else -> null
                }
                if (ranked && values.isEmpty() && !(items?.optString("aggregate") == "count" && message == null)) {
                    if (firstMiss == null) firstMiss = Page(rank, message)
                    continue
                }
                if (ranked || rule.optBoolean("returnEmpty", false) || items != null ||
                    sources.size > 1 || "{n}" in sources.first()) {
                    delivery.recordPage(rule, name, values, message, file, if (ranked) rank else null)
                } else delivery.recordField(rule, values.singleOrNull(), file)
                firstMiss = null
                break
            }
            firstMiss?.let { delivery.recordPage(rule, name, emptyList(), it.message, file, it.rank) }
        }
    }

    private data class Page(val rank: Int, val message: String?)

    private data class Area(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val w get() = right - left
        val h get() = bottom - top
        fun within(rect: JSONArray?, rw: Long = 1000, rh: Long = 1000): Area {
            if (rect == null || rect.length() == 0) return this
            val l = rect.getLong(0)
            val t = rect.getLong(1)
            val r = rect.getLong(2)
            val b = rect.getLong(3)
            require(l in 0 until r && r <= rw && t in 0 until b && b <= rh)
            return Area(left + (l*w/rw).toInt(), top + (t*h/rh).toInt(),
                left + ((r*w+rw-1)/rw).toInt(), top + ((b*h+rh-1)/rh).toInt())
        }
    }

    private fun matches(image: Bitmap, cell: Area, filter: JSONObject): Boolean {
        val a = cell.within(filter.optJSONArray("box"))
        if (filter.getString("type") == "text") {
            fun normalized(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC)
                .lowercase(java.util.Locale.ROOT).filterNot { it.isWhitespace() }
            val actual = normalized(readArea(image, a, "text").orEmpty())
            val raw = filter.getJSONArray("terms")
            val terms = (0 until raw.length()).map { normalized(raw.getString(it)) }
            if (actual.isEmpty() || terms.isEmpty() || terms.any { it.isEmpty() }) return false
            return when (filter.optString("match", "contains")) {
                "exact" -> actual in terms
                "all_words" -> terms.all { it in actual }
                "none" -> terms.none { it in actual }
                "contains" -> terms.any { it in actual }
                else -> error("未知文字条件")
            }
        }
        val tol = filter.getInt("tolerance")
        val shifts = intArrayOf(16, 8, 0)
        if (filter.getString("type") == "icon") {
            val signature = filter.getString("signature")
            require(signature.length == 384)
            var diff = 0
            for (y in 0..7) for (x in 0..7) {
                val pixel = image.getPixel(a.left+(2*x+1)*a.w/16, a.top+(2*y+1)*a.h/16)
                for ((i, shift) in shifts.withIndex()) {
                    val start = 6*(8*y+x) + 2*i
                    diff += kotlin.math.abs(((pixel shr shift) and 255) - signature.substring(start, start+2).toInt(16))
                }
            }
            return diff <= 192*tol
        }
        require(filter.getString("type") == "color")
        val colors = filter.getJSONArray("colors")
        val palette = IntArray(colors.length()) { colors.getString(it).removePrefix("#").toInt(16) }
        val required = filter.getInt("coverage") * a.w.toLong() * a.h
        var hits = 0L
        val line = IntArray(a.w)
        for (y in a.top until a.bottom) {
            image.getPixels(line, 0, a.w, a.left, y, a.w, 1)
            for (pixel in line) if (palette.any { color -> shifts.all { shift ->
                kotlin.math.abs(((pixel shr shift) and 255) - ((color shr shift) and 255)) <= tol
            } }) hits++
            if (100*hits >= required) return true
        }
        return false
    }

    private fun read(rule: JSONObject, candidate: JSONObject, file: File, items: JSONObject?, values: MutableList<String>, failed: MutableList<String>) {
        val image = requireNotNull(BitmapFactory.decodeFile(file.path))
        try {
            val ref = rule.optJSONArray("reference")
            val area = Area(0, 0, image.width, image.height).within(candidate.optJSONArray("region"),
                ref?.getLong(0) ?: image.width.toLong(), ref?.getLong(1) ?: image.height.toLong())
            val rows = items?.optInt("rows", 1) ?: 1
            val cols = items?.optInt("columns", 1) ?: 1
            require(rows in 1..minOf(64, area.h) && cols in 1..minOf(64, area.w))
            val filters = items?.optJSONArray("filters")
            for (y in 0 until rows) for (x in 0 until cols) {
                val cell = Area(area.left+x*area.w/cols, area.top+y*area.h/rows,
                    area.left+(x+1)*area.w/cols, area.top+(y+1)*area.h/rows)
                val value = try {
                    if (filters != null && filters.length() > 0) {
                        val indices = 0 until filters.length()
                        val test = { i: Int -> matches(image, cell, filters.getJSONObject(i)) }
                        val pass = if (items.optString("combine") == "all") indices.all(test) else indices.any(test)
                        if (!pass) continue
                    }
                    if (items?.optString("aggregate") == "count") {
                        values.add("1")
                        continue
                    }
                    val boxes = items?.optJSONArray("textBoxes")
                    val kind = rule.optString("kind", "text")
                    if (boxes == null || boxes.length() == 0) readArea(image, cell.within(items?.optJSONArray("textBox")), kind)
                    else (0 until boxes.length()).joinToString(items.optString("separator", " · ")) {
                        requireNotNull(readArea(image, cell.within(requireNotNull(boxes.optJSONArray(it))), kind))
                    }
                } catch (e: Exception) { null }
                if (value == null) failed.add((y+1).toString()+","+(x+1)) else values.add(value)
            }
        } finally {
            image.recycle()
        }
    }

    private fun readArea(image: Bitmap, area: Area, kind: String): String? {
        val crop = Bitmap.createBitmap(image, area.left, area.top, area.w, area.h)
        try {
            val png = ByteArrayOutputStream().use {
                check(crop.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
            return recognize(kind, png)
        } finally {
            if (crop !== image) crop.recycle()
        }
    }

    private fun recognize(kind: String, png: ByteArray): String? {
        val blocks = ocr.recognize(png).sortedWith(compareBy({ it.top }, { it.left }))
        if (kind != "integer")
            return blocks.map { it.text.trim() }.filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { null }
        val integer = Regex("[-+]?[0-9]+")
        for (block in blocks) {
            val value = integer.find(Normalizer.normalize(block.text, Normalizer.Form.NFKC))?.value ?: continue
            for (other in blocks) {
                val full = Normalizer.normalize(other.text, Normalizer.Form.NFKC).trim()
                if (full.length > value.length && full.startsWith(value) && integer.matches(full)
                    && maxOf(block.left, other.left) < minOf(block.right, other.right)
                    && maxOf(block.top, other.top) < minOf(block.bottom, other.bottom)) return full
            }
            return value
        }
        return null
    }
}
