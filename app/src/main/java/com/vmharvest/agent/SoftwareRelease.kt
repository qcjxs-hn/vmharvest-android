package com.vmharvest.agent

import org.bouncycastle.math.ec.rfc8032.Ed25519
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Base64

/** The application feed has a separate trust root from the script repository. */
internal data class SoftwareRelease(val version: String, val artifact: URI, val size: Long, val digest: String,
                                    val manifest: ByteArray, val signature: ByteArray) {
    fun checkPackage(installed: SoftwareIdentity, candidate: SoftwareIdentity) {
        require(installed.id == "com.vmharvest.agent" && candidate.id == installed.id &&
            candidate.version == version && candidate.code > installed.code &&
            candidate.signers.isNotEmpty() && candidate.signers == installed.signers && !candidate.split) {
            "APK 包名、签名或版本与本机不符"
        }
    }
    fun copyVerified(file: File) = file.outputStream().use { copyVerified(it) }
    fun copyVerified(output: OutputStream) {
        val sha = MessageDigest.getInstance("SHA-256")
        val length = SoftwareFeed.read(artifact, size, DigestOutputStream(output, sha))
        val actual = sha.digest().joinToString("") { "%02x".format(it) }
        check(length == size && actual == digest) { "安装包长度或 SHA-256 校验失败" }
    }
}

internal data class SoftwareIdentity(val id: String, val version: String, val code: Long, val signers: Set<String>,
                                     val split: Boolean)

internal enum class UpdateComponent(val id: String, val suffix: String, val maxSize: Long) {
    APP("android", ".apk", 256L * 1024 * 1024),
    CAPTURE_ENGINE("capture-engine", ".json", 32768)
}

internal object SoftwareFeed {
    private val key = Base64.getDecoder().decode("Pj/QeuSbON3wpUWsKVvqVDD6JdGcytquU8NPzfhmkSA=")
    private val versionPattern = Regex("(0|[1-9][0-9]{0,5})(?:\\.(?:0|[1-9][0-9]{0,5})){1,3}")
    private val reserved = Regex("(?i)CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[1-9¹²³]")
    private class HttpError(val status: Int) : IllegalStateException("软件版本服务返回 HTTP $status")
    fun isNewer(version: String, old: String): Boolean {
        require(version.matches(versionPattern) && old.matches(versionPattern)) { "版本号不是数字版本" }
        val a = version.split('.').map(String::toInt)
        val b = old.split('.').map(String::toInt)
        for (i in 0..3) {
            val cmp = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
            if (cmp != 0) return cmp > 0
        }
        return false
    }
    fun check(address: String, component: UpdateComponent = UpdateComponent.APP): SoftwareRelease? {
        val root = URI(address.trim().trimEnd('/') + "/")
        require(root.scheme in setOf("http", "https") && root.host != null && root.rawUserInfo == null &&
            root.rawQuery == null && root.rawFragment == null && root.normalize() == root) { "软件版本服务地址无效" }
        val dir = root.resolve("components/${component.id}/")
        val pointer = try { small(dir.resolve("latest.json"), 16384) } catch (e: HttpError) {
            if (e.status == 404) return null
            throw e
        }
        val version = JSONObject(String(pointer, Charsets.UTF_8)).optString("version")
        require(version.matches(versionPattern)) { "软件版本号无效" }
        val release = dir.resolve("$version/")
        val body = small(release.resolve("manifest.json"), 16384)
        val signature = small(release.resolve("manifest.json.sig"), 64)
        return verified(release, version, pointer, body, signature, key, component)
    }
    fun localEngine(body: ByteArray, sig: ByteArray): SoftwareRelease {
        val version = JSONObject(String(body, Charsets.UTF_8)).optString("version")
        return verified(URI("https://localhost/"), version, body, body, sig, key, UpdateComponent.CAPTURE_ENGINE)
    }
    internal fun verified(root: URI, version: String, pointer: ByteArray, body: ByteArray, sig: ByteArray,
                          publicKey: ByteArray, component: UpdateComponent = UpdateComponent.APP): SoftwareRelease {
        check(sig.size == 64 && Ed25519.verify(sig, 0, publicKey, 0, body, 0, body.size) &&
            MessageDigest.isEqual(pointer, body)) { "软件清单签名或版本索引无效" }
        val data = JSONObject(String(body, Charsets.UTF_8))
        val name = data.optString("artifact")
        val bytes = data.optLong("size", -1)
        val digest = data.optString("sha256")
        require(version.matches(versionPattern) && data.optInt("schema") == 1 &&
            data.optString("component") == component.id && data.optString("version") == version &&
            name.endsWith(component.suffix, ignoreCase = true) && !name.startsWith(".") && name.toByteArray().size <= 255 &&
            name.none { it.isISOControl() || it in "<>:\"/\\|?*" } &&
            !reserved.matches(name.substringBefore('.').trimEnd()) && bytes in 1..component.maxSize &&
            digest.matches(Regex("[0-9a-f]{64}"))) { "Android 软件清单内容无效" }
        if (component == UpdateComponent.CAPTURE_ENGINE)
            require(name == "capture-engine-$version.json" && version.count { it == '.' } == 2) { "采集引擎文件名或版本无效" }
        val segment = URI(null, null, name, null).toASCIIString()
        return SoftwareRelease(version, root.resolve(segment), bytes, digest, body, sig)
    }
    private fun small(uri: URI, limit: Long): ByteArray =
        ByteArrayOutputStream().also { read(uri, limit, it) }.toByteArray()
    internal fun read(uri: URI, limit: Long, output: OutputStream): Long {
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 6000
            connection.readTimeout = 15000
            connection.setRequestProperty("Accept-Encoding", "identity")
            val status = connection.responseCode
            if (status != 200) throw HttpError(status)
            check(connection.contentLengthLong <= limit) { "软件版本服务文件超出大小限制" }
            return connection.inputStream.use { input ->
                val buf = ByteArray(32768)
                var total = 0L
                while (true) {
                    val count = input.read(buf)
                    if (count < 0) break
                    total += count
                    check(total <= limit) { "软件版本服务文件超出大小限制" }
                    output.write(buf, 0, count)
                }
                total
            }
        } finally { connection.disconnect() }
    }
}
