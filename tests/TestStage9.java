import echo.celestine.app.engine.CloneEngine;
import echo.celestine.app.engine.CloneLogic;
import echo.celestine.app.engine.CloneOptions;

import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipFile;

public class TestStage9 {
    private static Set<String> libEntries(File apk) throws Exception {
        Set<String> libs = new HashSet<>();
        try (ZipFile zip = new ZipFile(apk)) {
            zip.stream().forEach(e -> {
                if (CloneLogic.isNativeLibEntry(e.getName())) libs.add(e.getName());
            });
        }
        return libs;
    }

    public static void main(String[] args) throws Exception {
        // --- Echo naming + auto-number ---
        if (!"com.example.app.echo1".equals(CloneLogic.echoPackage("com.example.app", 1)))
            throw new AssertionError("echoPackage failed");
        if (CloneLogic.nextFreeNumber("com.example.app", Arrays.asList()) != 1)
            throw new AssertionError("nextFreeNumber empty failed");
        if (CloneLogic.nextFreeNumber("com.example.app",
                Arrays.asList("com.example.app.echo1", "com.other.echo1")) != 2)
            throw new AssertionError("nextFreeNumber echo1 taken failed");
        if (CloneLogic.nextFreeNumber("com.example.app",
                Arrays.asList("com.example.app.echo1", "com.example.app.echo2",
                        "com.example.app.echo4")) != 3)
            throw new AssertionError("nextFreeNumber gap failed");
        System.out.println("echo naming + auto-number OK");

        // --- Update detection ---
        if (!CloneLogic.isUpdateAvailable(100, 101)) throw new AssertionError("update avail");
        if (CloneLogic.isUpdateAvailable(100, 100)) throw new AssertionError("same version");
        if (CloneLogic.isUpdateAvailable(100, 99)) throw new AssertionError("older installed");
        if (CloneLogic.isUpdateAvailable(0, 101)) throw new AssertionError("unknown source");
        if (CloneLogic.isUpdateAvailable(-1, 101)) throw new AssertionError("missing source");
        System.out.println("update detection OK");

        // --- Native-lib mode logic ---
        if (!CloneLogic.keepEntry("essential", "lib/arm64-v8a/libx.so")) throw new AssertionError("essential arm64");
        if (CloneLogic.keepEntry("essential", "lib/armeabi-v7a/libx.so")) throw new AssertionError("essential armv7");
        if (CloneLogic.keepEntry("essential", "lib/x86_64/libx.so")) throw new AssertionError("essential x86");
        if (!CloneLogic.keepEntry("full", "lib/x86_64/libx.so")) throw new AssertionError("full x86");
        if (CloneLogic.keepEntry("disable", "lib/arm64-v8a/libx.so")) throw new AssertionError("disable arm64");
        if (!CloneLogic.keepEntry("disable", "classes.dex")) throw new AssertionError("disable keeps dex");
        if (!CloneLogic.keepEntry(null, "lib/arm64-v8a/libx.so")) throw new AssertionError("default essential");
        System.out.println("native-lib mode logic OK");

        File input = new File(args[0]);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[2])) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");
        CloneEngine.Metadata m = CloneEngine.readMetadata(input);
        if (libEntries(input).size() != 3) throw new AssertionError("fixture libs missing");

        // Essential (default) + arbitrary 37-degree rotation.
        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Source #1";
        opts.iconRotateDegrees = 37;
        File outEssential = new File(args[1]);
        CloneOptions.Result r = CloneEngine.cloneApk(input, outEssential, m.packageName,
                CloneLogic.echoPackage(m.packageName, 1), opts, key, cert);
        Set<String> libs = libEntries(outEssential);
        System.out.println("essential: libs=" + libs + " kept=" + r.nativeLibsKept
                + " removed=" + r.nativeLibsRemoved + " icons=" + r.iconEntriesReplaced);
        if (!libs.equals(new HashSet<>(Arrays.asList("lib/arm64-v8a/libsample.so"))))
            throw new AssertionError("essential lib filtering failed");
        if (r.nativeLibsKept != 1 || r.nativeLibsRemoved != 2)
            throw new AssertionError("essential counts failed");
        if (r.iconEntriesReplaced < 6) throw new AssertionError("37-degree rotation icons failed");
        CloneEngine.Metadata m2 = CloneEngine.readMetadata(outEssential);
        if (!"com.example.source.echo1".equals(m2.packageName))
            throw new AssertionError("echo package in clone failed: " + m2.packageName);
        // Rotated icon must differ from the original bytes.
        byte[] origIcon = CloneEngine.readLargestIconPng(input);
        byte[] rotIcon = CloneEngine.readLargestIconPng(outEssential);
        if (Arrays.equals(origIcon, rotIcon)) throw new AssertionError("rotation had no effect");

        // Full: keep every ABI.
        CloneOptions full = new CloneOptions();
        full.newLabel = "Source #2";
        full.nativeHooksMode = "full";
        File outFull = new File(args[3]);
        CloneOptions.Result rf = CloneEngine.cloneApk(input, outFull, m.packageName,
                CloneLogic.echoPackage(m.packageName, 2), full, key, cert);
        if (libEntries(outFull).size() != 3 || rf.nativeLibsRemoved != 0)
            throw new AssertionError("full mode failed");
        System.out.println("full: libs=" + libEntries(outFull));

        // Disable: strip all native libs, with warning.
        CloneOptions dis = new CloneOptions();
        dis.newLabel = "Source #3";
        dis.nativeHooksMode = "disable";
        File outDisable = new File(args[4]);
        CloneOptions.Result rd = CloneEngine.cloneApk(input, outDisable, m.packageName,
                CloneLogic.echoPackage(m.packageName, 3), dis, key, cert);
        if (!libEntries(outDisable).isEmpty() || rd.nativeLibsRemoved != 3)
            throw new AssertionError("disable mode failed");
        if (rd.warnings.isEmpty()) throw new AssertionError("disable warning missing");
        System.out.println("disable: libs=" + libEntries(outDisable) + " warnings=" + rd.warnings);

        System.out.println("STAGE9 TEST OK");
    }
}
