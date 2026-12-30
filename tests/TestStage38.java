import echo.celestine.app.engine.SigningKeyFile;
import java.text.SimpleDateFormat;
import java.util.TimeZone;

/** Stage 38 (0.27.14): device-key certificate capped at 2049 so
 *  AndroidKeyStore can encode it (user decision 2026-12-30);
 *  software key stays 2077. */
public class TestStage38 {
    static int n = 0;
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        n++; System.out.println("OK: " + msg);
    }
    static String iso(java.util.Date d) {
        SimpleDateFormat f =
                new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'");
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(d);
    }

    public static void main(String[] args) {
        check("2049-12-31T23:59:59Z".equals(
                iso(SigningKeyFile.deviceValidityEnd())),
                "device key notAfter is 2049-12-31T23:59:59Z");
        check("2077-12-31T23:59:59Z".equals(
                iso(SigningKeyFile.validityEnd())),
                "software key notAfter stays 2077-12-31T23:59:59Z");
        check(SigningKeyFile.deviceValidityEnd()
                .before(SigningKeyFile.validityEnd()),
                "device end is before software end");
        check(SigningKeyFile.validityStart()
                .before(SigningKeyFile.deviceValidityEnd()),
                "validity start is before device end");
        check(SigningKeyFile.deviceValidityEnd()
                .after(new java.util.Date()),
                "device end is in the future");
        System.out.println("OK: stage38 checks=" + n);
    }
}
