package com.vmharvest.agent

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** All keys, bytes, and package identities in this fixture are temporary. */
fun main() {
    val key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val raw = key.public.encoded.takeLast(32).toByteArray()
    val bytes = "fixture: application maintenance".toByteArray()
    val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    val version = "0.3.1"
    val body = """{"schema":1,"component":"android","version":"$version","artifact":"fixture.apk","size":${bytes.size},"sha256":"$sha"}""".toByteArray()
    fun signed(data: ByteArray) = Signature.getInstance("Ed25519").run { initSign(key.private); update(data); sign() }
    fun rejected(block: () -> Unit) { check(runCatching(block).exceptionOrNull() is RuntimeException) { "Fixture was accepted" } }
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val path = "/components/android/$version/"
    fun serve(url: String, data: ByteArray) = server.createContext(url) { req ->
        req.sendResponseHeaders(200, data.size.toLong())
        req.responseBody.use { it.write(data) }
    }
    serve(path + "fixture.apk", bytes)
    serve("/components/android/latest.json", body)
    serve(path + "manifest.json", body)
    serve(path + "manifest.json.sig", signed(body))
    server.createContext("/redirect.apk") { req ->
        req.responseHeaders.add("Location", path + "fixture.apk")
        req.sendResponseHeaders(302, -1); req.close()
    }
    server.start()
    val file = Files.createTempFile("vmharvest-software-probe-", ".fixture").toFile()
    try {
        val origin = URI("http://127.0.0.1:${server.address.port}")
        check(SoftwareFeed.check(origin.resolve("/unpublished/").toString()) == null)
        // The production check must reject a perfectly valid signature by our unrelated test key.
        rejected { SoftwareFeed.check(origin.toString()) }
        fun verify(data: ByteArray = body, pointer: ByteArray = data, signature: ByteArray = signed(data)) =
            SoftwareFeed.verified(origin.resolve(path), version, pointer, data, signature, raw)
        val r = verify()
        rejected { verify(signature = ByteArray(64)) }
        rejected { verify(pointer = body + 32.toByte()) }
        rejected { verify(String(body).replace("fixture.apk", "../other.apk").toByteArray()) }
        rejected { verify(String(body).replace("fixture.apk", "NUL.APK").toByteArray()) }
        val localized = verify(String(body).replace("fixture.apk", "采集 客户端.apk").toByteArray()).artifact
        check(localized.rawPath == path + "%E9%87%87%E9%9B%86%20%E5%AE%A2%E6%88%B7%E7%AB%AF.apk" && localized.host == origin.host)
        rejected { verify(String(body).replace("android", "desktop").toByteArray()) }
        check(SoftwareFeed.isNewer("0.3.10", "0.3.2") && !SoftwareFeed.isNewer("0.3.0", "0.3"))
        r.copyVerified(file)
        check(file.readBytes().contentEquals(bytes))
        rejected { r.copy(digest = "0".repeat(64)).copyVerified(file) }
        rejected { r.copy(size = 2).copyVerified(file) }
        rejected { r.copy(size = r.size + 1).copyVerified(file) }
        rejected { r.copy(artifact = origin.resolve("/redirect.apk")).copyVerified(file) }
        val old = SoftwareIdentity("com.vmharvest.agent", "0.3.0", 3L, setOf("fixture-signer"), false)
        val next = old.copy(version = version, code = 4L)
        r.checkPackage(old, next)
        for (wrong in listOf(next.copy(id = "com.fixture.other"), next.copy(code = 3L), next.copy(code = 2L),
            next.copy(version = "0.4.0"), next.copy(signers = setOf("other")), next.copy(split = true))) {
            rejected { r.checkPackage(old, wrong) }
        }
        val journal = Files.createTempDirectory("software-idle-fixture-").toFile()
        try {
            for (name in listOf("claim-receipts", "pending-captures")) {
                val dir = journal.resolve(name).also { it.mkdir() }
                val record = dir.resolve("fixture").also { it.writeText("pending") }
                var entered = false
                rejected { AgentService.commitSoftwareWhenIdle(journal) { entered = true } }
                check(!entered)
                record.delete()
            }
            val lockHeld = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            val owner = Thread {
                AgentService.commitSoftwareWhenIdle(journal) { lockHeld.countDown(); releaseLock.await(5, TimeUnit.SECONDS) }
            }.apply { start() }
            try {
                check(lockHeld.await(5, TimeUnit.SECONDS))
                var entered = false
                rejected { AgentService.commitSoftwareWhenIdle(journal) { entered = true } }
                check(!entered)
            } finally { releaseLock.countDown(); owner.join() }
            AgentService.commitSoftwareWhenIdle(journal) { }
        } finally { journal.deleteRecursively() }
        println("PASS signed manifest, pinned-key rejection, immutable index, APK bytes, redirects, same-app upgrade, idle/receipt/concurrency controls")
    } finally { file.delete(); server.stop(0) }
}
