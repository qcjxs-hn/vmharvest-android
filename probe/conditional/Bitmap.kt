package android.graphics

import java.awt.image.BufferedImage
import java.io.File
import java.io.OutputStream
import javax.imageio.ImageIO

// Java2D supplies PNG pixels for the device-free ResultOcr delivery probe.
class Bitmap(internal val image: BufferedImage) {
    val width get() = image.width
    val height get() = image.height
    enum class Config { ARGB_8888 }
    enum class CompressFormat { PNG }
    fun compress(format: CompressFormat, quality: Int, out: OutputStream) = ImageIO.write(image, format.name, out)
    fun getPixel(x: Int, y: Int) = image.getRGB(x, y)
    fun getPixels(buf: IntArray, offset: Int, stride: Int, x: Int, y: Int, w: Int, h: Int) {
        image.getRGB(x, y, w, h, buf, offset, stride)
    }
    fun recycle() {}
    companion object {
        fun createBitmap(w: Int, h: Int, config: Config) = Bitmap(BufferedImage(w,h,BufferedImage.TYPE_INT_ARGB))
        fun createBitmap(bitmap: Bitmap, x: Int, y: Int, w: Int, h: Int) = Bitmap(bitmap.image.getSubimage(x,y,w,h))
    }
}
object BitmapFactory {
    class Options {
        var inJustDecodeBounds = false
        var outWidth = 0
        var outHeight = 0
        var inSampleSize = 1
    }
    fun decodeFile(path: String, options: Options): Bitmap? {
        val image = ImageIO.read(File(path)) ?: return null
        options.outWidth = image.width
        options.outHeight = image.height
        return if (options.inJustDecodeBounds) null else Bitmap(image)
    }
    fun decodeFile(path: String) = ImageIO.read(File(path))?.let(::Bitmap)
}

class Rect(val left: Int, val top: Int, val right: Int, val bottom: Int)
class Paint(flags: Int) { companion object { const val FILTER_BITMAP_FLAG = 2 } }
object Color {
    const val TRANSPARENT = 0
    fun parseColor(color: String) = java.awt.Color.decode(color).rgb
}
class Canvas(private val target: Bitmap) {
    fun drawColor(color: Int) {
        val g = target.image.createGraphics()
        try {
            g.color = java.awt.Color(color,true)
            g.fillRect(0,0,target.width,target.height)
        } finally { g.dispose() }
    }
    fun drawBitmap(bitmap: Bitmap, source: Rect?, dest: Rect, paint: Paint) {
        val g = target.image.createGraphics()
        try {
            g.drawImage(bitmap.image,dest.left,dest.top,dest.right,dest.bottom,0,0,bitmap.width,bitmap.height,null)
        } finally { g.dispose() }
    }
}
