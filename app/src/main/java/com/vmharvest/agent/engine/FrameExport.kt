package com.vmharvest.agent.engine

import android.graphics.Bitmap
import java.io.OutputStream

/** Streaming BMP/GIF writers: exports need no extra native dependency or retained frame list. */
internal object FrameExport {
    private fun OutputStream.u16(n: Int) { write(n and 255);write(n ushr 8 and 255) }
    private fun OutputStream.u32(n: Int) { u16(n and 65535);u16(n ushr 16) }
    fun bmp(image: Bitmap, out: OutputStream) {
        val w=image.width;val h=image.height;val stride=(w*3+3)/4*4
        out.write(byteArrayOf(66,77));out.u32(54+stride*h);out.u32(0);out.u32(54)
        out.u32(40);out.u32(w);out.u32(h);out.u16(1);out.u16(24);out.u32(0);out.u32(stride*h)
        repeat(4) { out.u32(0) }
        val pixels=IntArray(w)
        for(y in h-1 downTo 0) {
            image.getPixels(pixels,0,w,0,y,w,1)
            for(p in pixels) { out.write(p and 255);out.write(p ushr 8 and 255);out.write(p ushr 16 and 255) }
            repeat(stride-w*3) { out.write(0) }
        }
    }
    class Gif(private val out: OutputStream, private val width: Int, private val height: Int) {
        init {
            out.write("GIF89a".toByteArray());out.u16(width);out.u16(height)
            out.write(0xf7);out.write(0);out.write(0)
            for(i in 0..255) { out.write((i ushr 5)*255/7);out.write((i ushr 2 and 7)*255/7);out.write((i and 3)*255/3) }
            out.write(byteArrayOf(0x21,0xff.toByte(),11));out.write("NETSCAPE2.0".toByteArray())
            out.write(byteArrayOf(3,1,0,0,0))
        }
        fun frame(image: Bitmap, delayMs: Int) {
            require(image.width==width && image.height==height)
            out.write(byteArrayOf(0x21,0xf9.toByte(),4,4));out.u16(maxOf(2,delayMs/10));out.write(byteArrayOf(0,0))
            out.write(0x2c);out.u16(0);out.u16(0);out.u16(width);out.u16(height);out.write(0);out.write(8)
            val block=java.io.ByteArrayOutputStream(255);var bits=0;var count=0;var symbols=0
            fun byte(value: Int) { block.write(value);if(block.size()==255) { out.write(255);block.writeTo(out);block.reset() } }
            fun code(value: Int) {
                bits=bits or (value shl count);count+=9
                while(count>=8) { byte(bits and 255);bits=bits ushr 8;count-=8 }
            }
            code(256)
            val row=IntArray(width)
            for(y in 0 until height) {
                image.getPixels(row,0,width,0,y,width,1)
                for(p in row) {
                    code((p ushr 16 and 0xe0) or (p ushr 11 and 0x1c) or (p ushr 6 and 3))
                    symbols++
                    if(symbols==200) { code(256);symbols=0 }
                }
            }
            code(257);if(count>0) byte(bits and 255)
            if(block.size()>0) { out.write(block.size());block.writeTo(out) }
            out.write(0)
        }
        fun finish() { out.write(0x3b) }
    }
}
