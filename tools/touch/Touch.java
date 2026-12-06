import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Replays touches with frame-level timing by writing the touchscreen's input device directly
 * (`adb shell input` takes hundreds of milliseconds to start, unevenly). Runs as root through
 * app_process; see run.sh. Reads a script from stdin, one command per line:
 *
 *   focus <text>               abort unless the focused window's name contains the text
 *   tap <x> <y>
 *   swipe <x1> <y1> <x2> <y2> <ms> [hold ms]   straight line, a sample every 8 ms
 *   down <x> <y> | move <x> <y> <ms> | up      for other paths
 *   sleep <ms>
 *   log <text>                 a logcat line (tag NKTouch) to line up with traces
 */
public class Touch {
    private static final int EV_SYN = 0, EV_KEY = 1, EV_ABS = 3;
    private static final int BTN_TOUCH = 0x14a;
    private static final int SLOT = 0x2f, MAJOR = 0x30, X = 0x35, Y = 0x36, TRACKING = 0x39;
    private static final long STEP_NANOS = 8_000_000L;

    private static FileOutputStream out;
    private static final ByteBuffer buffer = ByteBuffer.allocate(24 * 8).order(ByteOrder.LITTLE_ENDIAN);
    private static int id = 100;
    private static float atX, atY;

    private static void put(int type, int code, int value) {
        long now = System.currentTimeMillis();
        buffer.putLong(now / 1000).putLong(now % 1000 * 1000).putShort((short) type).putShort((short) code).putInt(value);
    }

    private static void flush() throws Exception {
        put(EV_SYN, 0, 0);
        out.write(buffer.array(), 0, buffer.position());
        buffer.clear();
    }

    private static void down(float x, float y) throws Exception {
        put(EV_ABS, SLOT, 0);
        put(EV_ABS, TRACKING, id++);
        put(EV_ABS, X, Math.round(x));
        put(EV_ABS, Y, Math.round(y));
        put(EV_ABS, MAJOR, 8);
        put(EV_KEY, BTN_TOUCH, 1);
        flush();
        atX = x;
        atY = y;
    }

    private static void moveTo(float x, float y) throws Exception {
        put(EV_ABS, X, Math.round(x));
        put(EV_ABS, Y, Math.round(y));
        flush();
        atX = x;
        atY = y;
    }

    private static void up() throws Exception {
        put(EV_ABS, TRACKING, -1);
        put(EV_KEY, BTN_TOUCH, 0);
        flush();
    }

    private static void sleepUntil(long nanos) {
        long left;
        while ((left = nanos - System.nanoTime()) > 0) {
            if (left > 2_000_000L) {
                try { Thread.sleep((left - 1_000_000L) / 1_000_000L); } catch (InterruptedException ignored) { }
            }
        }
    }

    private static void move(float x, float y, long ms) throws Exception {
        float x0 = atX, y0 = atY;
        long start = System.nanoTime(), total = ms * 1_000_000L;
        for (long t = STEP_NANOS; t < total; t += STEP_NANOS) {
            sleepUntil(start + t);
            float f = (float) t / total;
            moveTo(x0 + (x - x0) * f, y0 + (y - y0) * f);
        }
        sleepUntil(start + total);
        moveTo(x, y);
    }

    private static String shell(String command) throws Exception {
        Process p = new ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start();
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
        StringBuilder s = new StringBuilder();
        for (String line; (line = r.readLine()) != null; ) s.append(line).append('\n');
        p.waitFor();
        return s.toString();
    }

    public static void main(String[] args) throws Exception {
        out = new FileOutputStream(args[0]);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        for (String line; (line = in.readLine()) != null; ) {
            String[] a = line.trim().split("\\s+");
            if (a[0].isEmpty() || a[0].startsWith("#")) continue;
            switch (a[0]) {
                case "focus": {
                    String focus = shell("dumpsys window | grep mCurrentFocus");
                    if (!focus.contains(a[1])) {
                        System.out.println("ABORT: wanted " + a[1] + ", focus is " + focus.trim());
                        System.exit(1);
                    }
                    break;
                }
                case "tap":
                    down(Float.parseFloat(a[1]), Float.parseFloat(a[2]));
                    sleepUntil(System.nanoTime() + 30_000_000L);
                    up();
                    break;
                case "swipe":
                    down(Float.parseFloat(a[1]), Float.parseFloat(a[2]));
                    move(Float.parseFloat(a[3]), Float.parseFloat(a[4]), Long.parseLong(a[5]));
                    if (a.length > 6) sleepUntil(System.nanoTime() + Long.parseLong(a[6]) * 1_000_000L);
                    up();
                    break;
                case "down": down(Float.parseFloat(a[1]), Float.parseFloat(a[2])); break;
                case "move": move(Float.parseFloat(a[1]), Float.parseFloat(a[2]), Long.parseLong(a[3])); break;
                case "up": up(); break;
                case "sleep": sleepUntil(System.nanoTime() + Long.parseLong(a[1]) * 1_000_000L); break;
                case "log": shell("log -t NKTouch '" + line.substring(4).replace("'", "") + "'"); break;
                default: System.out.println("unknown: " + line); System.exit(2);
            }
        }
        System.out.println("done");
    }
}
