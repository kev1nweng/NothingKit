import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/** Compiles each SkSL file with the platform's Skia (android.graphics.RuntimeShader) and reports errors. */
public class Check {
    public static void main(String[] args) throws Exception {
        int failed = 0;
        for (String path : args) {
            String src = new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
            try {
                new android.graphics.RuntimeShader(src);
                System.out.println("ok      " + path);
            } catch (Throwable t) {
                failed++;
                System.out.println("FAILED  " + path + "\n" + t.getMessage());
            }
        }
        System.exit(failed == 0 ? 0 : 1);
    }
}
