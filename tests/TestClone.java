import echo.celestine.app.engine.CloneEngine;

import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;

public class TestClone {
    public static void main(String[] args) throws Exception {
        File input = new File(args[0]);
        File output = new File(args[1]);
        CloneEngine.Metadata m = CloneEngine.readMetadata(input);
        System.out.println("metadata: pkg=" + m.packageName + " vc=" + m.versionCode
                + " vn=" + m.versionName + " label=" + m.label);

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[2])) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");

        String newPkg = m.packageName + ".clone1";
        CloneEngine.cloneApk(input, output, m.packageName, newPkg, "Source #1", key, cert);
        CloneEngine.Metadata m2 = CloneEngine.readMetadata(output);
        System.out.println("cloned:   pkg=" + m2.packageName + " vc=" + m2.versionCode
                + " vn=" + m2.versionName + " label=" + m2.label);
        if (!newPkg.equals(m2.packageName)) throw new AssertionError("package mismatch");
        if (!"Source #1".equals(m2.label)) throw new AssertionError("label mismatch");
        System.out.println("TEST OK");
    }
}
