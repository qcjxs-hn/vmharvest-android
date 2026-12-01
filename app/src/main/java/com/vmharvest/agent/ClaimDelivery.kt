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

    fun record(name: String, category: String, step: String = "") {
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
        recorded.put(name, resolved)
        writeAtomic(index, recorded.toString())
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

    fun isSelectedImage(name: String): Boolean = recorded.optString(name) in selected

    fun prepare(captureStatus: String, stopReason: String, log: (String) -> Unit) {
        if (prepared()) return
        recoverUnindexed(log)
        val unmapped = recorded.keys().asSequence().filter { recorded.optString(it).isBlank() }.toList()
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
        selected.forEachIndexed { i, category ->
            val files = JSONArray()
            var serial = 1
            for (name in recorded.keys().asSequence().filter { recorded.optString(it) == category }) {
                val file = File(photos, name)
                val (sha, md5) = try {
                    require(file.canonicalFile.toPath().startsWith(photos.canonicalFile.toPath()) && file.isFile && file.length() > 0)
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
                    digest.digest().joinToString("") { "%02x".format(it) } to contentMd5.digest().joinToString("") { "%02x".format(it) }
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
                paths.put(wire, name)
                files.put(wire)
                images.put(wire)
            }
            if (files.length() == 0) missingCategories++
            val entry = JSONObject().put("files", files).put("status", if (files.length() > 0) "success" else "not_run")
            if (files.length() == 0) entry.put("reason", stopReason.ifBlank { "no_category_image" })
            categories.put(category, entry)
            jian4.put(JSONObject(entry.toString()).put("name", category))
        }
        val executionComplete = captureStatus == "success" && stopReason.isEmpty()
        val errors = missingCategories + lostFiles + if (executionComplete) 0 else 1
        val outcome = decisions.delivery(names.size, executionComplete, errors)
        val allCaptured = outcome == 2
        val checkpoint = claim.gameId == 9004 && claim.captureOnly && allCaptured
        val reason = when {
            checkpoint -> ""
            stopReason.isNotBlank() -> stopReason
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
            put("data", JSONObject().put("content", JSONObject().put("images", images).put("propertyValues", JSONArray())))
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
        if (names.isNotEmpty()) payload.put("transport", "oss")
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
