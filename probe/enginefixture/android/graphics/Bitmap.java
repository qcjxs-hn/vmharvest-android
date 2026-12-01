package android.graphics;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import javax.imageio.ImageIO;

/** JVM-only graphics bridge for exercising the application's actual PNG writer. */
public final class Bitmap {
    public static final class Config { public static final Config ARGB_8888 = new Config(); }
    public static final class CompressFormat { public static final CompressFormat PNG = new CompressFormat(); }
    private final BufferedImage image;
    Bitmap(BufferedImage image) { this.image = image; }
    public int getWidth() { return image.getWidth(); }
    public int getHeight() { return image.getHeight(); }
    public boolean isMutable() { return true; }
    public static Bitmap createBitmap(Bitmap source, int x, int y, int w, int h) { return new Bitmap(source.image.getSubimage(x,y,w,h)); }
    public Bitmap copy(Config config, boolean mutable) { throw new AssertionError("Fixture bitmap is mutable"); }
    public void getPixels(int[] p, int off, int stride, int x, int y, int w, int h) { image.getRGB(x,y,w,h,p,off,stride); }
    public void setPixels(int[] p, int off, int stride, int x, int y, int w, int h) { image.setRGB(x,y,w,h,p,off,stride); }
    public boolean compress(CompressFormat format, int quality, OutputStream output) {
        try { return ImageIO.write(image,"PNG",output); } catch (IOException e) { throw new IllegalStateException(e); }
    }
    public void recycle() {}
}
