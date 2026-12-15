package com.vmharvest.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.DataInputStream
import java.security.MessageDigest
import java.util.zip.CRC32

internal class ClaimCancellation(private val taskId: String, initiallyCancelled: Boolean) {
    @Volatile var cancelled = initiallyCancelled
        private set

    fun observe(reply: Pair<String?, Boolean>) {
        if (reply.first == taskId && reply.second) cancelled = true
    }
}

/** The private per-run journal is written before any manifest goes on the wire. */
internal class ClaimDelivery(val dir: File, private val claim: DispatcherClient.Claim,
                            val decisions: CaptureDecisions = CaptureDecisions()) {
    val photos = File(dir, "photos")
    private val index = File(dir, "shots.json")
    private val pending = File(dir, "manifest.json")
    val started = File(dir, "started")
    private val recorded = if (index.isFile) JSONObject(index.readText()) else JSONObject()

    private fun categoryOf(name: String) = recorded.optJSONObject(name)?.getString("category") ?: recorded.optString(name)
    private fun groupOf(name: String) = recorded.optJSONObject(name)?.getString("group").orEmpty().ifBlank { categoryOf(name) }

    fun record(name: String, category: String, step: String = "", group: String = "") {
        val image = File(photos, name)
        require(image.canonicalFile.toPath().startsWith(photos.canonicalFile.toPath()))
        val stem = image.nameWithoutExtension.lowercase(java.util.Locale.ROOT)
        val matches = categoriesIn(stem).ifEmpty { categoriesIn(step.lowercase(java.util.Locale.ROOT)) }
        val resolved = when {
            stem == "task_failure" || stem.startsWith("failed_") || stem.startsWith("scene_") -> ""
            category.isNotBlank() -> category.takeIf { it in known }.orEmpty()
            matches.size == 1 -> matches.first()
            matches.isEmpty() && selected.size == 1 -> selected.first()
            else -> ""
        }
        recorded.put(name, if (group.isBlank()) resolved else JSONObject().put("category", resolved).put("group", group))
        writeAtomic(index, recorded.toString())
    }

    private val fieldFile = File(dir, "result-ocr.json")
    private val fields = if (fieldFile.isFile) JSONObject(fieldFile.readText()) else JSONObject()

    fun recordField(rule: JSONObject, value: String?, source: File) {
        val key = rule.getString("fieldKey")
        val row = JSONObject().put("fieldKey", key).put("fieldName", rule.getString("fieldName"))
        if (value != null) row.put("fieldValue", value) else {
            row.put("source", rule.getString("source")).put("message", "OCR 字段读取失败")
            if (source.isFile) rememberFailure { source.readBytes() }
        }
        fields.put(key, row)
        writeAtomic(fieldFile, fields.toString())
    }

    fun recordPage(rule: JSONObject, name: String, values: List<String>, failed: String?, file: File,
                   priority: Int? = null) {
        val key = rule.getString("fieldKey")
        val row = fields.optJSONObject(key)?.takeIf { it.has("pages") }
            ?: JSONObject().put("fieldKey", key).put("fieldName", rule.getString("fieldName"))
                .put("aggregate", rule.optJSONObject("items")?.optString("aggregate", "list") ?: "list")
                .put("pages", JSONObject())
        val page = JSONObject().put("values", JSONArray(values))
        if (priority != null) {
            page.put("sourcePriority", priority)
            if (!rule.has("items")) row.put("aggregate", "first")
        }
        row.put("returnEmpty", rule.optBoolean("returnEmpty", false))
        if (failed != null) {
            page.put("message", failed)
            if (priority == null && file.isFile) rememberFailure { file.readBytes() }
        }
        row.getJSONObject("pages").put(name, page)
        fields.put(key, row)
        writeAtomic(fieldFile, fields.toString())
    }

    private fun collectField(row: JSONObject, properties: JSONArray, errors: JSONArray) {
        val pages = row.optJSONObject("pages")
        if (pages == null) {
            if (row.has("fieldValue")) properties.put(row) else errors.put(row)
            return
        }
        val key = row.getString("fieldKey")
        val mode = row.getString("aggregate")
        val values = mutableListOf<String>()
        val digits = Regex("[0-9]+")
        val names = pages.keys().asSequence().sortedWith(compareBy<String>(
            { name -> digits.replace(name) { it.value.trimStart('0').padStart(255, '0') } }, { it }))
        val winner = pages.keys().asSequence().map { pages.getJSONObject(it) }
            .filter { it.has("sourcePriority") && (it.getJSONArray("values").length() > 0 ||
                (mode == "count" && !it.has("message"))) }.minOfOrNull { it.getInt("sourcePriority") }
        var readable = false
        for (name in names) {
            val page = pages.getJSONObject(name)
            if (winner != null && page.optInt("sourcePriority", -1) != winner) continue
            val matches = page.getJSONArray("values")
            for (i in 0 until matches.length()) values.add(matches.getString(i))
            if (!page.has("message") || matches.length() > 0) readable = true
            if (page.has("message") && !(mode == "first" && winner != null)) {
                errors.put(JSONObject().put("fieldKey", key).put("source", name).put("message", page.getString("message")))
                val source = File(photos, name)
                if (page.has("sourcePriority") && source.isFile && source.canonicalFile.toPath().startsWith(photos.canonicalFile.toPath()))
                    rememberFailure { source.readBytes() }
            }
        }
        val value = when (mode) {
            "first" -> values.firstOrNull().orEmpty()
            "count" -> if (readable) values.size.toString() else ""
            "unique" -> values.distinct().joinToString("\n")
            else -> values.joinToString("\n")
        }
        if (value.isNotEmpty() || row.optBoolean("returnEmpty", false)) properties.put(JSONObject().put("fieldKey", key)
            .put("fieldName", row.getString("fieldName")).put("fieldValue", value))
    }

    fun rememberFailure(capture: () -> ByteArray) {
        val target = File(photos, "task_failure.png")
        if (target.isFile) return
        val temp = File(dir, "failure.tmp")
        try {
            temp.writeBytes(capture())
            if (completePng(temp)) java.nio.file.Files.move(temp.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
    }

    private fun checksums(file: File): Pair<String, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val contentMd5 = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buffer = ByteArray(16384)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
                contentMd5.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } to contentMd5.digest().joinToString("") { "%02x".format(it) }
    }

    private fun categoriesIn(text: String): List<String> = known.filter {
        Regex("(?<![a-z0-9])" + Regex.escape(it) + "(?![a-z0-9])").containsMatchIn(text)
    }

    /** The process may die between publishing a PNG and committing its index entry. */
    private fun recoverUnindexed(log: (String) -> Unit) {
        val root = photos.canonicalFile
        val candidates = root.listFiles().orEmpty().filter { file ->
            file.extension.equals("png", true) && !recorded.has(file.name) && file.isFile &&
                file.canonicalFile == File(root, file.name)
        }
        for (file in candidates) {
            val stem = file.nameWithoutExtension.lowercase(java.util.Locale.ROOT)
            val category = categoriesIn(stem).singleOrNull()
            if (category == null || stem.startsWith("failed_") || stem.startsWith("scene_") || !completePng(file)) {
                log("中断恢复时略过无法确认的图片：${file.name}")
                continue
            }
            recorded.put(file.name, category)
        }
        if (candidates.isNotEmpty()) writeAtomic(index, recorded.toString())
    }

    private fun completePng(file: File): Boolean {
        // Check framing and the CRC of every chunk without allocating a frame-sized bitmap.
        return try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                if (input.readLong() != 0x89504e470d0a1a0aUL.toLong()) return false
                val name = ByteArray(4)
                val buf = ByteArray(8192)
                var first = true
                var hasPixels = false
                while (true) {
                    var remaining = input.readInt()
                    if (remaining < 0 || remaining.toLong() > file.length()) return false
                    input.readFully(name)
                    val type = String(name, Charsets.US_ASCII)
                    if (first && (type != "IHDR" || remaining != 13)) return false
                    if (type == "IEND" && (remaining != 0 || !hasPixels)) return false
                    first = false
                    if (type == "IDAT" && remaining > 0) hasPixels = true
                    val crc = CRC32()
                    crc.update(name)
                    while (remaining > 0) {
                        val count = minOf(remaining, buf.size)
                        input.readFully(buf, 0, count)
                        crc.update(buf, 0, count)
                        remaining -= count
                    }
                    if (crc.value.toInt() != input.readInt()) return false
                    if (type == "IEND") break
                }
                input.read() == -1
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun writeAtomic(target: File, text: String) {
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.outputStream().use {
            it.write(text.toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
        java.nio.file.Files.move(temp.toPath(), target.toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    private val known = when (claim.gameId) {
            9001 -> "equipment beizhan inventory warehouse role_info social_profile shop_points benefits_activity lingshi jueshi shenling juexing fabao lingbao gem mingwen hunyu mount xianshu appearance tianyan benefits_home social_achievement settings_general"
            9004 -> "role_info inventory inlay spirit_box pets yunlu appearance mount companions xianyuan trade welfare"
            9005 -> "bag character_panel appearance bingma xiake miji yueka"
            else -> error("不支持的手机回执协议 ${claim.gameId}")
        }.split(" ")
    private val selected = if (claim.captureOptions.optBoolean("all", claim.captureOptions.length() == 0)) known
        else known.filter { claim.captureOptions.optBoolean(it) }

    fun prepared(): Boolean = pending.isFile

    fun isSelectedImage(name: String): Boolean = categoryOf(name) in selected

    fun prepare(captureStatus: String, stopReason: String, log: (String) -> Unit) {
        if (prepared()) return
        recoverUnindexed(log)
        val unmapped = recorded.keys().asSequence().filter { categoryOf(it).isBlank() }.toList()
        if (unmapped.isNotEmpty()) log("缺少可确认的图片分类：" + unmapped.take(12).joinToString())
        val names = mutableSetOf<String>()
        val descriptors = JSONArray()
        val paths = JSONObject()
        val categories = JSONObject()
        val jian4 = JSONArray()
        val images = JSONArray()
        val pattern = when (claim.gameId) {
            9005 -> Regex("[a-z][a-z0-9_]*\\.png")
            9001 -> Regex("(?:0[0-9]|1[0-9]|2[0-5])_[a-z0-9_]+\\.png")
            else -> Regex("[0-9]{2}_[a-z0-9_]+\\.png")
        }
        var lostFiles = 0
        var missingCategories = 0
        val rules = ImageCollage.rules(photos)
        selected.forEachIndexed { i, category ->
            val files = JSONArray()
            var serial = 1
            val originals = recorded.keys().asSequence().filter { categoryOf(it) == category }.toList()
            for (file in ImageCollage.plan(photos, category, originals, ::groupOf, rules, { lostFiles++; log(it) })) {
                val relative = file.relativeTo(photos).invariantSeparatorsPath
                val name = if (relative.startsWith(".collages/")) file.name else relative
                val (sha, md5) = try {
                    require(file.canonicalFile.toPath().startsWith(photos.canonicalFile.toPath()) && file.isFile && file.length() > 0)
                    checksums(file)
                } catch (e: Exception) {
                    lostFiles++
                    log("已登记的图片无法读取：$name")
                    continue
                }
                var wire = name
                while (!pattern.matches(wire) || wire in names) {
                    val prefix = if (claim.gameId == 9005) "" else (i + 1).toString().padStart(2, '0') + "_"
                    wire = "${prefix}${category}_${serial++}.png"
                }
                names.add(wire)
                descriptors.put(JSONObject().put("path", wire).put("size", file.length()).put("sha256", sha).put("md5", md5))
                paths.put(wire, relative)
                files.put(wire)
                images.put(wire)
            }
            if (files.length() == 0) missingCategories++
            val entry = JSONObject().put("files", files).put("status", if (files.length() > 0) "success" else "not_run")
            if (files.length() == 0) entry.put("reason", stopReason.ifBlank { "no_category_image" })
            categories.put(category, entry)
            jian4.put(JSONObject(entry.toString()).put("name", category))
        }
        val properties = JSONArray()
        val fieldErrors = JSONArray()
        fields.keys().forEach { key ->
            val row = fields.getJSONObject(key)
            collectField(row, properties, fieldErrors)
        }
        val scene = File(photos, "task_failure.png")
        val hasScene = (captureStatus != "success" || stopReason.isNotEmpty() || fieldErrors.length() > 0) &&
            scene.isFile && completePng(scene)
        if (hasScene) {
            val (sha, md5) = checksums(scene)
            descriptors.put(JSONObject().put("path", scene.name).put("size", scene.length()).put("sha256", sha).put("md5", md5))
            paths.put(scene.name, scene.name)
        }
        val executionComplete = captureStatus == "success" && stopReason.isEmpty() && fieldErrors.length() == 0
        val errors = missingCategories + lostFiles + if (executionComplete) 0 else 1
        val outcome = decisions.delivery(names.size, executionComplete, errors)
        val allCaptured = outcome == 2
        val checkpoint = claim.gameId == 9004 && claim.captureOnly && allCaptured && !hasScene
        val reason = when {
            checkpoint -> ""
            stopReason.isNotBlank() -> stopReason
            fieldErrors.length() > 0 -> "result_ocr_failed"
            lostFiles > 0 -> "image_read_failed"
            unmapped.isNotEmpty() && missingCategories > 0 -> "category_mapping_missing"
            allCaptured -> "cleanup_unverified"
            else -> "capture_incomplete"
        }
        val result = JSONObject().apply {
            put("task_id", claim.taskId)
            put("game_key", when (claim.gameId) { 9004 -> "mhxzx"; 9005 -> "jian4"; else -> "cyhx" })
            put("status", if (checkpoint) "success" else "failed")
            put("timing", JSONObject().put("finished", true))
            put("reason", reason)
            put("device_status", "recovery_required")
            put("credentials_cleared", false)
            put("logout_completed", false)
            put("category_results", categories)
            put("data", JSONObject().put("content", JSONObject().put("images", images).put("propertyValues", properties)))
            put("properties", properties)
            if (fieldErrors.length() > 0) put("errors", fieldErrors)
            if (hasScene) put("diagnostics", JSONArray().put(JSONObject().put("path", scene.name)))
            put("capture_execution_status", if (allCaptured) "completed" else "aborted")
            put("capture_outcome", if (allCaptured) (if (claim.gameId == 9001) "complete" else "success") else if (outcome == 1) "partial" else "failed")
            put("capture_stop_reason", if (allCaptured) "" else reason)
            put("server_name", claim.config.optString("server_name"))
            put("index", claim.config.optInt("role_slot", 1))
            if (claim.gameId == 9005) {
                put("files", images)
                put("categories", jian4)
                put("capture_status", if (allCaptured) "success" else "incomplete")
                put("cleanup_status", "incomplete")
                put("waiting_for_task", false)
            } else if (claim.gameId == 9001) {
                put("capture_selection", claim.captureOptions)
                put("capture_scope", if (claim.captureOptions.optBoolean("all")) "full" else "selected")
            }
        }
        val payload = JSONObject().put("files", descriptors).put("result", result)
        if (descriptors.length() > 0) payload.put("transport", "oss")
        if (checkpoint) payload.put("capture_only", true)
        writeAtomic(pending, JSONObject().put("manifest", payload).put("paths", paths).toString())
    }

    fun deliver(client: DispatcherClient, finalizer: ClaimFinalizer, log: (String) -> Unit): JSONObject {
        val journal = JSONObject(pending.readText())
        val payload = journal.getJSONObject("manifest")
        val paths = journal.getJSONObject("paths")
        fun reconcile(): List<String> {
            val missing = client.manifest(claim.taskId, claim.runToken, payload)
            require(missing.distinct().size == missing.size && missing.all { paths.has(it) }) { "清单回执包含未知图片" }
            return missing
        }
        var missing = reconcile()
        val failures = mutableMapOf<String, Exception>()
        val attempts = mutableMapOf<String, Int>()
        val exhausted = mutableSetOf<String>()
        for (round in 1..3) {
            val send = missing.filter { name ->
                val count = attempts[name] ?: 0
                if (count != 0 && name !in exhausted && !decisions.retryUpload(count, failures[name])) exhausted.add(name)
                name !in exhausted
            }
            if (send.isEmpty()) break
            for (name in send) {
                val attempt = (attempts[name] ?: 0) + 1
                attempts[name] = attempt
                try {
                    val image = File(photos, paths.optString(name))
                    require(image.canonicalFile.toPath().startsWith(photos.canonicalFile.toPath()))
                    client.uploadObject(claim.taskId, claim.runToken, name, image)
                    failures.remove(name)
                } catch (e: Exception) {
                    failures[name] = e
                    log("第 $attempt 次上传 $name 失败：${e.javaClass.simpleName}")
                }
            }
            missing = reconcile()
        }
        if (missing.isNotEmpty()) throw IOException("尚有 ${missing.size} 张图片待服务端确认，保留本单重试")
        return finalizer.finish(claim, JSONObject())
    }
}
