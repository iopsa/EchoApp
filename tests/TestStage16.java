import echo.celestine.app.engine.CloneBundle;
import echo.celestine.app.engine.CloneEngine;
import echo.celestine.app.engine.CloneOptions;

import java.io.File;
import java.io.FileInputStream;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;

/** Stage 16 audit regression tests. args: baseIn splitIn keystore workDir */
public class TestStage16 {
    static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("OK: " + m);
    }
    interface Throwing { void run() throws Exception; }
    static void expectFail(Throwing t, String m) throws Exception {
        try { t.run(); } catch (Exception e) {
            System.out.println("OK: " + m + " (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")");
            return;
        }
        throw new AssertionError("expected failure: " + m);
    }

    public static void main(String[] args) throws Exception {
        File base = new File(args[0]), split = new File(args[1]);
        File work = new File(args[3]); work.mkdirs();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[2])) { ks.load(in, "testpass".toCharArray()); }
        PrivateKey key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");
        CloneEngine.Metadata m = CloneEngine.readMetadata(base);
        CloneOptions opts = new CloneOptions();

        expectFail(() -> CloneEngine.cloneApk(base, base, m.packageName,
                m.packageName + ".echo1", opts, key, cert), "input=output rejected");
        expectFail(() -> CloneEngine.cloneApk(base, new File(work, "x.apk"), "com.wrong.pkg",
                m.packageName + ".echo1", opts, key, cert), "oldPkg mismatch rejected");
        expectFail(() -> CloneEngine.cloneApk(base, new File(work, "x.apk"), m.packageName,
                "../../evil", opts, key, cert), "invalid newPkg rejected");
        check(!new File(work, "x.apk").exists(), "no partial output after failures");

        File malformed = new File(work, "bad.apk");
        Files.write(malformed.toPath(), new byte[]{0x50,0x4b,3,4,1,2,3});
        expectFail(() -> CloneEngine.readMetadata(malformed), "malformed APK clean failure");

        // Merge with stable resource ids succeeds and keeps split parts.
        File merged = new File(work, "merged.apk");
        CloneOptions mo = new CloneOptions(); mo.mergeSplits = true;
        File signedBase = new File(work, "signed-base.apk");
        File signedSplit = new File(work, "signed-split.apk");
        CloneEngine.signApkCopy(base, signedBase, key, cert);
        CloneEngine.signApkCopy(split, signedSplit, key, cert);
        CloneOptions.Result r = CloneEngine.mergeCloneApks(List.of(signedBase, signedSplit), merged,
                m.packageName, m.packageName + ".echo1", mo, key, cert);
        check(r.mergedParts == 2 && merged.length() > 0, "merge base+split succeeds");
        check("com.example.source.echo1".equals(CloneEngine.readMetadata(merged).packageName),
                "merged package renamed");

        // Duplicate input part must fail merge safely (fallback is bridge-side).
        expectFail(() -> CloneEngine.mergeCloneApks(List.of(base, base),
                new File(work, "dup.apk"), m.packageName, m.packageName + ".echo2",
                mo, key, cert), "duplicate merge part rejected");


        // Bundle round-trip + re-import refusal to overwrite.
        File bundle = new File(work, "bundle.zip");
        CloneBundle.write(bundle, "{\"records\":[]}",
                Map.of("com.example.source.echo1", List.of(merged)));
        File dest = new File(work, "import1");
        CloneBundle.Imported imp = CloneBundle.read(bundle, dest);
        check(imp.apkPaths.values().stream().mapToInt(List::size).sum() == 1,
                "bundle round-trip one APK");
        expectFail(() -> CloneBundle.read(bundle, dest),
                "bundle re-import refuses overwrite");

        // versionCodeLong present and consistent.
        check(m.versionCodeLong >= m.versionCode, "versionCodeLong exposed");
        System.out.println("TestStage16 PASSED");
    }
}
