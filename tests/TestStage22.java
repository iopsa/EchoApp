import echo.celestine.app.engine.CloneEngine;
import echo.celestine.app.engine.CloneOptions;

import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.zip.ZipFile;

/**
 * Stage 22 device feedback: icon edits did not change the clone and
 * the clone label carried a " #1" suffix. Fixture uses obfuscated
 * resource names (res/mipmap-anydpi-v26/a.xml, drawable/b.xml
 * foreground vector, drawable/c.xml monochrome vector,
 * mipmap-xxxhdpi-v4/d.png background) so name heuristics find
 * nothing; resolution must go manifest -> arsc -> paths.
 * args: obfuscatedIn outClone keystore
 */
public class TestStage22 {
    private static byte[] entry(File apk, String name) throws Exception {
        try (ZipFile zip = new ZipFile(apk)) {
            java.util.zip.ZipEntry e = zip.getEntry(name);
            if (e == null) return null;
            try (java.io.InputStream in = zip.getInputStream(e)) {
                return in.readAllBytes();
            }
        }
    }

    private static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("OK: " + m);
    }

    public static void main(String[] args) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[2])) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");

        File in = new File(args[0]);
        CloneEngine.Metadata m = CloneEngine.readMetadata(in);
        System.out.println("meta: adaptive=" + m.adaptiveIconCount
                + " png=" + m.iconEntryCount + " vector=" + m.vectorIconCount
                + " unprocessable=" + m.unprocessableIconCount);
        check(m.adaptiveIconCount >= 1, "obfuscated adaptive icon detected");
        check(m.iconEntryCount >= 1, "obfuscated background PNG counted");
        check(m.vectorIconCount >= 2,
                "foreground + monochrome vectors counted");

        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Testo"; // exactly as typed, no " #1"
        opts.iconTintRgb = 0x00FF00;
        File out = new File(args[1]);
        CloneOptions.Result r = CloneEngine.cloneApk(in, out,
                m.packageName, m.packageName + ".echo1", opts, key, cert);
        System.out.println("clone: replaced=" + r.iconEntriesReplaced
                + " vectorRecolored=" + r.vectorEntriesRecolored
                + " skipped=" + r.iconEntriesSkipped
                + " processed=" + r.iconProcessedNames
                + " warnings=" + r.warnings);
        check(r.iconProcessedNames.contains("res/drawable/b.xml"),
                "foreground vector processed via reference");
        check(r.iconProcessedNames.contains("res/drawable/c.xml"),
                "monochrome vector processed via reference");
        check(r.iconProcessedNames.contains("res/mipmap-xxxhdpi-v4/d.png"),
                "background PNG processed via reference");
        check(!Arrays.equals(entry(in, "res/drawable/b.xml"),
                entry(out, "res/drawable/b.xml")), "foreground bytes changed");
        check(!Arrays.equals(entry(in, "res/drawable/c.xml"),
                entry(out, "res/drawable/c.xml")), "monochrome bytes changed");
        check(!Arrays.equals(entry(in, "res/mipmap-xxxhdpi-v4/d.png"),
                entry(out, "res/mipmap-xxxhdpi-v4/d.png")),
                "background PNG bytes changed");
        check(r.log.toString().contains("Icon entries changed:"),
                "log lists changed icon entries");

        CloneEngine.Metadata cm = CloneEngine.readMetadata(out);
        check("Testo".equals(cm.label),
                "clone label is exactly the typed name, got: " + cm.label);
        check((m.packageName + ".echo1").equals(cm.packageName),
                "clone package keeps .echo1 suffix");
        System.out.println("TestStage22 PASSED");
    }
}
