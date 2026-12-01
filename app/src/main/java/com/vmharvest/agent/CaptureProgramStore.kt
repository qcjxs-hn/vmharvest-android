package com.vmharvest.agent

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal class CaptureProgramStore(root: File,
    private val verifyManifest: (ByteArray, ByteArray) -> SoftwareRelease = SoftwareFeed::localEngine) {
    private val active = File(root, "capture-engine/active")
    private val previous = File(root, "capture-engine/previous")
    private val highest = File(root, "capture-engine/highest")
    private val builtIn = "builtin/1.0.0\n".toByteArray(Charsets.US_ASCII)
    private companion object { const val MAX_RECORD = 16_384 + 32_768 + 64 + 8 }

    private fun read(file: File): ByteArray {
        val size = file.length()
        require(size in 0L..MAX_RECORD.toLong()) { "本地采集引擎记录大小无效" }
        return DataInputStream(file.inputStream()).use {
            ByteArray(size.toInt()).also { data -> it.readFully(data); require(it.read() == -1) }
        }
    }
    private fun parse(record: ByteArray): CaptureDecisions {
        if (record.contentEquals(builtIn)) return CaptureDecisions()
        return DataInputStream(ByteArrayInputStream(record)).use { input ->
            val size = input.readInt()
            require(size in 1..16384)
            val body = ByteArray(size).also(input::readFully)
            val signature = ByteArray(64).also(input::readFully)
            val release = verifyManifest(body, signature)
            require(release.size in 1..32768 && input.available().toLong() == release.size)
            val bytes = ByteArray(release.size.toInt()).also(input::readFully)
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            check(sha == release.digest) { "本地采集引擎摘要无效" }
            CaptureDecisions(CaptureProgram.parse(bytes, release.version))
        }
    }
    private fun store(file: File, bytes: ByteArray) {
        val dir = checkNotNull(file.parentFile)
        check(dir.isDirectory || dir.mkdirs())
        val tmp = File.createTempFile("engine-", ".tmp", dir)
        try {
            tmp.outputStream().use { it.write(bytes); it.fd.sync() }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
    }

    private fun verified(file: File): ByteArray? = if (file.exists()) runCatching {
        read(file).also { parse(it) }
    }.getOrNull() else null

    private fun selected(): ByteArray = verified(active) ?: verified(previous) ?: builtIn
    fun version(): String = parse(selected()).version
    fun previousVersion(): String? {
        val fallback = parse(verified(previous) ?: builtIn).version
        return fallback.takeIf { SoftwareFeed.isNewer(version(), it) }
    }

    fun rollback(expected: String, target: String) {
        val record = verified(previous) ?: builtIn
        check(version() == expected && parse(record).version == target && SoftwareFeed.isNewer(expected, target)) {
            "引擎版本已变化，请重新查看"
        }
        store(active, record)
    }

    /** The store accepts one signed bounded expression program, verified before replacing its predecessor. */
    fun prepare(release: SoftwareRelease): ByteArray {
        require(release.size in 1..32768)
        val body = ByteArrayOutputStream()
        DataOutputStream(body).use {
            it.writeInt(release.manifest.size)
            it.write(release.manifest)
            it.write(release.signature)
            release.copyVerified(it)
        }
        return body.toByteArray().also { check(parse(it).version == release.version) }
    }
    fun activate(record: ByteArray) {
        val candidate = parse(record)
        val current = selected()
        check(SoftwareFeed.isNewer(candidate.version, parse(current).version)) { "采集引擎已是此版本或更高版本" }
        val last = verified(highest)
        if (last != null) {
            val ceiling = parse(last).version
            check(SoftwareFeed.isNewer(candidate.version, ceiling) ||
                candidate.version == ceiling && record.contentEquals(last)) { "拒绝早于已安装记录或内容不同的引擎版本" }
        }
        // Write the executable selection last. Interrupting an install leaves a complete trusted selection.
        store(previous, current)
        store(highest, record)
        store(active, record)
    }

    /** Former versions left no snapshot. Interrupted orders continue under the original built-in decisions. */
    fun pin(orderDir: File, log: (String) -> Unit): CaptureDecisions {
        val snapshot = File(orderDir, "engine.snapshot")
        if (snapshot.exists()) return runCatching { parse(read(snapshot)) }.getOrElse {
            log("本单采集引擎快照校验失败，使用内置 1.0.0")
            CaptureDecisions()
        }
        var record = builtIn
        val oldOrder = File(orderDir, "started").exists() || File(orderDir, "manifest.json").exists()
        if (!oldOrder) {
            val current = verified(active)
            record = current ?: verified(previous) ?: builtIn
            if (current == null && active.exists()) log("当前采集引擎校验失败，已恢复到 ${parse(record).version}")
        }
        store(snapshot, record)
        return parse(record)
    }
}
