package android.graphics;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;

public final class BitmapFactory {
    public static final class Options { public boolean inMutable; public Bitmap.Config inPreferredConfig; }
    public static Bitmap decodeByteArray(byte[] png, int start, int count, Options options) {
        try { return new Bitmap(ImageIO.read(new ByteArrayInputStream(png,start,count))); }
        catch (IOException e) { throw new IllegalArgumentException(e); }
    }
}
