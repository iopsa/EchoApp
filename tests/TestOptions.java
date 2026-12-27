import echo.celestine.app.engine.CloneEngine;
import echo.celestine.app.engine.CloneOptions;

import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;

public class TestOptions {
    public static void main(String[] args) throws Exception {
        File input = new File(args[0]);
        File output = new File(args[1]);
        CloneEngine.Metadata m = CloneEngine.readMetadata(input);
        System.out.println("source: pkg=" + m.packageName + " perms=" + m.permissions
                + " iconEntries=" + m.iconEntryCount + " unprocessable=" + m.unprocessableIconCount);
        if (m.iconEntryCount < 6) throw new AssertionError("fixture icon entries missing");
        if (!m.permissions.contains("android.permission.CAMERA")) throw new AssertionError("perms missing");

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[2])) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");

        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Source #3";
        opts.versionName = "9.9.9";
        opts.versionCode = 99;
        opts.orientation = 1; // portrait
        opts.removePermissions.add("android.permission.CAMERA");
        opts.removePermissions.add("android.permission.RECORD_AUDIO");
        opts.debuggable = Boolean.TRUE;
        opts.iconTintRgb = 0xff2020;
        opts.iconRotateDegrees = 90;
        opts.iconBadgeNumber = 3;

        CloneOptions.Result r = CloneEngine.cloneApk(input, output, m.packageName,
                m.packageName + ".clone3", opts, key, cert);
        System.out.println("result: iconsReplaced=" + r.iconEntriesReplaced
                + " skipped=" + r.iconEntriesSkipped + " warnings=" + r.warnings);
        if (r.iconEntriesReplaced < 6) throw new AssertionError("icons not replaced");

        CloneEngine.Metadata m2 = CloneEngine.readMetadata(output);
        System.out.println("cloned: pkg=" + m2.packageName + " vc=" + m2.versionCode
                + " vn=" + m2.versionName + " label=" + m2.label + " perms=" + m2.permissions);
        if (m2.versionCode != 99) throw new AssertionError("versionCode override failed");
        if (!"9.9.9".equals(m2.versionName)) throw new AssertionError("versionName override failed");
        if (!"Source #3".equals(m2.label)) throw new AssertionError("label failed");
        if (m2.permissions.contains("android.permission.CAMERA")) throw new AssertionError("CAMERA not removed");
        if (m2.permissions.contains("android.permission.RECORD_AUDIO")) throw new AssertionError("RECORD_AUDIO not removed");
        if (!m2.permissions.contains("android.permission.INTERNET")) throw new AssertionError("INTERNET lost");

        // Second run: replacement icon + grayscale + flip + hide from launcher.
        File output2 = new File(args[3]);
        CloneOptions opts2 = new CloneOptions();
        opts2.newLabel = "Source #4";
        opts2.hideFromLauncher = true;
        opts2.iconGrayscale = true;
        opts2.iconFlipHorizontal = true;
        opts2.replacementIconPng = CloneEngine.readLargestIconPng(input);
        CloneOptions.Result r2 = CloneEngine.cloneApk(input, output2, m.packageName,
                m.packageName + ".clone4", opts2, key, cert);
        System.out.println("result2: iconsReplaced=" + r2.iconEntriesReplaced + " warnings=" + r2.warnings);
        if (r2.iconEntriesReplaced < 6) throw new AssertionError("replacement icons not applied");
        System.out.println("OPTIONS TEST OK");
    }
}
