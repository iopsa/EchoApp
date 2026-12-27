import echo.celestine.app.engine.CloneEngine;
import echo.celestine.app.engine.CloneOptions;
import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;

public class TestStage8 {
    public static void main(String[] args) throws Exception {
        File input = new File(args[0]), output = new File(args[1]);
        CloneEngine.Metadata m = CloneEngine.readMetadata(input);
        System.out.println("components:");
        boolean boot = false, launcher = false, service = false;
        for (String[] c : m.components) {
            System.out.println("  " + c[0] + " " + c[1] + " boot=" + c[2] + " launcher=" + c[3]);
            if ("receiver".equals(c[0]) && "1".equals(c[2])) boot = true;
            if ("activity".equals(c[0]) && "1".equals(c[3])) launcher = true;
            if ("service".equals(c[0])) service = true;
        }
        if (!boot || !launcher || !service) throw new AssertionError("component metadata incomplete");

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[2])) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");

        CloneOptions o = new CloneOptions();
        o.newLabel = "Source #8";
        o.allowBackup = Boolean.FALSE;
        o.largeHeap = Boolean.TRUE;
        o.usesCleartextTraffic = Boolean.TRUE;
        o.supportsRtl = Boolean.TRUE;
        o.hardwareAccelerated = Boolean.FALSE;
        o.extractNativeLibs = Boolean.FALSE;
        o.resizeableActivity = Boolean.FALSE;
        o.excludeFromRecents = Boolean.TRUE;
        o.disableComponents.add("service:.SyncService");
        o.disableComponents.add("activity:.SecondActivity");
        o.disableBootReceivers = true;
        CloneEngine.cloneApk(input, output, m.packageName, m.packageName + ".clone8", o, key, cert);
        System.out.println("stage8 clone written: " + output);
    }
}
