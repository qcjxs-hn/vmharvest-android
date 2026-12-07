package android.graphics

import java.awt.image.BufferedImage
import java.io.File
import java.io.OutputStream
import javax.imageio.ImageIO

// Java2D supplies PNG pixels for the device-free ResultOcr delivery probe.
class Bitmap(private val image: BufferedImage) {
    val width get() = image.width
    val height get() = image.height
    enum class CompressFormat { PNG }
    fun compress(format: CompressFormat, quality: Int, out: OutputStream) = ImageIO.write(image, format.name, out)
    fun getPixel(x: Int, y: Int) = image.getRGB(x, y)
    fun getPixels(buf: IntArray, offset: Int, stride: Int, x: Int, y: Int, w: Int, h: Int) {
        image.getRGB(x, y, w, h, buf, offset, stride)
    }
    fun recycle() {}
    companion object {
        fun createBitmap(bitmap: Bitmap, x: Int, y: Int, w: Int, h: Int) = Bitmap(bitmap.image.getSubimage(x,y,w,h))
    }
}
object BitmapFactory {
    fun decodeFile(path: String) = ImageIO.read(File(path))?.let(::Bitmap)
}
