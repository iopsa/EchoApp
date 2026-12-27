import echo.celestine.app.engine.CloneEngine;
import echo.celestine.app.engine.CloneLogic;
import echo.celestine.app.engine.CloneOptions;
import echo.celestine.app.engine.SigningKeyFile;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.zip.ZipFile;

public class TestStage13 {
    private static byte[] entry(File apk, String name) throws Exception {
        try (ZipFile zip = new ZipFile(apk)) {
            java.util.zip.ZipEntry e = zip.getEntry(name);
            if (e == null) return null;
            try (java.io.InputStream in = zip.getInputStream(e)) {
                return in.readAllBytes();
            }
        }
    }

    private static boolean contains(byte[] data, String needle) {
        return data != null && new String(data, StandardCharsets.ISO_8859_1).contains(needle)
                || data != null && new String(data, StandardCharsets.UTF_16LE).contains(needle);
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        // args: sampleIn sampleOut keystore
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[2])) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");

        File in = new File(args[0]);
        CloneEngine.Metadata m = CloneEngine.readMetadata(in);
        System.out.println("meta colors=" + m.colors.size() + " strings=" + m.strings.size());
        for (String[] c : m.colors) System.out.println(" color " + c[0] + "=" + c[1]);
        for (String[] s : m.strings) System.out.println(" string " + s[0] + "=" + s[1]);
        check(m.colors.stream().anyMatch(c -> c[0].equals("brand_primary")
                && c[1].equalsIgnoreCase("#FF2563EB")), "brand_primary not discovered");
        check(m.strings.stream().anyMatch(s -> s[0].equals("welcome")
                && s[1].equals("Welcome to Source")), "welcome not discovered");

        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Source #1";
        opts.preset = "privacy";
        opts.colorEdits.put("brand_primary", 0xFFE02020);
        opts.colorEdits.put("missing_color", 0xFF000000);
        opts.stringEdits.put("welcome", "Welcome to Echo");
        opts.stringEdits.put("missing_string", "nope");
        File out = new File(args[1]);
        CloneOptions.Result r = CloneEngine.cloneApk(in, out, m.packageName,
                CloneLogic.echoPackage(m.packageName, 1), opts, key, cert);
        System.out.println("result refs=" + r.referenceRewrites
                + " xmlFiles=" + r.xmlFilesRewritten
                + " colors=" + r.colorEditsApplied
                + " strings=" + r.stringEditsApplied
                + " warnings=" + r.warnings);
        for (String line : r.log) System.out.println(" log: " + line);
        check(r.referenceRewrites >= 8, "too few reference rewrites: " + r.referenceRewrites);
        check(r.xmlFilesRewritten >= 3, "xml resources not rewritten: " + r.xmlFilesRewritten);
        check(r.colorEditsApplied == 1, "color edit not applied");
        check(r.stringEditsApplied == 1, "string edit not applied");
        check(r.warnings.stream().anyMatch(w -> w.contains("missing_color")), "missing color warning");
        check(r.warnings.stream().anyMatch(w -> w.contains("missing_string")), "missing string warning");
        check(!r.log.isEmpty(), "diagnostics log empty");

        CloneEngine.Metadata m2 = CloneEngine.readMetadata(out);
        check("com.example.source.echo1".equals(m2.packageName), "clone package wrong");
        check(m2.colors.stream().anyMatch(c -> c[0].equals("brand_primary")
                && c[1].equalsIgnoreCase("#FFE02020")), "brand_primary not recolored in clone");
        check(m2.strings.stream().anyMatch(s -> s[0].equals("welcome")
                && s[1].equals("Welcome to Echo")), "welcome not edited in clone");
        check(m2.strings.stream().anyMatch(s -> s[0].equals("authority")
                && s[1].equals("com.example.source.echo1.fileprovider")),
                "authority string not rewritten");
        check(m2.strings.stream().anyMatch(s -> s[0].equals("provider_uri")
                && s[1].equals("content://com.example.source.echo1.fileprovider/root")),
                "provider_uri not rewritten");
        check(m2.strings.stream().anyMatch(s -> s[0].equals("slash_ref")
                && s[1].equals("com/example/source/echo1/fileprovider")),
                "slash_ref not rewritten");
        check(m2.strings.stream().anyMatch(s -> s[0].equals("class_ref")
                && s[1].equals("com.example.source.MainActivity")),
                "class_ref must stay original (dex class unchanged)");

        byte[] manifest = entry(out, "AndroidManifest.xml");
        check(contains(manifest, "com.example.source.echo1.fileprovider"),
                "manifest authority not rewritten");
        check(contains(manifest, "com.example.source.echo1.documents"),
                "manifest second authority not rewritten");
        check(contains(manifest, "com.example.source.SecondActivity"),
                "fully-qualified activity class must stay original");
        check(!contains(manifest, "com.example.source.echo1.SecondActivity"),
                "activity class was wrongly rewritten");
        for (String xml : new String[]{"res/xml/file_paths.xml", "res/xml/backup_rules.xml",
                "res/xml/network_security_config.xml"}) {
            byte[] data = entry(out, xml);
            check(data != null, xml + " missing");
            check(contains(data, "com.example.source.echo1"), xml + " not rewritten");
        }

        // --- Exportable signing key round-trip ---
        SigningKeyFile.Holder holder = SigningKeyFile.generate();
        holder.cert.verify(holder.cert.getPublicKey());
        byte[] p12 = SigningKeyFile.toPkcs12(holder, "secret123".toCharArray());
        SigningKeyFile.Holder loaded = SigningKeyFile.fromPkcs12(p12, "secret123".toCharArray());
        check(SigningKeyFile.fingerprint(holder.cert)
                .equals(SigningKeyFile.fingerprint(loaded.cert)), "key fingerprint mismatch");
        boolean wrongFailed = false;
        try {
            SigningKeyFile.fromPkcs12(p12, "wrongpass".toCharArray());
        } catch (Exception e) {
            wrongFailed = true;
        }
        check(wrongFailed, "wrong password must fail");
        // Clone signed with the generated software key.
        File out2 = new File(out.getParentFile(), "sample-stage13-swkey.apk");
        CloneOptions opts2 = new CloneOptions();
        opts2.newLabel = "Source #1";
        CloneEngine.cloneApk(in, out2, m.packageName,
                CloneLogic.echoPackage(m.packageName, 1), opts2, loaded.key, loaded.cert);
        check(out2.length() > 0, "software-key clone empty");
        System.out.println("software key fingerprint " + SigningKeyFile.fingerprint(loaded.cert));

        System.out.println("STAGE13 TEST OK");
    }
}
