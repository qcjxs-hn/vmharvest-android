package com.vmharvest.agent

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import com.vmharvest.agent.engine.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Only host-validated operations reach the root/device channel; Python has a separate UID. */
internal class PythonCollector(context: Context, private val source: String, private val flow: String,
    private val options: JSONObject, private val s: Session, private val directory: File,
    private val onShot: (String,String,String,String) -> Unit, private val log: (String) -> Unit,
    private val decisions: CaptureDecisions, private val timeoutMs: Long = 600_000) {
    private val context = context.applicationContext
    fun run(): CaptureEngine.Result {
        val connected = CountDownLatch(1)
        var remote: IBinder? = null
        val service = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { remote = binder; connected.countDown() }
            override fun onServiceDisconnected(name: ComponentName) { remote = null }
            override fun onNullBinding(name: ComponentName) { connected.countDown() }
        }
        val input = ParcelFileDescriptor.createPipe()
        val output = ParcelFileDescriptor.createPipe()
        var bound = false
        val finished = java.util.concurrent.atomic.AtomicBoolean()
        val timedOut = java.util.concurrent.atomic.AtomicBoolean()
        val timer = Thread {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(500,600_000))
            try {
                while (!finished.get()) {
                    Thread.sleep(100)
                    if (s.stopped() || System.nanoTime() >= deadline) {
                        timedOut.set(!s.stopped())
                        remote?.let { transact(it, 2) }
                        output[1].close(); input[1].close()
                        break
                    }
                }
            } catch (_: Exception) { }
        }.apply { isDaemon = true; name = "python-job-limit" }
        val shots = mutableMapOf<String, File>()
        try {
            check(context.packageManager.checkSignatures(context.packageName, "com.vmharvest.pythonruntime") ==
                android.content.pm.PackageManager.SIGNATURE_MATCH) { "Python 运行时签名不匹配或未安装" }
            bound = context.bindService(Intent().setComponent(ComponentName("com.vmharvest.pythonruntime",
                "com.vmharvest.pythonruntime.PythonRuntimeService")), service, Context.BIND_AUTO_CREATE)
            require(bound && connected.await(15, TimeUnit.SECONDS) && remote != null) { "请安装同签名 VMHarvest Python 运行时 APK" }
            transact(requireNotNull(remote), 1) { parcel ->
                input[0].writeToParcel(parcel, 0); output[1].writeToParcel(parcel, 0)
            }
            input[0].close(); output[1].close()
            timer.start()
            ParcelFileDescriptor.AutoCloseOutputStream(input[1]).use { writer ->
                ParcelFileDescriptor.AutoCloseInputStream(output[0]).buffered().use { reader ->
                    fun send(obj: JSONObject) { writer.write((obj.toString()+"\n").toByteArray()); writer.flush() }
                    send(JSONObject().put("flow",flow).put("source",source).put("width",s.width)
                        .put("height",s.height).put("capture_options",options).put("debug",context.packageName.endsWith(".qa")))
                    while (true) {
                        s.ensureRunning()
                        val bytes = ByteArrayOutputStream()
                        while (true) {
                            val b = reader.read()
                            check(b != -1) { "Python 运行时已断开" }
                            if (b == 10) break
                            require(bytes.size() < 24*1024*1024) { "Python 消息过大" }; bytes.write(b)
                        }
                        val message = JSONObject(bytes.toString("UTF-8"))
                        if (message.optString("op") == "done") {
                            if(context.packageName.endsWith(".qa") && message.has("trace")) android.util.Log.e("vmharvest-parity",message.getString("trace"))
                            check(message.optBoolean("ok")) { "Python 流程失败："+message.optString("error") }
                            break
                        }
                        val args = message.optJSONObject("args") ?: JSONObject()
                        val reply = try { JSONObject().put("ok",true).put("value", dispatch(message.getString("op"),args,shots)) }
                            catch (error: Exception) { s.ensureRunning(); JSONObject().put("ok",false).put("error",error.javaClass.simpleName) }
                        send(reply)
                    }
                }
            }
            return CaptureEngine.Result(if (shots.isEmpty()) "failed" else "success",shots,emptyMap(),
                if (shots.isEmpty()) "no_shots" else "",emptyList())
        } catch (error: Exception) {
            if(context.packageName.endsWith(".qa")) android.util.Log.e("vmharvest-parity","Python QA failure",error)
            return CaptureEngine.Result(if (shots.isEmpty()) "failed" else "partial",shots,emptyMap(),
                if (s.stopped()) "cancel_requested" else if(timedOut.get()) "python_timeout" else "python_runtime:"+error.javaClass.simpleName,emptyList())
        } finally {
            finished.set(true); timer.interrupt()
            remote?.let { runCatching { transact(it,2) } }
            (input + output).forEach { runCatching { it.close() } }
            if (bound) context.unbindService(service)
        }
    }

    private fun dispatch(op: String, a: JSONObject, shots: MutableMap<String, File>): Any? {
        fun number(key: String, low: Double, high: Double): Double {
            val value = a.opt(key)
            require(value is Number && value.toDouble().isFinite() && value.toDouble() in low..high)
            return value.toDouble()
        }
        fun point(x: String="x",y: String="y") = number(x,0.0,(s.width-1).toDouble()).toInt() to
            number(y,0.0,(s.height-1).toDouble()).toInt()
        fun png() = if (a.has("png")) java.util.Base64.getDecoder().decode(a.getString("png")).also {
            require(it.size <= 16*1024*1024 && RootShell.completePng(it)) { "无效 PNG" }
            val bounds=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
            android.graphics.BitmapFactory.decodeByteArray(it,0,it.size,bounds)
            require(bounds.outWidth>0 && bounds.outHeight>0 && bounds.outWidth.toLong()*bounds.outHeight<=8_000_000) { "PNG 尺寸超出范围" }
        } else s.observationFrame()
        s.ensureRunning()
        return when(op) {
            "log" -> { log(a.optString("message").take(2048)); null }
            "wait" -> { s.waitMs((number("seconds",0.0,120.0)*1000).toLong()); null }
            "screenshot" -> java.util.Base64.getEncoder().encodeToString(s.observationFrame())
            "ocr" -> JSONArray((if (!a.has("png")) s.observe() else s.recognize(png())).map { b ->
                JSONObject().put("text",b.text).put("left",b.left).put("right",b.right).put("top",b.top)
                    .put("bottom",b.bottom).put("cx",b.centerX).put("cy",b.centerY).put("score",b.score) })
            "tap" -> { check(s.tap(point())); null }
            "press" -> { check(s.pressKey(a.getString("key"))); null }
            "input_text" -> { val value=a.getString("text"); require(value.length<=4096);s.inputText(value);null }
            "swipe" -> { check(s.swipe(point("x1","y1"),point("x2","y2"),number("duration_ms",1.0,60000.0).toInt()));null }
            "shot" -> {
                val name=a.getString("filename")
                require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,149}\\.png"))) { "无效截图文件名" }
                require(name in shots || shots.size<200) { "截图数量超过上限" }
                val data=png()
                require(shots.values.sumOf { it.length() }-(shots[name]?.length() ?: 0)+data.size<=128L*1024*1024) { "截图总量超过上限" }
                val file=saveShot(directory,name,data,ShotRegions(),s.width,s.height,decisions)
                shots[name]=file;onShot(name,"","Python","流程截图");name
            }
            "detect" -> JSONArray(requireNotNull(s.vision) { "视觉未配置" }.detect(png())
                .filter { a.optString("label").let { label -> label.isBlank() || label=="null" || it.label==label } }
                .map { b -> JSONObject().put("label",b.label).put("score",b.score).put("left",b.left).put("top",b.top)
                    .put("right",b.right).put("bottom",b.bottom).put("cx",b.centerX).put("cy",b.centerY) })
            "local_ai" -> LocalModel(context,s::stopped).use { it.analyze(png(),a.optString("prompt")) }
            else -> error("Android 不支持操作 $op")
        }
    }

    private fun transact(binder: IBinder, op: Int, write: (Parcel)->Unit = {}) {
        val request=Parcel.obtain(); val reply=Parcel.obtain()
        try { request.writeInterfaceToken("vmharvest.python.v1");write(request)
            check(binder.transact(op,request,reply,0));reply.readException()
        } finally { request.recycle();reply.recycle() }
    }
}
