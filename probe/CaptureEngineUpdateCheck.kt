package com.vmharvest.agent

import com.sun.net.httpserver.HttpServer
import com.vmharvest.agent.engine.Rect
import com.vmharvest.agent.engine.ShotRegions
import com.vmharvest.agent.engine.saveShot
import org.json.JSONObject
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.concurrent.CancellationException
import javax.imageio.ImageIO

/** The only host inputs in this test are synthetic pixels, signed test records and fake transport outcomes. */
fun main(args: Array<String>) {
    val arithmetic = ("""{"abi":1,"format":"vmharvest.capture-engine","functions":{"capture_retry":0,"delivery_outcome":["*",1000000,999999],"mask_radius":["//",-5,3],"upload_retry":["*",-999999,999999]},"version":"1.0.7"}""" + "\n").toByteArray()
    val vm = CaptureProgram.parse(arithmetic, "1.0.7")
    check(vm.evaluate("mask_radius","width" to 0,"minimum" to 0) == -2)
    check(vm.evaluate("delivery_outcome","images" to 0,"complete" to 0,"errors" to 0) == 1000000)
    check(vm.evaluate("upload_retry","attempt" to 0,"transient" to 0) == -1000000)
    println("PASS Kotlin ABI floor(-5/3)=-2, multiplication saturates to +/-1000000")
    args.map(::File).filter { it.isFile }.forEach { program ->
        val actual = CaptureDecisions(CaptureProgram.parse(program.readBytes(), "1.0.1"))
        check(actual.maskRadius(720, 10) == 15 && actual.retryUpload(2, null) &&
            actual.delivery(1, false, 1) == 1 && actual.delivery(1, true, 0) == 2)
        println("PASS release compiler 1.0.1 file, Android mask radius 10 to 15, partial and complete results")
    }
    val dir = Files.createTempDirectory("android-capture-engine-").toFile()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.start()
    try {
        val origin = URI("http://127.0.0.1:${server.address.port}/")
        args.map(::File).filter { it.isDirectory }.forEach { publicRelease ->
            val feedPath = "/formal/components/capture-engine/"
            val version = publicRelease.name
            val files = mapOf("latest.json" to checkNotNull(publicRelease.parentFile).resolve("latest.json"),
                "$version/manifest.json" to publicRelease.resolve("manifest.json"),
                "$version/manifest.json.sig" to publicRelease.resolve("manifest.json.sig"),
                "$version/capture-engine-$version.json" to publicRelease.resolve("capture-engine-$version.json"))
            for ((url, file) in files) {
                val bytes = file.readBytes()
                server.createContext(feedPath + url) { req ->
                    req.sendResponseHeaders(200, bytes.size.toLong()); req.responseBody.use { it.write(bytes) }
                }
            }
            val official = checkNotNull(SoftwareFeed.check(origin.resolve("/formal/").toString(), UpdateComponent.CAPTURE_ENGINE))
            val normalStore = CaptureProgramStore(dir.resolve("formal"))
            normalStore.activate(normalStore.prepare(official))
            val active = normalStore.pin(dir.resolve("formal-order")) { }
            check(active.version == version && active.maskRadius(720,10) == 15 && active.delivery(1,false,1) == 1)
            val pixels = BufferedImage(720,32,BufferedImage.TYPE_INT_RGB)
            for (y in 0 until 32) for (x in 82..94) pixels.setRGB(x,y,0xFFFFFF)
            val raw = ByteArrayOutputStream().also { ImageIO.write(pixels,"PNG",it) }.toByteArray()
            var reads = 0
            val first = active.frame({ false }) { if (++reads == 1) throw FrameUnavailable(true,"fixture") else raw }
            val request = DispatcherClient.Claim("signed-asset-fixture","unused",JSONObject(),
                JSONObject().put("inventory",true),9004,captureOnly=true)
            val journal = ClaimDelivery(dir.resolve("formal-delivery"),request,active)
            val masks = ShotRegions(masks=listOf(Rect(40,0,180,32)))
            val file = saveShot(journal.photos,"02_inventory.png",first,masks,720,32,active)
            val baseline = saveShot(dir,"formal-baseline.png",first,masks,720,32,CaptureDecisions())
            check(reads == 2 && ImageIO.read(file).getRGB(88,16) != ImageIO.read(baseline).getRGB(88,16))
            journal.record(file.name,"inventory")
            journal.prepare("failed","cancel_requested") { }
            val partial = JSONObject(journal.dir.resolve("manifest.json").readText()).getJSONObject("manifest")
            check(partial.getJSONObject("result").optString("capture_outcome") == "partial")
            val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            check(partial.getJSONArray("files").getJSONObject(0).optString("sha256") == sha)
            println("PASS production-key $version check/download/activate/pin, first-frame retry, actual masked PNG, partial receipt with matching image hash")
        }
        val key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val publicKey = key.public.encoded.takeLast(32).toByteArray()
        fun verified(body: ByteArray, signature: ByteArray): SoftwareRelease {
            val v = JSONObject(String(body)).optString("version")
            return SoftwareFeed.verified(origin.resolve("components/capture-engine/$v/"), v, body, body, signature,
                publicKey, UpdateComponent.CAPTURE_ENGINE)
        }
        val store = CaptureProgramStore(dir, ::verified)
        fun release(v: String, decisions: String): SoftwareRelease {
            val data = ("""{"abi":1,"format":"vmharvest.capture-engine","functions":{$decisions},"version":"$v"}""" + "\n").toByteArray()
            val digest = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            val name = "capture-engine-$v.json"
            val body = """{"schema":1,"component":"capture-engine","version":"$v","artifact":"$name","size":${data.size},"sha256":"$digest"}""".toByteArray()
            val sig = Signature.getInstance("Ed25519").run { initSign(key.private); update(body); sign() }
            server.createContext("/components/capture-engine/$v/$name") { req ->
                req.sendResponseHeaders(200, data.size.toLong()); req.responseBody.use { it.write(data) }
            }
            return verified(body, sig)
        }
        val old = store.pin(dir.resolve("pre-upgrade")) { }
        val first = release("1.0.1", """"capture_retry":["<","attempt",3],"delivery_outcome":1,"mask_radius":["+","minimum",8],"upload_retry":["<","attempt",3]""")
        val firstRecord = store.prepare(first)
        store.activate(firstRecord)
        val run = store.pin(dir.resolve("current")) { }
        val second = release("1.0.2", """"capture_retry":0,"delivery_outcome":2,"mask_radius":0,"upload_retry":0""")
        val secondRecord = store.prepare(second)
        store.activate(secondRecord)
        val next = store.pin(dir.resolve("next")) { }
        check(old.version == "1.0.0" && run.version == "1.0.1" && next.version == "1.0.2")
        check(store.pin(dir.resolve("current")) { }.version == "1.0.1")
        fun rejected(f: () -> Unit) { check(runCatching(f).isFailure) }
        rejected { store.activate(firstRecord) }
        rejected { store.activate(firstRecord.copyOf().also { it[it.lastIndex - 2] = 90 }) }
        rejected { store.prepare(first.copy(signature = ByteArray(64))) }
        check(store.version() == "1.0.2")
        dir.resolve("capture-engine/active").writeBytes(ByteArray(3))
        val restarted = CaptureProgramStore(dir, ::verified)
        check(restarted.version() == "1.0.1" && restarted.pin(dir.resolve("post-corruption")) { }.version == "1.0.1")
        check(restarted.pin(dir.resolve("next")) { }.version == "1.0.2")
        restarted.activate(secondRecord)
        check(restarted.previousVersion() == "1.0.1")
        rejected { restarted.rollback("1.0.2","1.0.0") }
        restarted.rollback("1.0.2","1.0.1")
        check(CaptureProgramStore(dir, ::verified).version() == "1.0.1")
        restarted.activate(secondRecord)
        var inputCalls = 0
        val img = BufferedImage(64, 32, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until img.width) for (y in 0 until img.height)
            img.setRGB(x, y, if (x in 18..23) 0xFFFFFF else if (y in 8..12) 0xC04090 else 0x102030)
        val png = ByteArrayOutputStream().also { ImageIO.write(img, "PNG", it) }.toByteArray()
        val frame = run.frame({ false }) {
            if (++inputCalls == 1) throw FrameUnavailable(true, "synthetic temporary frame loss")
            png
        }
        check(inputCalls == 2)
        var limit = 0
        rejected { run.frame({ false }) { limit++; throw FrameUnavailable(true, "transient") } }
        check(limit == 3)
        var stopped = false
        check(runCatching { run.frame({ stopped }) { stopped = true; throw FrameUnavailable(true, "cancel") } }.exceptionOrNull() is CancellationException)
        var permanent = 0
        rejected { run.frame({ false }) { permanent++; throw FrameUnavailable(false, "unavailable") } }
        check(permanent == 1 && run.retryUpload(2, DispatcherClient.DispatchException("fixture", 503)) &&
            !run.retryUpload(3, null) && !run.retryUpload(1, DispatcherClient.DispatchException("fixture", 403)))
        val mask = ShotRegions(masks = listOf(Rect(4, 2, 49, 28)))
        fun drawn(decision: CaptureDecisions): File =
            saveShot(dir, "masked-${decision.version}.png", frame, mask, 64, 32, decision)
        val builtInImage = ImageIO.read(drawn(old))
        val strongerImage = ImageIO.read(drawn(run))
        val minimumImage = ImageIO.read(drawn(next))
        check(builtInImage.getRGB(0,0) == img.getRGB(0,0) && strongerImage.getRGB(0,0) == img.getRGB(0,0))
        check(builtInImage.getRGB(20,12) != strongerImage.getRGB(20,12))
        check(builtInImage.getRGB(20,12) == minimumImage.getRGB(20,12))

        fun receipt(decision: CaptureDecisions, status: String, reason: String): JSONObject {
            val claim = DispatcherClient.Claim("fixture", "unused", JSONObject(), JSONObject().put("inventory",true), 9004, captureOnly=true)
            val delivery = ClaimDelivery(dir.resolve("delivery-${decision.version}-$status"), claim, decision)
            saveShot(delivery.photos, "02_inventory.png", frame, mask, 64, 32, decision)
            delivery.record("02_inventory.png", "inventory")
            delivery.prepare(status, reason) { }
            val manifest = JSONObject(delivery.dir.resolve("manifest.json").readText()).getJSONObject("manifest")
            check(manifest.getJSONArray("files").length() == 1 && ImageIO.read(delivery.photos.resolve("02_inventory.png")).width == 64)
            return manifest.getJSONObject("result")
        }
        check(receipt(run,"success","").optString("capture_outcome") == "partial")
        check(receipt(next,"success","").optString("capture_outcome") == "success")
        val partial = receipt(next,"failed","cancel_requested")
        check(partial.optString("capture_outcome") == "partial" && partial.optString("capture_stop_reason") == "cancel_requested")
        check(next.delivery(0, true, 0) == 0)
        println("PASS signed updates/downgrade rejection, restart pin, corruption recovery/repair, persistent rollback, capture retry limits, real masked PNG bytes, real partial delivery manifest")
    } finally { server.stop(0); dir.deleteRecursively() }
}
