package com.vmharvest.agent.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.vmharvest.agent.OcrClient
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

/** Screen queries use one immutable authoring-coordinate frame. No additional ML library. */
internal class ScreenQuery(private val image: Bitmap,private val active: ()->Unit) {
    private val width=image.width
    private val height=image.height
    private val pixels=IntArray(width*height).also { image.getPixels(it,0,width,0,0,width,height) }
    private fun bounds(raw: JSONArray?): Rect {
        val r=raw?.let(Rect::parse) ?: Rect(0,0,width,height)
        require(r.left>=0 && r.top>=0 && r.width>0 && r.height>0 && r.right<=width && r.bottom<=height)
        return r
    }
    private fun hsv(p: Int): FloatArray=FloatArray(3).also { Color.colorToHSV(p,it);it[1]*=100;it[2]*=100 }
    private data class ColorSpec(val target: List<Int>,val delta: List<Int>,val hsv: Boolean)
    private fun palette(text: String): List<ColorSpec> {
        val words=text.trim().split(Regex("[|｜,，;；\\s]+"));require(words.size in 1..10)
        return words.map { raw ->
            val parts=raw.removePrefix("#").split('-');require(parts.size in 1..2)
            val space=parts[0].contains('.')
            fun value(s: String): List<Int> = if(space) s.split('.').map { it.toInt() }.also {
                require(it.size==3 && it[0] in 0..360 && it[1] in 0..100 && it[2] in 0..100)
            } else {
                require(s.matches(Regex("[0-9a-fA-F]{6}")))
                listOf(s.take(2).toInt(16),s.substring(2,4).toInt(16),s.takeLast(2).toInt(16))
            }
            ColorSpec(value(parts[0]),if(parts.size==2) value(parts[1]) else listOf(0,0,0),space)
        }
    }
    private fun hit(p: Int,specs: List<ColorSpec>,similarity: Double): Boolean = specs.any { spec ->
        if(!spec.hsv) listOf(16,8,0).indices.all { i ->
            abs((p ushr listOf(16,8,0)[i] and 255)-spec.target[i])<=spec.delta[i]+(100-similarity)*2.55+1e-8
        } else {
            val v=hsv(p);val dh=abs(v[0]-spec.target[0]%360)
            minOf(dh,360-dh)<=spec.delta[0]+(100-similarity)*1.8+0.001 &&
                abs(v[1]-spec.target[1])<=spec.delta[1]+100-similarity+0.001 &&
                abs(v[2]-spec.target[2])<=spec.delta[2]+100-similarity+0.001
        }
    }
    private fun scalar(p: Int): JSONObject=JSONObject().put("rgb","#%06X".format(p and 0xffffff))
        .put("hsv",JSONArray(hsv(p).mapIndexed { i,v -> if(i==0) v.roundToInt()%360 else v.roundToInt() }))
    private fun template(raw: JSONObject): Bitmap {
        val encoded=raw.getString("png");require(encoded.length<=24_000_000)
        val data=java.util.Base64.getDecoder().decode(encoded)
        val options=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(data,0,data.size,options)
        require(options.outWidth>0 && options.outHeight>0 && options.outWidth.toLong()*options.outHeight<=4194304)
        return requireNotNull(BitmapFactory.decodeByteArray(data,0,data.size))
    }
    private data class TemplateHit(val x: Int,val y: Int,val score: Double)
    private fun compare(template: Bitmap,area: Rect,threshold: Double,limit: Int): List<TemplateHit> {
        val w=template.width;val h=template.height
        require(w<=area.width && h<=area.height) { "模板比识别区域大" }
        val source=IntArray(w*h).also { template.getPixels(it,0,w,0,0,w,h) }
        val offsets=source.indices.filter { source[it] ushr 24 != 0 };require(offsets.isNotEmpty()) { "模板完全透明" }
        val energy=maxOf(offsets.sumOf { i -> listOf(0,8,16).sumOf { shift -> (source[i] ushr shift and 255).toDouble().pow(2) } },
            offsets.size*3.0*32*32)
        val maximum=energy*(1-threshold/100).pow(2)
        val hits=mutableListOf<TemplateHit>()
        var comparisons=0L
        for(y in area.top..area.bottom-h) {
            active()
            for(x in area.left..area.right-w) {
                var residual=0.0
                for(i in offsets) {
                    comparisons++
                    if(comparisons%4096L==0L) { active();require(comparisons<=50_000_000) { "模板计算量过大，请缩小查询区域" } }
                    val a=source[i];val b=pixels[(y+i/w)*width+x+i%w]
                    for(shift in listOf(0,8,16)) residual+=((a ushr shift and 255)-(b ushr shift and 255)).toDouble().pow(2)
                    if(residual>maximum) break
                }
                if(residual<=maximum) {
                    require(hits.size<100000) { "模板命中过多，请缩小查询区域" }
                    hits.add(TemplateHit(x+w/2,y+h/2,100*(1-sqrt(residual/energy))))
                }
            }
        }
        val result=mutableListOf<TemplateHit>()
        for(point in hits.sortedByDescending { it.score }) {
            if(result.none { abs(it.x-point.x)<maxOf(1,w/2) && abs(it.y-point.y)<maxOf(1,h/2) }) result.add(point)
            if(result.size==limit) break
        }
        return result
    }
    fun icon(o: JSONObject): Pair<String?,Double> {
        val area=bounds(o.getJSONArray("region"));val threshold=o.optDouble("similarity",90.0)
        require(threshold in 1.0..100.0)
        val samples=o.getJSONArray("samples");require(samples.length() in 1..256)
        val scores=mutableMapOf<String,Double>()
        for(i in 0 until samples.length()) {
            active();val sample=samples.getJSONObject(i);val value=sample.getString("value");require(value.isNotBlank())
            val bitmap=template(sample)
            try {
                val score=compare(bitmap,area,threshold,1).firstOrNull()?.score ?: 0.0
                scores[value]=maxOf(scores[value]?:0.0,score)
            } finally { bitmap.recycle() }
        }
        val best=scores.entries.sortedByDescending { it.value }
        return if(best[0].value<threshold || best.size>1 && best[0].value-best[1].value<1 && best[1].value>=threshold)
            null to best[0].value else best[0].key to best[0].value
    }

    fun evaluate(o: JSONObject,blocks: List<OcrClient.Block> = emptyList()): JSONArray {
        val area=bounds(o.optJSONArray("region"));val similarity=o.optDouble("similarity",100.0)
        val limit=o.optInt("limit",1);val direction=o.optString("direction","tl")
        require(similarity in 0.0..100.0 && limit in 1..10000 && direction in setOf("tl","tr","bl","br"))
        val rows=mutableListOf<JSONObject>()
        fun add(x: Int,y: Int,row: JSONObject=JSONObject()) { rows.add(row.put("x",x).put("y",y)) }
        val ys=if(direction[0]=='t') area.top until area.bottom else area.bottom-1 downTo area.top
        val xs=if(direction[1]=='l') area.left until area.right else area.right-1 downTo area.left
        when(o.getString("mode")) {
            "pixel","compare" -> {
                val point=o.getJSONArray("point");val x=point.getInt(0);val y=point.getInt(1)
                require(x in area.left until area.right && y in area.top until area.bottom)
                val p=pixels[y*width+x]
                if(o.getString("mode")=="pixel" || hit(p,palette(o.getString("colors")),similarity)) add(x,y,scalar(p))
            }
            "mean" -> {
                val sums=DoubleArray(3);var hx=0.0;var hy=0.0;var sat=0.0;var brightness=0.0;var count=0
                for(y in ys) { active();for(x in xs) {
                    val p=pixels[y*width+x];for(i in 0..2) sums[i]+=(p ushr (16-i*8) and 255)
                    val hsv=hsv(p);hx+=cos(hsv[0]*PI/180)*hsv[1];hy+=sin(hsv[0]*PI/180)*hsv[1]
                    sat+=hsv[1];brightness+=hsv[2];count++
                } }
                val rgb=sums.map { (it/count).roundToInt() };val row=scalar((rgb[0] shl 16) or (rgb[1] shl 8) or rgb[2])
                row.put("hsv",JSONArray(listOf(if(hypot(hx,hy)>0.0001) ((atan2(hy,hx)*180/PI).roundToInt()+360)%360 else 0,
                    (sat/count).roundToInt(),(brightness/count).roundToInt())))
                add(area.centerX,area.centerY,row)
            }
            "text" -> {
                fun clean(text: String)=java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFKC)
                    .replace(Regex("\\s+"),"").lowercase()
                val words=o.optString("text").split('|').map(::clean).filter { it.isNotBlank() }
                blocks.filter { it.centerX in area.left until area.right && it.centerY in area.top until area.bottom &&
                    clean(it.text).isNotBlank() && (words.isEmpty() || words.any { word ->
                        if(o.optBoolean("exact")) clean(it.text)==word else clean(it.text).contains(word) }) }
                    .forEach { add(it.centerX,it.centerY,JSONObject().put("text",it.text)) }
            }
            "color","points" -> {
                val specs=mutableListOf(Triple(0,0,palette(o.getString("colors"))))
                if(o.getString("mode")=="points") {
                    val points=o.getJSONArray("points");require(points.length() in 1..100)
                    for(i in 0 until points.length()) { val p=points.getJSONObject(i);specs.add(Triple(p.getInt("dx"),p.getInt("dy"),palette(p.getString("colors")))) }
                }
                outer@for(y in ys) { active();for(x in xs) {
                    if(specs.all { (dx,dy,colors) -> x+dx in area.left until area.right && y+dy in area.top until area.bottom &&
                            hit(pixels[(y+dy)*width+x+dx],colors,similarity) }) add(x,y)
                    if(rows.size==limit) break@outer
                } }
            }
            "templates" -> {
                val templates=o.getJSONArray("templates");require(templates.length() in 1..100)
                for(i in 0 until templates.length()) {
                    val row=templates.getJSONObject(i);val bitmap=template(row)
                    try { compare(bitmap,area,similarity,limit).forEach { add(it.x,it.y,JSONObject().put("name",row.getString("name"))) } }
                    finally { bitmap.recycle() }
                }
            }
            "glyphs" -> glyphs(o,area,similarity,limit,::add)
            else -> error("未知图色查询模式")
        }
        val sorted=rows.sortedWith(compareBy({ if(direction[0]=='t') it.getInt("y") else -it.getInt("y") },
            { if(direction[1]=='l') it.getInt("x") else -it.getInt("x") })).take(limit)
        return JSONArray(sorted)
    }

    private fun glyphs(o: JSONObject,area: Rect,similarity: Double,limit: Int,add: (Int,Int,JSONObject)->Unit) {
        val banks=o.getJSONArray("banks");require(banks.length() in 1..10)
        val colors=palette(o.getString("ocr_colors"));val words=o.optString("text").split('|').filter { it.isNotBlank() }
        var emitted=0
        for(i in 0 until banks.length()) {
            val bank=banks.getJSONObject(i);val data=bank.getString("data");require(data.length<=1_000_000)
            for(line in data.lineSequence().filter { it.isNotBlank() }) {
                active();val pieces=line.split('$');require(pieces.size==4)
                val word=pieces[1].trim();if(words.isNotEmpty() && word !in words) continue
                val h=if(bank.optString("layout","recorded")=="legacy11") 11 else pieces[3].trim().toInt()
                require(h in 4..256 && pieces[0].matches(Regex("[0-9a-fA-F]{1,32768}")))
                val bits=pieces[0].flatMap { c -> val n=c.digitToInt(16);(3 downTo 0).map { n and (1 shl it)!=0 } }
                val w=bits.size/h;require(w in 1..512 && bits.size-w*h<=3 && bits.drop(w*h).none { it })
                if(w>area.width || h>area.height) continue
                val allowed=(bits.take(w*h).count { it }*(100-similarity)/100).toInt()
                for(y in area.top..area.bottom-h) { active();for(x in area.left..area.right-w) {
                    var wrong=0
                    loop@for(dx in 0 until w) for(dy in 0 until h) {
                        var foreground=hit(pixels[(y+dy)*width+x+dx],colors,100.0)
                        if(o.optBoolean("background")) foreground=!foreground
                        if(foreground!=bits[dx*h+dy]) wrong++
                        if(wrong>allowed) break@loop
                    }
                    if(wrong<=allowed) { add(x+w/2,y+h/2,JSONObject().put("text",word).put("name",bank.getString("name")))
                        emitted++;if(emitted==limit) return }
                } }
            }
        }
    }
}
