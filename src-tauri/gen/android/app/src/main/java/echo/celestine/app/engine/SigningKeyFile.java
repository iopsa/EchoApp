package echo.celestine.app.engine;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Enumeration;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Exportable software signing key (stage 13).
 *
 * The original clone signing key lives in AndroidKeyStore and is
 * non-extractable by design, so it can never be exported. This class
 * provides the alternative: a software RSA keypair with a self-signed
 * certificate (minimal DER encoder, pure Java, JVM-testable) stored as
 * a password-protected PKCS12 file. Export/import uses PKCS12 with a
 * user password; key material is never logged.
 */
public final class SigningKeyFile {
    private SigningKeyFile() {}

    public static final class Holder {
        public final PrivateKey key;
        public final X509Certificate cert;
        public Holder(PrivateKey key, X509Certificate cert) {
            this.key = key;
            this.cert = cert;
        }
    }

    /**
     * Certificate validity window (user requirement: until 2077).
     * notBefore is one day ago (clock-skew tolerance); notAfter is
     * exactly 2077-12-31T23:59:59Z. Dates from 2050 on MUST be
     * encoded as GeneralizedTime (yyyy...), never UTCTime (yy...):
     * UTCTime year 51..99 is read back as 1951..1999, which is how
     * the previous +25-year device certificate (2051) arrived on
     * the phone already EXPIRED in 1951. generalizedTime() below
     * always writes the 4-digit-year GeneralizedTime form.
     */
    public static Date validityStart() {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        c.add(Calendar.DAY_OF_YEAR, -1);
        return c.getTime();
    }

    public static Date validityEnd() {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        c.clear();
        c.set(2077, Calendar.DECEMBER, 31, 23, 59, 59);
        return c.getTime();
    }

    /**
     * Device (AndroidKeyStore) certificate end, capped at 2049.
     * Some phones' KeyStore cannot encode a post-2049 notAfter
     * (UTCTime limit) and produce a certificate that already
     * parses as expired, which forced the software-key fallback
     * on the user's phone. 2049-12-31 is the last date every
     * encoder handles. The software key keeps 2077 above.
     * User decision 2026-12-30: "buat jadi 2049".
     */
    public static Date deviceValidityEnd() {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        c.clear();
        c.set(2049, Calendar.DECEMBER, 31, 23, 59, 59);
        return c.getTime();
    }

    /** True when the certificate is valid right now. */
    public static boolean isCurrentlyValid(X509Certificate cert) {
        if (cert == null) return false;
        try {
            cert.checkValidity();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Generate a fresh RSA-2048 software key with self-signed cert. */
    public static Holder generate() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048, new SecureRandom());
        KeyPair pair = gen.generateKeyPair();
        X509Certificate cert = selfSigned(pair);
        return new Holder(pair.getPrivate(), cert);
    }

    /** Serialize to password-protected PKCS12 bytes. */
    public static byte[] toPkcs12(Holder holder, char[] password) throws Exception {
        ApkSigner.validateKeyCert(holder.key, holder.cert);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, password);
        ks.setKeyEntry("echoapp", holder.key, password,
                new Certificate[]{holder.cert});
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ks.store(out, password);
        return out.toByteArray();
    }

    /**
     * Load and validate a PKCS12 signing key. Wrong password throws.
     * Every key entry is tried (stage 17): a file holding an expired
     * or weak key first and a valid key second must import the valid
     * one instead of failing on the first entry.
     */
    public static Holder fromPkcs12(byte[] bytes, char[] password) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(new ByteArrayInputStream(bytes), password);
        Enumeration<String> aliases = ks.aliases();
        Exception firstFailure = null;
        int keyEntries = 0;
        while (aliases.hasMoreElements()) {
            String alias = aliases.nextElement();
            if (!ks.isKeyEntry(alias)) continue;
            keyEntries++;
            try {
                java.security.Key key = ks.getKey(alias, password);
                Certificate cert = ks.getCertificate(alias);
                if (!(key instanceof PrivateKey)
                        || !(cert instanceof X509Certificate)
                        || !"RSA".equals(key.getAlgorithm())) {
                    if (firstFailure == null) {
                        firstFailure = new IllegalArgumentException(
                                "key entry \"" + alias + "\" is not an RSA "
                                        + "signing key with a certificate");
                    }
                    continue;
                }
                Holder holder = new Holder((PrivateKey) key,
                        (X509Certificate) cert);
                // Reject mismatched, expired or weak (<2048-bit) keys
                // at import time, not after a clone fails to verify.
                ApkSigner.validateKeyCert(holder.key, holder.cert);
                return holder;
            } catch (Exception e) {
                if (firstFailure == null) firstFailure = e;
            }
        }
        if (firstFailure != null) {
            throw new IllegalArgumentException(
                    "No usable RSA signing key found in this file ("
                            + keyEntries + " key entr"
                            + (keyEntries == 1 ? "y" : "ies")
                            + " tried; first failure: "
                            + firstFailure.getMessage() + ")",
                    firstFailure);
        }
        throw new IllegalArgumentException(
                "No RSA signing key found in this file.");
    }

    /** SHA-256 certificate fingerprint, hex with colons. */
    public static String fingerprint(X509Certificate cert) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < digest.length; i++) {
            if (i > 0) sb.append(':');
            sb.append(String.format("%02X", digest[i]));
        }
        return sb.toString();
    }

    // --- Minimal X.509 self-signed certificate (DER) ---

    private static X509Certificate selfSigned(KeyPair pair) throws Exception {
        byte[] algId = seq(oid(1, 2, 840, 113549, 1, 1, 11), tlv(0x05, new byte[0]));
        byte[] name = seq(set(seq(oid(2, 5, 4, 3), utf8("EchoApp"))));
        byte[] validity = seq(generalizedTime(validityStart()),
                generalizedTime(validityEnd()));
        byte[] serialBytes = new byte[8];
        new SecureRandom().nextBytes(serialBytes);
        serialBytes[0] &= 0x7f;
        if (serialBytes[0] == 0) serialBytes[0] = 1;
        // Extensions: basicConstraints CA:false (critical), keyUsage
        // digitalSignature (critical).
        byte[] basicConstraints = seq(oid(2, 5, 29, 19), boolTrue(),
                octet(seq()));
        byte[] keyUsage = seq(oid(2, 5, 29, 15), boolTrue(),
                octet(bitString(new byte[]{(byte) 0x80}, 7)));
        byte[] extensions = tlv(0xa3, seq(basicConstraints, keyUsage));
        byte[] tbs = seq(
                tlv(0xa0, integer(BigInteger.valueOf(2))), // version v3
                integer(new BigInteger(1, serialBytes)),
                algId,
                name,
                validity,
                name,
                pair.getPublic().getEncoded(), // SubjectPublicKeyInfo, already DER
                extensions);
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(pair.getPrivate());
        sig.update(tbs);
        byte[] certDer = seq(tbs, algId, bitString(sig.sign(), 0));
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        return (X509Certificate) cf.generateCertificate(
                new ByteArrayInputStream(certDer));
    }

    private static byte[] tlv(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        writeLength(out, content.length);
        out.write(content, 0, content.length);
        return out.toByteArray();
    }

    private static void writeLength(ByteArrayOutputStream out, int len) {
        if (len < 128) {
            out.write(len);
        } else if (len < 256) {
            out.write(0x81); out.write(len);
        } else {
            out.write(0x82); out.write(len >> 8); out.write(len & 0xff);
        }
    }

    private static byte[] concat(byte[][] parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }

    private static byte[] seq(byte[]... parts) { return tlv(0x30, concat(parts)); }
    private static byte[] set(byte[]... parts) { return tlv(0x31, concat(parts)); }
    private static byte[] octet(byte[] content) { return tlv(0x04, content); }
    private static byte[] utf8(String s) {
        return tlv(0x0c, s.getBytes(StandardCharsets.UTF_8));
    }
    private static byte[] boolTrue() { return tlv(0x01, new byte[]{(byte) 0xff}); }

    private static byte[] integer(BigInteger v) {
        return tlv(0x02, v.toByteArray());
    }

    private static byte[] bitString(byte[] data, int unusedBits) {
        byte[] content = new byte[data.length + 1];
        content[0] = (byte) unusedBits;
        System.arraycopy(data, 0, content, 1, data.length);
        return tlv(0x03, content);
    }

    private static byte[] generalizedTime(Date date) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(0x18, fmt.format(date).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] oid(int... arcs) {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        content.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int v = arcs[i];
            if (v == 0) { content.write(0); continue; }
            int[] stack = new int[5];
            int n = 0;
            while (v > 0) { stack[n++] = v & 0x7f; v >>= 7; }
            for (int j = n - 1; j >= 0; j--) {
                content.write(stack[j] | (j > 0 ? 0x80 : 0));
            }
        }
        return tlv(0x06, content.toByteArray());
    }
}
