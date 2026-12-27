package echo.celestine.app.engine;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Loop iteration 2 regression tests: SDK override sanity against the
 * ORIGINAL other bound (fixture manifest: minSdk 24, targetSdk 35).
 * A single override past the original bound, or an out-of-range
 * override (reachable via imported records), must be skipped with a
 * warning instead of shipping an uninstallable clone.
 * args: sampleIn
 */
public class TestLoop2 {
    private static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("OK: " + m);
    }

    private static Axml.Metadata patched(byte[] manifest, int min, int target,
                                         List<String> warnings)
            throws Exception {
        CloneOptions opts = new CloneOptions();
        opts.minSdkOverride = min;
        opts.targetSdkOverride = target;
        byte[] out = Axml.parse(manifest).patch(
                "com.example.source", "com.example.source.echo1",
                opts, null, warnings);
        return Axml.parse(out).metadata();
    }

    public static void main(String[] args) throws Exception {
        byte[] manifest;
        try (ZipFile zip = new ZipFile(new File(args[0]))) {
            ZipEntry e = zip.getEntry("AndroidManifest.xml");
            try (java.io.InputStream in = zip.getInputStream(e)) {
                manifest = in.readAllBytes();
            }
        }
        Axml.Metadata orig = Axml.parse(manifest).metadata();
        check(orig.minSdkVersion == 24 && orig.targetSdkVersion == 35,
                "fixture SDK bounds 24/35");

        List<String> w = new ArrayList<>();
        Axml.Metadata m = patched(manifest, 40, -1, w);
        check(m.minSdkVersion == 24 && m.targetSdkVersion == 35
                        && w.stream().anyMatch(s -> s.contains("SDK overrides were skipped")),
                "min override past original target skipped + warned");

        w.clear();
        m = patched(manifest, -1, 20, w);
        check(m.minSdkVersion == 24 && m.targetSdkVersion == 35
                        && w.stream().anyMatch(s -> s.contains("SDK overrides were skipped")),
                "target override below original min skipped + warned");

        w.clear();
        m = patched(manifest, 0, -1, w);
        check(m.minSdkVersion == 24
                        && w.stream().anyMatch(s -> s.contains("out of range")),
                "min override 0 out of range, skipped + warned");

        w.clear();
        m = patched(manifest, -1, 999, w);
        check(m.targetSdkVersion == 35
                        && w.stream().anyMatch(s -> s.contains("out of range")),
                "target override 999 out of range, skipped + warned");

        w.clear();
        m = patched(manifest, 26, -1, w);
        check(m.minSdkVersion == 26 && m.targetSdkVersion == 35,
                "valid single min override still applies");

        w.clear();
        m = patched(manifest, 26, 34, w);
        check(m.minSdkVersion == 26 && m.targetSdkVersion == 34,
                "valid pair override still applies");

        System.out.println("LOOP2 TESTS PASSED");
    }
}
