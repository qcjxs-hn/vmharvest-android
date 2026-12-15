package com.vmharvest.agent.engine

import android.graphics.BitmapFactory
import com.vmharvest.agent.CaptureDecisions
import com.vmharvest.agent.OcrClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.math.abs

/** Cross-game blocks. All geometry is expressed in the script's reference resolution. */
internal class CollectionOps(
    private val s: Session, private val output: File, private val root: File,
    private val decisions: CaptureDecisions,
    private val record: (String, File, Step) -> Unit,
    private val vars: MutableMap<String,String>,
    private val taskFields: TaskFields = TaskFields(),
    private val invokeFlow: (String,File) -> Map<String,Pair<File,String>>,
) {
    companion object {
        val actions = setOf("identify_page", "anchor_action", "foreach_item", "wait_stable",
            "read_fields", "input_sequence", "capture_views", "checkpoint", "image_collage", "select_slot", "screen_query", "icon_property", "frame_export", "assess_action")
        fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private val beforeFrames = mutableMapOf<String, ByteArray>()
    private val seen = mutableMapOf<String, JSONObject>()
    private val checkpoints = mutableMapOf<String, Pair<File,List<String>>>()
    private val shots = mutableMapOf<String, String>()
    private lateinit var step: Step
    private val visits = mutableMapOf<Pair<String,String>,Int>()
    private var blocks = emptyList<OcrClient.Block>()
    private fun observe() { blocks = s.observe() }
    private fun frame() = requireNotNull(s.lastFrame)
    private fun JSONObject.list(key: String) = getJSONArray(key).let { a -> List(a.length()) { a.getJSONObject(it) } }
    private fun JSONObject.int(key: String, fallback: Int, lo: Int, hi: Int) =
        optInt(key, fallback).also { require(it in lo..hi) { "$key 超出范围 $lo–$hi" } }
    private fun expand(value: String) = Regex("\\{([\\w]+)\\}").replace(value) { vars.getValue(it.groupValues[1]) }
    private fun region(a: JSONArray?): Rect {
        if (a == null || a.length() == 0) return Rect(0,0,s.width,s.height)
        require(a.length() == 4)
        return Rect.parse(a).also { r ->
            require(r.left >= 0 && r.top >= 0 && r.left < r.right && r.right <= s.width &&
                r.top < r.bottom && r.bottom <= s.height) { "区域超出参考画面 $a" }
        }
    }
    private fun Rect.contains(x: Int,y: Int) = x in left until right && y in top until bottom
    private fun point(a: JSONArray): Pair<Int,Int> {
        require(a.length() == 2)
        return (a.getInt(0) to a.getInt(1)).also { require(region(null).contains(it.first,it.second)) }
    }
    private fun text(r: Rect) = blocks.filter { r.contains(it.centerX,it.centerY) }
        .sortedWith(compareBy({it.top},{it.left})).joinToString(" ") { it.text.trim() }.trim()
    private fun match(raw: JSONObject, r: Rect? = null, forTap: Boolean = false): Pair<Int,Int>? {
        if (raw.has("var")) return if (vars[raw.getString("var")] == expand(raw.getString("equals"))) 0 to 0 else null
        if (raw.has("label")) {
            val area = r ?: region(raw.optJSONArray("region"))
            return requireNotNull(s.vision) { "未配置图标识别" }.detect(frame()).firstOrNull {
                it.label == raw.getString("label") && area.contains(it.centerX,it.centerY)
            }?.let { if (forTap) s.landing(Rect(it.left,it.top,it.right,it.bottom),area) else it.centerX to it.centerY }
        }
        val spec = JSONObject(raw.toString())
        if (spec.has("text")) {
            spec.put("text",expand(spec.getString("text")))
            if (!spec.has("by")) spec.put("by","ocr")
        }
        if (r != null) spec.put("region", JSONArray(listOf(r.left,r.top,r.right,r.bottom)))
        if (spec.optString("by") == "color" && spec.has("color")) {
            val area = region(spec.getJSONArray("region"))
            val components = spec.optJSONArray("color")
            val rgb = if (components != null) {
                require(components.length() == 3)
                (0..2).fold(0) { value,i -> (value shl 8) or components.getInt(i).also { require(it in 0..255) } }
            } else {
                val hex = spec.getString("color").removePrefix("#")
                (if (hex.length==3) hex.map { "$it$it" }.joinToString("") else hex).toInt(16)
            }
            val ps = pixels(frame(),area,emptyList())
            val means = (0..2).map { c -> ps.sumOf { it shr (c*8) and 255 }.toDouble()/ps.size }
            return if ((0..2).all { c -> abs(means[c]-(rgb shr (c*8) and 255)) <= spec.optInt("tolerance",40) })
                area.centerX to area.centerY else null
        }
        return s.findIn(blocks, Match.parse(spec), forTap)?.takeIf { r == null || r.contains(it.first,it.second) }
    }

    private fun pixels(png: ByteArray, area: Rect, masks: List<Rect>): IntArray {
        val b = requireNotNull(BitmapFactory.decodeByteArray(png,0,png.size)) { "无法读取画面" }
        try { return pixels(b,area,masks) } finally { b.recycle() }
    }
    private fun pixels(b: android.graphics.Bitmap, area: Rect, masks: List<Rect>): IntArray {
        return IntArray(48*48) { i ->
                val x = area.left + (2*(i%48)+1)*area.width/96
                val y = area.top + (2*(i/48)+1)*area.height/96
                if (masks.any { it.contains(x,y) }) 0 else b.getPixel(x*b.width/s.width,y*b.height/s.height)
        }
    }
    private fun sample(o: JSONObject, png: ByteArray = s.screencap()): IntArray {
        val masks = o.optJSONArray("masks")
        return pixels(png,region(o.optJSONArray("region")),
            List(masks?.length() ?: 0) { region(masks!!.getJSONArray(it)) })
    }
    private fun delta(a: IntArray,b: IntArray): Double {
        var sum = 0L
        for (i in a.indices) for (shift in listOf(0,8,16))
            sum += abs((a[i] shr shift and 255)-(b[i] shr shift and 255))
        return sum.toDouble()/(a.size*765)
    }

    private fun atomic(file: File, bytes: ByteArray) {
        file.parentFile!!.mkdirs()
        val tmp = File.createTempFile(".collection-", ".tmp",file.parentFile)
        try {
            tmp.writeBytes(bytes)
            Files.move(tmp.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
    }
    private fun safe(name: String): String {
        require(Regex("[\\p{L}\\p{N}_.-]{1,150}\\.png",RegexOption.IGNORE_CASE).matches(name) && !name.startsWith("."))
        return name
    }
    private fun shot(template: String, region: Rect? = null, png: ByteArray? = null) {
        val name = safe(expand(template))
        val dir = staging ?: output
        require(!File(dir,name).exists() && !File(output,name).exists()) { "截图文件已存在 $name" }
        val file = saveShot(dir,name,png ?: decisions.frame(s::stopped,s::screencap),
            step.shotRegions.copy(crop = region ?: step.shotRegions.crop),s.width,s.height,decisions)
        shots[name] = step.imageGroup.ifBlank { step.category }
        if (pending == null) record(name,file,step) else pending!!.add(name)
    }
    private var pending: MutableList<String>? = null
    private var staging: File? = null

    private fun perform(rows: List<JSONObject>, item: Pair<Int,Int>? = null) {
        require(rows.size <= 100)
        for (a in rows) {
            s.ensureRunning()
            a.optJSONObject("if")?.let { observe() }
            if (a.has("if") && match(a.getJSONObject("if")) == null) continue
            when (val op = a.getString("op")) {
                "tap", "hold", "tap_item" -> {
                    val p = when {
                        op == "tap_item" -> requireNotNull(item)
                        a.has("match") -> { observe(); requireNotNull(match(a.getJSONObject("match"), forTap=true)) { "未找到操作目标" } }
                        else -> point(a.getJSONArray("point"))
                    }
                    check(if (op == "hold") s.longPress(p,a.int("ms",800,1,60000)) else s.tap(p)) { "触摸操作失败" }
                }
                "swipe","drag" -> check(s.swipe(point(a.getJSONArray("from")),point(a.getJSONArray("to")),a.int("ms",400,1,60000))) { "拖动失败" }
                "flow" -> {
                    val dir = Files.createTempDirectory(output.parentFile!!.toPath(), ".item-flow-").toFile()
                    try {
                        val result = invokeFlow(a.getString("flow"),dir)
                        for ((_,entry) in result) {
                            val (file, group) = entry
                            val prefix = vars["item_id"]?.let { it + "_" }.orEmpty()
                            val name = safe(prefix + file.name)
                            val dest = File(staging ?: output,name)
                            require(!dest.exists() && !File(output,name).exists()) { "截图已存在 $name" }
                            atomic(dest,file.readBytes())
                            shots[name] = group.ifBlank { step.imageGroup.ifBlank { step.category } }
                            if (pending == null) record(name,dest,step.copy(imageGroup=shots.getValue(name)))
                            else pending!!.add(name)
                        }
                    } finally { dir.deleteRecursively() }
                }
                "anchor_action", "read_fields", "wait_stable" -> {
                    val outer = step
                    try { run(outer.copy(action=op,options=a)) } finally { step=outer }
                }
                "gesture" -> {
                    val path = a.list("path")
                    require(path.size in 1..100)
                    s.gesture(path.map { point(it.getJSONArray("point")) to it.int("hold_ms",0,0,60000) })
                }
                "key" -> key(a.getString("key"))
                "wait" -> s.waitMs(a.int("ms",0,0,60000).toLong())
                "shot" -> shot(a.getString("file"),a.optJSONArray("region")?.let { region(it) })
                "focus" -> {
                    val max = a.int("max",6,1,100)
                    for (i in 0..max) {
                        observe()
                        if (match(a.getJSONObject("until")) != null) break
                        require(i < max) { "焦点未到达目标" }
                        key(a.getString("key"))
                        s.waitMs(a.int("ms",250,0,60000).toLong())
                    }
                }
                "hover","wheel" -> error("$op 需要 PC 鼠标通道")
                else -> error("未知操作 $op")
            }
        }
    }
    private fun key(name: String) = check(s.key(when(name.lowercase()) {
        "left","right","up","down" -> "KEYCODE_DPAD_" + name.uppercase()
        "back" -> "4"
        "enter" -> "66"
        "home" -> "3"
        else -> name
    })) { "按键失败 $name" }

    fun run(step: Step): String? {
        this.step = step
        val o = requireNotNull(step.options)
        when (step.action) {
            "identify_page" -> {
                observe()
                val state = o.list("states").firstOrNull { st ->
                    st.list("all").let { it.isNotEmpty() && it.all { m -> match(m) != null } }
                }
                vars[o.getString("variable")] = state?.getString("name") ?: "unknown"
                if (state != null) return route(state.optString("to"),o)
                atomic(File(output,"diagnostics/unknown_" + System.nanoTime() + ".png"),frame())
                return route(o.optString("unknown_to"),o).also { require(it.isNotBlank()) { "未识别页面，已保存现场" } }
            }
            "anchor_action" -> {
                observe()
                val (x,y) = requireNotNull(match(o.getJSONObject("anchor"))) { "未找到锚点" }
                val a = o.getJSONArray("relative")
                val area = region(JSONArray(listOf(maxOf(0,x+a.getInt(0)),maxOf(0,y+a.getInt(1)),
                    minOf(s.width,x+a.getInt(2)),minOf(s.height,y+a.getInt(3)))))
                when(o.getString("operation")) {
                    "tap" -> {
                        val target = o.optJSONObject("target")
                        check(s.tap(if (target == null || target.length() == 0) area.centerX to area.centerY
                              else requireNotNull(match(target,area)) { "锚点附近未找到目标" })) { "点击失败" }
                    }
                    "read" -> vars[o.getString("variable")] = text(area).also { require(it.isNotBlank()) }
                    "shot" -> shot(o.getString("file"),area,frame())
                    else -> error("未知锚点操作")
                }
            }
            "read_fields" -> {
                observe()
                val values = mutableMapOf<String,String>()
                for (f in o.list("fields")) {
                    val t = text(region(f.getJSONArray("region")))
                    val value = when(f.optString("type","text")) {
                        "number" -> Regex("[-+]?\\d+(?:\\.\\d+)?").find(t.replace(",",""))?.value.orEmpty()
                        "text" -> t
                        else -> error("未知字段类型")
                    }
                    require(value.isNotEmpty() || f.optBoolean("optional")) { "读不到字段 " + f.getString("name") }
                    values[f.getString("name")] = value
                }
                vars.putAll(values)
                if (o.optBoolean("output")) {
                    val file = File(output,"fields.json")
                    val all = if(file.isFile) JSONObject(file.readText()) else JSONObject()
                    val id = vars["item_id"]
                    if(id != null) {
                        val items = all.optJSONObject("items") ?: JSONObject()
                        items.put(id,JSONObject(values.toMap()))
                        all.put("items",items)
                    } else values.forEach { (k,v) -> all.put(k,v) }
                    atomic(file,all.toString().toByteArray())
                }
            }
            "select_slot" -> {
                val field=o.optString("field","role_slot")
                require(field.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")))
                val total=o.int("count",0,1,100)
                val value=requireNotNull(taskFields.get(field)) { "任务缺少选位字段 $field" }.trim()
                require(value.matches(Regex("[1-9][0-9]{0,2}"))) { "选位必须是从 1 开始的整数" }
                val position=value.toInt();require(position in 1..total)
                val ref=o.getJSONArray("reference");require(ref.length()==2)
                val w=ref.getInt(0);val h=ref.getInt(1);require(w>0 && h>0)
                val a=Rect.parse(o.getJSONArray("region"))
                require(a.left>=0 && a.top>=0 && a.right<=w && a.bottom<=h && a.width>0 && a.height>0)
                val horizontal=o.getString("direction") == "horizontal"
                require(horizontal || o.getString("direction")=="vertical")
                val cols=if(horizontal) total else 1;val rows=if(horizontal) 1 else total
                require(a.width>=cols && a.height>=rows)
                val x=a.left+(2*((position-1)%cols)+1)*a.width/(2*cols)
                val y=a.top+(2*((position-1)/cols)+1)*a.height/(2*rows)
                s.ensureRunning();check(s.tap(x*s.width/w to y*s.height/h)) { "选位点击未被接收" }
            }
            "input_sequence" -> perform(o.list("actions"))
            "wait_stable" -> stable(o,!o.optBoolean("require_change",true))
            "capture_views" -> views(o)
            "foreach_item" -> {
                val keys = listOf("item","item_id","page")
                val saved = vars.filterKeys { it in keys }
                try { items(o) } finally { keys.forEach { vars.remove(it) }; vars.putAll(saved) }
            }
            "screen_query" -> {
                val image=queryFrame(o)
                try {
                    val query=ScreenQuery(image,s::ensureRunning)
                    val blocks=if(o.getString("mode")=="text") s.recognize(png(image)) else emptyList()
                    val result=query.evaluate(o,blocks)
                    val variable=o.optString("variable","hit");require(variable.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")))
                    vars[variable]=result.toString();vars[variable+"_count"]=result.length().toString()
                    val first=result.optJSONObject(0)
                    for(key in listOf("x","y","text","name","rgb","hsv")) vars[variable+"_"+key]=first?.opt(key)?.toString().orEmpty()
                    if(first!=null && o.optBoolean("click")) check(s.tap(first.getInt("x")*s.width/image.width to first.getInt("y")*s.height/image.height))
                    require(result.length()>0 || !o.optBoolean("required")) { "指定区域未找到目标" }
                } finally { image.recycle() }
            }
            "icon_property" -> {
                val key=o.getString("fieldKey");val label=o.getString("fieldName")
                require(key.isNotBlank() && label.isNotBlank())
                val image=queryFrame(o)
                val result=try { ScreenQuery(image,s::ensureRunning).icon(o) } finally { image.recycle() }
                require(result.first!=null || !o.optBoolean("required",true)) { "图标属性未命中或多个类别难以区分" }
                result.first?.let { s.recordProperty(JSONObject().put("fieldKey",key).put("fieldName",label),it) }
            }
            "frame_export" -> export(o)
            "assess_action" -> return assess(o)
            "checkpoint" -> checkpoint(o)
            else -> error("未知积木")
        }
        return null
    }

    private fun queryFrame(o: JSONObject, data: ByteArray = s.screencap()): android.graphics.Bitmap {
        val raw=requireNotNull(BitmapFactory.decodeByteArray(data,0,data.size))
        val ref=o.optJSONArray("reference")
        val w=ref?.getInt(0) ?: s.width;val h=ref?.getInt(1) ?: s.height
        require(w>0 && h>0 && w.toLong()*h<=8_000_000) { "参考画面过大" }
        if(raw.width==w && raw.height==h) return raw
        return try { android.graphics.Bitmap.createScaledBitmap(raw,w,h,true) } finally { raw.recycle() }
    }
    private fun png(image: android.graphics.Bitmap): ByteArray = java.io.ByteArrayOutputStream().use {
        check(image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it));it.toByteArray()
    }
    private fun cut(image: android.graphics.Bitmap,raw: JSONArray?): android.graphics.Bitmap {
        val r=raw?.let(Rect::parse) ?: Rect(0,0,image.width,image.height)
        require(r.left>=0 && r.top>=0 && r.width>0 && r.height>0 && r.right<=image.width && r.bottom<=image.height)
        return android.graphics.Bitmap.createBitmap(image,r.left,r.top,r.width,r.height)
    }
    private fun export(o: JSONObject) {
        val kind=o.optString("format","bmp");require(kind in setOf("bmp","gif"))
        var name=expand(o.optString("file","capture")).trim()
        require(name.matches(Regex("[\\p{L}\\p{N}_-][\\p{L}\\p{N}_. -]{0,100}")) && !name.contains(".."))
        if(!name.endsWith(".$kind",true)) name+=".$kind"
        val destination=File(output,"exports/$name");destination.parentFile!!.mkdirs()
        val temp=File.createTempFile(".export-",".tmp",destination.parentFile)
        val count=if(kind=="gif") o.int("frames",5,2,60) else 1
        val interval=o.int("interval_ms",250,20,10000)
        try {
            temp.outputStream().buffered().use { out ->
                var gif: FrameExport.Gif?=null
                for(i in 0 until count) {
                    s.ensureRunning();if(i>0) s.waitMs(interval.toLong())
                    val image=queryFrame(o)
                    val crop=cut(image,o.optJSONArray("region"))
                    try {
                        require(crop.width.toLong()*crop.height*count<=64_000_000)
                        if(kind=="bmp") FrameExport.bmp(crop,out) else {
                            if(gif==null) gif=FrameExport.Gif(out,crop.width,crop.height)
                            gif.frame(crop,interval)
                        }
                    } finally { if(crop!==image) crop.recycle();image.recycle() }
                }
                gif?.finish()
            }
            Files.move(temp.toPath(),destination.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }
    private fun assess(o: JSONObject): String? {
        val slot=o.getString("slot");require(slot.isNotBlank())
        val mode=o.optString("mode","check")
        if(mode=="before") {
            require(slot in beforeFrames || beforeFrames.size<8) { "尚未检查的操作前画面过多" }
            beforeFrames[slot]=s.screencap();return null
        }
        require(mode in setOf("check","collect"))
        val beforeData=requireNotNull(beforeFrames.remove(slot)) { "缺少同名操作前画面" }
        val before=queryFrame(JSONObject(),beforeData)
        val beforeCrop=cut(before,o.optJSONArray("region"))
        val feature=try { OutcomeModel.feature(beforeCrop) } finally { if(beforeCrop!==before) beforeCrop.recycle();before.recycle() }
        val packed=o.optJSONObject("learning")?.optJSONObject("active")
        packed?.optJSONObject("context")?.let { context ->
            require(context.optString("slot")==slot && context.getJSONArray("reference").toString()==JSONArray(listOf(s.width,s.height)).toString() &&
                context.getJSONArray("region").toString()==(o.optJSONArray("region") ?: JSONArray(listOf(0,0,s.width,s.height))).toString()) {
                "操作名称、区域或参考分辨率与训练样本不一致"
            }
        }
        val model=if(mode=="check" && packed!=null) OutcomeModel(packed) else null
        val deadline=System.nanoTime()+o.int("timeout_ms",3000,0,60000)*1_000_000L
        val required=o.int("confirm_frames",2,1,30);val interval=o.int("interval_ms",250,30,10000)
        var consecutive=0;var result="unknown";var afterData=beforeData
        do {
            s.ensureRunning();afterData=s.screencap()
            val image=queryFrame(JSONObject(),afterData);val crop=cut(image,o.optJSONArray("region"))
            val after=try { OutcomeModel.feature(crop) } finally { if(crop!==image) crop.recycle();image.recycle() }
            result=model?.predict(feature,after) ?: "unknown"
            consecutive=if(result=="success") consecutive+1 else 0
            if(consecutive>=required) { vars[slot]="success";return null }
            if(System.nanoTime()>=deadline) break
            s.waitMs(minOf(interval.toLong(),(deadline-System.nanoTime()).coerceAtLeast(0)/1_000_000))
        } while(true)
        if(result=="success") result="unknown"
        vars[slot]=result
        if(o.optBoolean("save_pair",true) || mode=="collect") {
            val folder=File(output,"diagnostics/outcome_"+System.nanoTime()).apply { mkdirs() }
            for((name,data) in listOf("before" to beforeData,"after" to afterData)) {
                val image=queryFrame(JSONObject(),data);val crop=cut(image,o.optJSONArray("region"))
                try { atomic(File(folder,"$name.png"),png(crop)) } finally { if(crop!==image) crop.recycle();image.recycle() }
            }
            atomic(File(folder,"region.json"),JSONObject().put("slot",slot).put("reference",JSONArray(listOf(s.width,s.height)))
                .put("region",o.optJSONArray("region") ?: JSONArray(listOf(0,0,s.width,s.height))).toString().toByteArray())
        }
        val target=o.optString(if(result=="failure") "failure_to" else "unknown_to")
        require(target.isNotBlank()) { "操作尚未确认成功（$result）；未训练时不会授权新动作" }
        return route(target,o)
    }

    private fun route(target: String, options: JSONObject): String {
        if (target.isNotEmpty()) {
            val key = step.name to target
            val count = (visits[key] ?: 0) + 1
            require(count <= options.int("max_visits",10,1,1000)) { "页面出口超过跳转上限 $target" }
            visits[key] = count
        }
        return target
    }
    private fun stable(o: JSONObject, alreadyChanged: Boolean) {
        val base = sample(o)
        var prev = base
        var changed = alreadyChanged
        var n = 0
        if (o.has("trigger")) perform(o.list("trigger"))
        val threshold = o.optDouble("threshold",0.015).also { require(it in 0.0..1.0) }
        val count = o.int("frames",3,2,100)
        val end = System.nanoTime() + o.int("timeout_ms",10000,1,600000)*1000000L
        while (System.nanoTime() < end) {
            s.waitMs(o.int("interval_ms",200,1,10000).toLong())
            val next = sample(o)
            if (!changed && delta(base,next)>threshold) { changed = true; n = 1 }
            else if (changed) n = if (delta(prev,next)<=threshold) n+1 else 1
            if (n >= count) return
            prev = next
        }
        error("画面变化或稳定超时")
    }
    private fun views(o: JSONObject) {
        val prior = mutableListOf<IntArray>()
        val threshold = o.getDouble("threshold").also { require(it in 0.0..1.0) }
        for (i in 1..o.int("max_views",8,1,500)) {
            s.ensureRunning()
            if (i>1) { perform(o.list("move")); s.waitMs(o.int("settle_ms",400,0,60000).toLong()); stable(o,true) }
            val png = s.screencap()
            val signature = sample(o,png)
            if (prior.any { delta(it,signature)<=threshold }) break
            vars["view"] = i.toString()
            shot(o.getString("file"),png=png)
            prior.add(signature)
            val stop = o.optJSONObject("stop")
            if (stop != null && stop.length()>0) { observe(); if(match(stop)!=null) break }
        }
    }

    private fun checkpoint(o: JSONObject) {
        val scope = o.getString("scope").also { require(it.isNotBlank()) }
        val file = File(root,hash(scope)+"/progress.json")
        val keys = o.getJSONArray("variables")
        checkpoints[scope] = file to List(keys.length()) { keys.getString(it) }
        when(o.getString("mode")) {
            "save" -> {
                val items = seen[scope] ?: JSONObject()
                for (key in items.keys()) for (name in items.getJSONObject(key).keys()) {
                    safe(name)
                    atomic(File(file.parentFile,"images/"+name+".bin"),File(output,name).readBytes())
                }
                persist(scope)
            }
            "resume" -> if(file.isFile) {
                val doc = JSONObject(file.readText())
                val values = doc.getJSONObject("variables")
                for (k in checkpoints.getValue(scope).second) if(values.has(k)) vars[k] = values.getString(k)
                val items = doc.getJSONObject("items")
                seen[scope] = items
                for(key in items.keys()) {
                    val files = items.getJSONObject(key)
                    for(name in files.keys()) {
                        safe(name)
                        val dest = File(output,name)
                        if(!dest.exists()) atomic(dest,File(file.parentFile,"images/"+name+".bin").readBytes())
                        shots[name] = files.getString(name)
                        record(name,dest,step.copy(imageGroup=shots.getValue(name)))
                    }
                }
                perform(o.list("recovery"))
            }
            else -> error("存档模式须为 resume 或 save")
        }
    }
    private fun persist(scope: String) {
        val (file,keys) = checkpoints[scope] ?: return
        val values = JSONObject()
        keys.forEach { k -> vars[k]?.let { values.put(k,it) } }
        atomic(file,JSONObject().put("variables",values).put("items",seen[scope] ?: JSONObject()).toString().toByteArray())
    }
    private fun items(o: JSONObject) {
        val scope = o.getString("scope")
        val done = seen.getOrPut(scope) { JSONObject() }
        val rows = o.int("rows",1,1,100)
        val cols = o.int("cols",1,1,100)
        val area = region(o.getJSONArray("region"))
        val limit = o.int("max_pages",1,1,500)
        val pages = mutableSetOf<List<String>>()
        fun scan(): List<Triple<String,String,Pair<Int,Int>>> {
            observe()
            val cells = mutableListOf<Triple<String,String,Pair<Int,Int>>>()
            val bitmap = if (o.getString("identity") == "image")
                requireNotNull(BitmapFactory.decodeByteArray(frame(),0,frame().size)) else null
            try {
            for (y in 0 until rows) for (x in 0 until cols) {
                val r = Rect(area.left+area.width*x/cols,area.top+area.height*y/rows,
                    area.left+area.width*(x+1)/cols,area.top+area.height*(y+1)/rows)
                val include = o.optJSONObject("include")
                if(include != null && include.length()>0 && match(include,r)==null) continue
                val value = when(o.getString("identity")) {
                    "text" -> text(r)
                    "image" -> hash(pixels(requireNotNull(bitmap),r,emptyList()).joinToString(","))
                    else -> error("未知标识模式")
                }
                if(value.isNotBlank()) cells.add(Triple(hash(value).take(24),value,r.centerX to r.centerY))
            }
            } finally { bitmap?.recycle() }
            return cells
        }
        for(page in 1..limit) {
            var cells = scan()
            if(cells.isEmpty() || !pages.add(cells.map { it.first })) break
            for(attempt in 0..rows*cols*2) {
                val (id,name,point) = cells.firstOrNull { !done.has(it.first) } ?: break
                require(attempt < rows*cols*2) { "条目标识持续变化，请检查列表范围" }
                vars.putAll(mapOf("item_id" to id,"item" to name,"page" to page.toString()))
                val newFiles = mutableListOf<String>()
                val dir = Files.createTempDirectory(output.parentFile!!.toPath(), ".pending-item-").toFile()
                pending = newFiles
                staging = dir
                try {
                    val body = o.list("body").also { require(it.isNotEmpty()) { "请配置逐项操作" } }
                    perform(body,point)
                    val files = JSONObject()
                    for(f in newFiles) {
                        files.put(f,shots.getValue(f))
                        checkpoints[scope]?.first?.let { atomic(File(it.parentFile,"images/"+f+".bin"),File(dir,f).readBytes()) }
                    }
                    done.put(id,files)
                    persist(scope)
                    for(f in newFiles) {
                        val dest = File(output,f)
                        atomic(dest,File(dir,f).readBytes())
                        record(f,dest,step.copy(imageGroup=shots.getValue(f)))
                    }
                } catch(e: Exception) {
                    newFiles.forEach { shots.remove(it) }
                    throw e
                } finally {
                    pending = null
                    staging = null
                    dir.deleteRecursively()
                }
                cells = scan()
            }
            val next = o.list("next")
            if(page == limit || next.isEmpty()) break
            perform(next)
        }
    }
}
