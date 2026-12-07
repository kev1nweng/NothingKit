import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Surface;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

/**
 * Captures the default display the way the system screen recorder sees it: a mirroring virtual
 * display (WindowManager's ContentRecorder, `SurfaceControl.mirrorSurface` of the display), not
 * `screenrecord`'s layer stack. Usage (root, app_process):
 *   Mirror <outDir> <seconds> <scaleDivisor>
 * Writes JPEGs named by uptime ms.
 */
public class Mirror {
    public static void main(String[] args) throws Exception {
        String out = args[0];
        long seconds = Long.parseLong(args[1]);
        int div = Integer.parseInt(args[2]);
        int w = 1260 / div, h = 2800 / div;
        HandlerThread thread = new HandlerThread("mirror");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        ImageReader reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4);
        final int[] count = {0};
        reader.setOnImageAvailableListener(r -> {
            Image img = r.acquireLatestImage();
            if (img == null) return;
            try {
                Image.Plane p = img.getPlanes()[0];
                ByteBuffer buf = p.getBuffer();
                int stride = p.getRowStride() / p.getPixelStride();
                Bitmap b = Bitmap.createBitmap(stride, h, Bitmap.Config.ARGB_8888);
                b.copyPixelsFromBuffer(buf);
                long t = SystemClock.uptimeMillis();
                try (FileOutputStream f = new FileOutputStream(out + "/" + t + ".jpg")) {
                    Bitmap.createBitmap(b, 0, 0, w, h).compress(Bitmap.CompressFormat.JPEG, 80, f);
                }
                count[0]++;
            } catch (Exception e) {
                e.printStackTrace();
            } finally {
                img.close();
            }
        }, handler);
        Surface surface = reader.getSurface();
        Class<?> dm = Class.forName("android.hardware.display.DisplayManager");
        Method create = dm.getMethod("createVirtualDisplay", String.class, int.class, int.class, int.class, Surface.class);
        Object vd = create.invoke(null, "nk-mirror", w, h, 0, surface);
        System.out.println("mirroring " + w + "x" + h);
        Thread.sleep(seconds * 1000);
        vd.getClass().getMethod("release").invoke(vd);
        System.out.println("frames " + count[0]);
        System.exit(0);
    }
}
