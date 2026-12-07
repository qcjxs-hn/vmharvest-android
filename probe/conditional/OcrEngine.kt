package com.vmharvest.agent

import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

class OcrEngine {
    data class Block(val text: String, val top: Int = 0, val left: Int = 0, val bottom: Int = 1, val right: Int = 1)
    val reads = mutableListOf<Int>()
    fun recognize(png: ByteArray): List<Block> {
        val crop = ImageIO.read(ByteArrayInputStream(png))
        check(crop.width == 20 && crop.height == 10)
        val n = crop.getRGB(0,0) and 255
        reads.add(n)
        return listOf(Block(n.toString()))
    }
}
