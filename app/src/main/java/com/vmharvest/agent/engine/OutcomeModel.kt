package com.vmharvest.agent.engine

import android.graphics.Bitmap
import org.json.JSONObject
import kotlin.math.abs

/** Same 24x16 RGB feature and nearest-neighbour decision as vmharvest.outcome_model. */
internal class OutcomeModel(options: JSONObject) {
    private data class Sample(val label: String,val before: ByteArray,val after: ByteArray)
    private val distance=options.getDouble("distance").also { require(it in 0.0..100.0) }
    private val margin=options.getDouble("margin").also { require(it>0 && it<=100) }
    private val examples=options.getJSONArray("examples").let { a ->
        require(a.length() in 1..256)
        List(a.length()) { i -> val row=a.getJSONObject(i)
            Sample(row.getString("label"),decode(row.getString("before")),decode(row.getString("after"))) }
    }
    init {
        val labels=examples.map { it.label }.toSet()
        require(labels.containsAll(setOf("success","failure")) && labels.all { it in setOf("success","failure","loading") })
    }
    private fun decode(text: String)=java.util.Base64.getDecoder().decode(text).also { require(it.size==1152) }
    fun predict(before: ByteArray,after: ByteArray): String {
        val scores=mutableMapOf<String,Double>()
        for(sample in examples) {
            var sum=0L
            for(i in before.indices) sum+=abs((sample.before[i].toInt() and 255)-(before[i].toInt() and 255))+
                3*abs((sample.after[i].toInt() and 255)-(after[i].toInt() and 255))
            val d=sum*100.0/(1152*4*255)
            scores[sample.label]=minOf(scores[sample.label]?:Double.MAX_VALUE,d)
        }
        val ranked=scores.entries.sortedBy { it.value }
        return if(ranked[0].value<=distance && ranked[1].value-ranked[0].value>=margin) ranked[0].key else "unknown"
    }
    companion object {
        fun feature(image: Bitmap): ByteArray {
            val result=ByteArray(1152);var index=0
            for(y in 0 until 16) for(x in 0 until 24) {
                val l=(x*image.width/24.0+0.5).toInt().coerceAtMost(image.width-1)
                val t=(y*image.height/16.0+0.5).toInt().coerceAtMost(image.height-1)
                val r=maxOf(l+1,((x+1)*image.width/24.0+0.5).toInt()).coerceAtMost(image.width)
                val b=maxOf(t+1,((y+1)*image.height/16.0+0.5).toInt()).coerceAtMost(image.height)
                val p=IntArray((r-l)*(b-t));image.getPixels(p,0,r-l,l,t,r-l,b-t)
                for(shift in listOf(16,8,0)) result[index++]=((p.sumOf { (it ushr shift and 255).toLong() }+p.size/2)/p.size).toInt().toByte()
            }
            return result
        }
    }
}
