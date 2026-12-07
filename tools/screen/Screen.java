import android.graphics.Bitmap;
import android.hardware.HardwareBuffer;
import android.os.SystemClock;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * Captures the default display as it is composited on screen (`ScreenCaptureInternal.captureDisplay`, the same
 * path as a screenshot: SurfaceFlinger's captureDisplay), not through a mirroring virtual display like `screenrecord` and
 * tools/mirror: the genie's layer mapping can differ there. Usage (root, app_process):
 *   Screen <outDir> <milliseconds> <scaleDivisor>
 * Captures back to back and writes JPEGs named by the capture's uptime ms (taken just before it).
 */
public class Screen {
    public static void main(String[] args) throws Exception {
        String out = args[0];
        long ms = Long.parseLong(args[1]);
        int div = Integer.parseInt(args[2]);
        // The display's token, as scrcpy gets it: DisplayControl lives in services.jar and needs
        // libandroid_servers (ScreenCapture.capture needs an app's WindowManagerGlobal).
        ClassLoader services = new dalvik.system.PathClassLoader("/system/framework/services.jar:/system/framework/nt-services.jar", ClassLoader.getSystemClassLoader());
        Class<?> control = services.loadClass("com.android.server.display.DisplayControl");
        Method load = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
        load.setAccessible(true);
        load.invoke(Runtime.getRuntime(), control, "android_servers");
        long[] ids = (long[]) control.getMethod("getPhysicalDisplayIds").invoke(null);
        android.os.IBinder token = (android.os.IBinder) control.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
        Class<?> internal = Class.forName("android.window.ScreenCaptureInternal");
        Class<?> argsB = Class.forName("android.window.ScreenCaptureInternal$DisplayCaptureArgs$Builder");
        Class<?> baseB = Class.forName("android.window.ScreenCaptureInternal$CaptureArgs$Builder");
        Object builder = argsB.getConstructor(android.os.IBinder.class).newInstance(token);
        // setFrameScale is ignored for display captures here; the size is honored.
        argsB.getMethod("setSize", int.class, int.class).invoke(builder, 1260 / div, 2800 / div);
        Object captureArgs = argsB.getMethod("build").invoke(builder);
        Method capture = internal.getMethod("captureDisplay", Class.forName("android.window.ScreenCaptureInternal$DisplayCaptureArgs"));
        Method buffer = Class.forName("android.window.ScreenCaptureInternal$ScreenshotHardwareBuffer").getMethod("getHardwareBuffer");
        final ArrayBlockingQueue<Object[]> queue = new ArrayBlockingQueue<>(64);
        Thread writer = new Thread(() -> {
            try {
                while (true) {
                    Object[] item = queue.take();
                    if (item.length == 0) return;
                    Bitmap b = (Bitmap) item[1];
                    try (FileOutputStream f = new FileOutputStream(out + "/" + item[0] + ".jpg")) {
                        b.compress(Bitmap.CompressFormat.JPEG, 85, f);
                    }
                    b.recycle();
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        writer.start();
        long end = SystemClock.uptimeMillis() + ms;
        int n = 0;
        while (SystemClock.uptimeMillis() < end) {
            long t = SystemClock.uptimeMillis();
            Object r = capture.invoke(null, captureArgs);
            if (r == null) continue;
            HardwareBuffer hb = (HardwareBuffer) buffer.invoke(r);
            Bitmap hw = Bitmap.wrapHardwareBuffer(hb, null);
            Bitmap sw = hw.copy(Bitmap.Config.ARGB_8888, false);
            hw.recycle();
            hb.close();
            queue.put(new Object[]{t, sw});
            n++;
        }
        queue.put(new Object[0]);
        writer.join();
        System.out.println("frames " + n + " in " + ms + "ms");
        System.exit(0);
    }
}
