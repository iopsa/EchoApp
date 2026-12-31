package echo.celestine.app.engine;

import java.io.File;
import java.util.Calendar;
import java.util.TimeZone;

/**
 * 0.27.19 shared EchoApp signing key: one fixed embedded keypair
 * (CN=EchoApp, valid to 2077) signs every clone on every install,
 * like App Cloner's shared key, so clones update after reinstall
 * with no backup. The fingerprint below is pinned: if it ever
 * changes, every existing shared-key clone stops updating.
 * args: sampleApk outDir
 */
public class TestStage41 {
    private static int checks;

    private static void check(boolean c, String m) {
        if (!c) throw new AssertionError("FAIL: " + m);
        checks++;
        System.out.println("OK: " + m);
    }

    private static final String EXPECTED_FINGERPRINT =
            "CD:87:5A:9C:FE:C4:08:4D:96:98:59:D5:7D:FF:92:11:"
            + "B5:3B:E4:AB:3D:AC:6D:12:EE:C3:63:22:27:FA:44:E4";

    public static void main(String[] args) throws Exception {
        File sample = new File(args[0]);
        File outDir = new File(args[1]);
        outDir.mkdirs();

        SigningKeyFile.Holder holder = SharedKey.holder();
        check(holder != null && holder.key != null && holder.cert != null,
                "shared key loads");
        check("CN=EchoApp".equals(
                        holder.cert.getSubjectX500Principal().getName()),
                "shared cert subject is CN=EchoApp");
        check("CN=EchoApp".equals(
                        holder.cert.getIssuerX500Principal().getName()),
                "shared cert is self-signed EchoApp");
        Calendar end = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        end.setTime(holder.cert.getNotAfter());
        check(end.get(Calendar.YEAR) == 2077,
                "shared cert valid to 2077 (GeneralizedTime)");
        check(SigningKeyFile.isCurrentlyValid(holder.cert),
                "shared cert currently valid");
        check(EXPECTED_FINGERPRINT.equals(
                        SigningKeyFile.fingerprint(holder.cert)),
                "shared fingerprint pinned (fixed key, not per-build)");
        check(SharedKey.holder() == holder
                        && EXPECTED_FINGERPRINT.equals(SigningKeyFile
                                .fingerprint(SharedKey.holder().cert)),
                "shared holder deterministic across calls");
        ApkSigner.validateKeyCert(holder.key, holder.cert);
        check(true, "shared key/cert pair validates");

        // Sign a fixture clone with the shared key; signer read
        // back from the APK must be the shared cert.
        CloneEngine.Metadata src = CloneEngine.readMetadata(sample);
        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Shared";
        opts.stampName = "Shared";
        opts.stampOptions = "{\"preset\":\"safe\"}";
        File clone = new File(outDir, "shared-echo1.apk");
        CloneEngine.cloneApk(sample, clone, src.packageName,
                src.packageName + ".echo1", opts,
                holder.key, holder.cert);
        java.util.Set<String> fps = ApkSigner.signerFingerprints(clone);
        check(fps.size() == 1 && fps.contains(
                        EXPECTED_FINGERPRINT.replace(":", "")
                                .toLowerCase())
                        || fps.contains(EXPECTED_FINGERPRINT),
                "fixture clone signed by shared key: " + fps);
        CloneEngine.Metadata m = CloneEngine.readMetadata(clone);
        check(m.echoStamped && "Shared".equals(m.echoStampName),
                "stamp v2 still written on shared-key clone");

        System.out.println("TestStage41: " + checks + " checks passed");
    }
}
