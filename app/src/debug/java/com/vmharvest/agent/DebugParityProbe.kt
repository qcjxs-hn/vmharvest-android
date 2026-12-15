package com.vmharvest.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.vmharvest.agent.engine.DeviceChannel
import com.vmharvest.agent.engine.Session
import org.json.JSONObject
import java.io.File

/** Runs only in an explicitly built QA package. Never touches a production task or game. */
class DebugParityProbe : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!context.packageName.endsWith(".qa")) return
        val pending=goAsync()
        Thread {
            val report=JSONObject()
            val output=File(context.getExternalFilesDir(null),"parity").apply { mkdirs() }
            try {
                if (intent.getStringExtra("mode") == "images") {
                    val image=android.graphics.Bitmap.createBitmap(8,8,android.graphics.Bitmap.Config.ARGB_8888)
                    image.eraseColor(android.graphics.Color.RED)
                    val query=com.vmharvest.agent.engine.ScreenQuery(image,{})
                    val pixel=query.evaluate(JSONObject("""{"mode":"pixel","point":[2,3]}"""))
                    check(pixel.getJSONObject(0).getString("rgb")=="#FF0000")
                    val colors=query.evaluate(JSONObject("""{"mode":"color","colors":"FF0000","limit":2}"""))
                    check(colors.length()==2 && colors.getJSONObject(1).getInt("x")==1)
                    val no=query.evaluate(JSONObject("""{"mode":"compare","point":[0,0],"colors":"00FF00"}"""))
                    check(no.length()==0)
                    File(output,"image.bmp").outputStream().use { com.vmharvest.agent.engine.FrameExport.bmp(image,it) }
                    File(output,"image.gif").outputStream().use { out ->
                        val gif=com.vmharvest.agent.engine.FrameExport.Gif(out,8,8);gif.frame(image,100)
                        image.eraseColor(android.graphics.Color.BLUE);gif.frame(image,100);gif.finish()
                    }
                    val before=com.vmharvest.agent.engine.OutcomeModel.feature(image)
                    image.eraseColor(android.graphics.Color.GREEN)
                    val after=com.vmharvest.agent.engine.OutcomeModel.feature(image)
                    fun encoded(data: ByteArray)=java.util.Base64.getEncoder().encodeToString(data)
                    val model=com.vmharvest.agent.engine.OutcomeModel(JSONObject().put("distance",10).put("margin",1)
                        .put("examples",org.json.JSONArray().put(JSONObject().put("label","success").put("before",encoded(before)).put("after",encoded(after)))
                            .put(JSONObject().put("label","failure").put("before",encoded(before)).put("after",encoded(before)))))
                    check(model.predict(before,after)=="success" && model.predict(before,before)=="failure")
                    val sample=java.io.ByteArrayOutputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it);it.toByteArray() }
                    val icon=com.vmharvest.agent.engine.ScreenQuery(image,{}).icon(JSONObject().put("region",org.json.JSONArray(listOf(0,0,8,8)))
                        .put("samples",org.json.JSONArray().put(JSONObject().put("value","green").put("png",encoded(sample)))))
                    check(icon.first=="green")
                    image.recycle();report.put("ok",true).put("query",true).put("icon",true).put("outcome",true).put("bmp_gif",true)
                } else if (intent.getStringExtra("mode") == "ai") {
                    val image=android.graphics.Bitmap.createBitmap(128,96,android.graphics.Bitmap.Config.ARGB_8888)
                    image.eraseColor(android.graphics.Color.WHITE)
                    android.graphics.Canvas(image).drawCircle(64f,48f,24f,android.graphics.Paint().apply { color=android.graphics.Color.RED })
                    val bytes=java.io.ByteArrayOutputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it);it.toByteArray() }
                    image.recycle()
                    report.put("analysis",LocalModel(context).use { it.analyze(bytes,"Describe the color and shape shown. Answer briefly.") })
                    report.put("ok",true)
                } else {
                    val shell=RootShell(context.cacheDir)
                    val ocr=OcrEngine.get(context,OcrSettings.resolve(null,AppConfig(context)))
                    val session=Session(shell,DeviceChannel(shell),ocr,emptyMap(),{}, { false })
                    val secret=File(context.filesDir,"private-token-probe").apply { writeText("fixture-private") }
                    val logs=mutableListOf<String>()
                    val sample=android.graphics.Bitmap.createBitmap(8,8,android.graphics.Bitmap.Config.ARGB_8888)
                    sample.eraseColor(android.graphics.Color.RED)
                    val png=java.io.ByteArrayOutputStream().use { sample.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it);it.toByteArray() }
                    sample.recycle()
                    val encoded=java.util.Base64.getEncoder().encodeToString(png)
                    val encodedSecret=java.util.Base64.getEncoder().encodeToString(secret.absolutePath.toByteArray())
                    val source="""
                        def run(ctx):
                            import os, base64, socket, subprocess, ctypes
                            private_path = base64.b64decode("$encodedSecret").decode()
                            assert not os.path.exists(private_path)
                            try:
                                open(private_path, "rb")
                            except (PermissionError, FileNotFoundError):
                                pass
                            else:
                                raise AssertionError("runtime read Agent private data")
                            try:
                                subprocess.run(["/system/bin/id"], check=True)
                            except PermissionError:
                                pass
                            else:
                                raise AssertionError("runtime spawned executable")
                            libc = ctypes.CDLL(None, use_errno=True)
                            assert libc.socket(2, 1, 0) == -1 and ctypes.get_errno() == 1
                            try:
                                socket.socket().connect(("127.0.0.1", 9))
                            except PermissionError:
                                pass
                            else:
                                raise AssertionError("runtime has network permission")
                            ctx.shot("01_role_info.png", base64.b64decode("$encoded"))
                            ctx.log("PYTHON_LOCAL_OK")
                    """.trimIndent()
                    val result=PythonCollector(context,source,"full",JSONObject(),session,output,{_,_,_,_->},logs::add,CaptureDecisions()).run()
                    check(result.status=="success" && File(output,"01_role_info.png").isFile && "PYTHON_LOCAL_OK" in logs) { result.reason }
                    val start=System.nanoTime()
                    val infinite=PythonCollector(context,"while True: pass","full",JSONObject(),session,
                        output,{_,_,_,_->},{},CaptureDecisions(),1500).run()
                    check(infinite.status=="failed" && infinite.reason=="python_timeout" && System.nanoTime()-start<15_000_000_000L) { infinite.reason }
                    report.put("ok",true).put("python",true).put("separate_uid",true)
                        .put("no_network",true).put("timeout",true)
                    secret.delete()
                }
            } catch(error: Throwable) { report.put("ok",false).put("error",error.javaClass.simpleName+":"+error.message) }
            finally {
                File(output,when(intent.getStringExtra("mode")) { "ai" -> "ai-report.json"; "images" -> "images-report.json"; else -> "python-report.json" }).writeText(report.toString())
                android.util.Log.i("vmharvest-parity",report.toString());pending.finish()
            }
        }.start()
    }
}
