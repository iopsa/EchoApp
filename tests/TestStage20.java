import echo.celestine.app.engine.CloneEngine;
import echo.celestine.app.engine.CloneLogic;
import echo.celestine.app.engine.CloneOptions;
import echo.celestine.app.engine.SigningKeyFile;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.Date;
import java.util.TimeZone;

/**
 * Stage 20: signing certificate validity until 2077.
 * Regression for the device bug where a +25-year certificate
 * (2051) was encoded as UTCTime "51" and read back EXPIRED 1951.
 * args: baseIn outClone
 */
public class TestStage20 {
    static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("OK: " + m);
    }

    public static void main(String[] args) throws Exception {
        SigningKeyFile.Holder holder = SigningKeyFile.generate();
        Date now = new Date();
        Date notBefore = holder.cert.getNotBefore();
        Date notAfter = holder.cert.getNotAfter();
        System.out.println("cert validity: " + notBefore + " .. " + notAfter);

        Calendar end = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        end.setTime(notAfter);
        check(end.get(Calendar.YEAR) == 2077,
                "notAfter year must be 2077, was " + end.get(Calendar.YEAR));
        check(end.get(Calendar.MONTH) == Calendar.DECEMBER
                        && end.get(Calendar.DAY_OF_MONTH) == 31,
                "notAfter must be 2077-12-31");
        check(notBefore.before(now) || notBefore.equals(now),
                "notBefore must not be in the future");
        check(now.before(notAfter), "cert must contain now");
        holder.cert.checkValidity(); // must not throw
        check(SigningKeyFile.isCurrentlyValid(holder.cert),
                "isCurrentlyValid must be true for fresh cert");
        check(SigningKeyFile.validityEnd().equals(notAfter),
                "validityEnd() must match generated cert notAfter");

        // Encoding: GeneralizedTime 4-digit year present in DER,
        // so no UTCTime 2-digit-year wrap to 1977/1951 can occur.
        String der = new String(holder.cert.getEncoded(),
                StandardCharsets.ISO_8859_1);
        check(der.contains("20771231235959Z"),
                "DER must contain GeneralizedTime 20771231235959Z");

        // PKCS12 round-trip keeps the 2077 validity.
        byte[] p12 = SigningKeyFile.toPkcs12(holder,
                "stage20-password".toCharArray());
        SigningKeyFile.Holder loaded = SigningKeyFile.fromPkcs12(p12,
                "stage20-password".toCharArray());
        Calendar loadedEnd = Calendar.getInstance(
                TimeZone.getTimeZone("UTC"));
        loadedEnd.setTime(loaded.cert.getNotAfter());
        check(loadedEnd.get(Calendar.YEAR) == 2077,
                "PKCS12 round-trip notAfter year must stay 2077");

        // Clone signed with the 2077 key (apksigner checked outside).
        File in = new File(args[0]);
        File out = new File(args[1]);
        CloneEngine.Metadata m = CloneEngine.readMetadata(in);
        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Source #1";
        CloneEngine.cloneApk(in, out, m.packageName,
                CloneLogic.echoPackage(m.packageName, 1), opts,
                loaded.key, loaded.cert);
        check(out.length() > 0, "2077-key clone empty");
        System.out.println("STAGE20 TEST OK");
    }
}
