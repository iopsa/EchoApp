package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * APK signer: Signature Scheme v1 (JAR signing) + v2 + v3, RSA
 * PKCS#1 v1.5 with SHA-256 (alg 0x0103). Stage 14 replaces the old
 * v2-only signer so clones verify on the widest Android range:
 * v1 for pre-7.0, v2 for 7.0+, v3 for 9.0+ (key rotation capable
 * format, single signer, no proof-of-rotation lineage).
 *
 * Input is the unsigned APK from ZipRebuild (old signature files
 * already dropped). The signer appends META-INF/MANIFEST.MF,
 * META-INF/CERT.SF and META-INF/CERT.RSA (PKCS#7) as stored entries,
 * then inserts a signing block with v2 and v3 pairs before the
 * central directory. Pure Java; Base64 and DER are hand-rolled
 * because java.util.Base64 needs API 26 and the engine targets 24.
 */
public final class ApkSigner {
    private static final int V2_BLOCK_ID = 0x7109871a;
    private static final int V3_BLOCK_ID = 0xf05368c0;
    private static final int SIG_ALG_RSA_PKCS1_SHA256 = 0x0103;
    private static final byte[] MAGIC = "APK Sig Block 42".getBytes(StandardCharsets.US_ASCII);
    private static final int CHUNK = 1024 * 1024;
    /** v3 signer SDK range: clones keep the source minSdk; v3 is
     *  ignored below API 28 where v1/v2 take over. */
    private static final int V3_MIN_SDK = 24;
    private static final int V3_MAX_SDK = Integer.MAX_VALUE;

    private ApkSigner() {}

    /**
     * Validate a signing key/certificate pair before producing an APK
     * that would fail verification: RSA, modulus >= 2048 bits,
     * certificate currently valid, and private key actually matching
     * the certificate public key (sign/verify round-trip, which also
     * works for non-extractable AndroidKeyStore keys).
     */
    static void validateKeyCert(PrivateKey key, X509Certificate cert)
            throws IOException {
        if (key == null || cert == null) {
            throw new IOException("signing key or certificate is missing");
        }
        if (!"RSA".equals(key.getAlgorithm())
                || !"RSA".equals(cert.getPublicKey().getAlgorithm())) {
            throw new IOException("signing key must be RSA");
        }
        if (cert.getPublicKey() instanceof java.security.interfaces.RSAPublicKey) {
            int bits = ((java.security.interfaces.RSAPublicKey)
                    cert.getPublicKey()).getModulus().bitLength();
            if (bits < 2048) {
                throw new IOException("signing key is too weak (RSA " + bits
                        + " bits, minimum 2048)");
            }
        }
        try {
            cert.checkValidity();
        } catch (Exception e) {
            throw new IOException("signing certificate is expired or not "
                    + "yet valid: " + e.getMessage());
        }
        try {
            byte[] probe = "EchoApp signing key check"
                    .getBytes(StandardCharsets.UTF_8);
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(key);
            signer.update(probe);
            byte[] signature = signer.sign();
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(cert.getPublicKey());
            verifier.update(probe);
            if (!verifier.verify(signature)) {
                throw new IOException("signing key does not match the "
                        + "signing certificate");
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("signing key/certificate validation "
                    + "failed: " + e.getMessage());
        }
    }


    /**
     * Signer certificate SHA-256 fingerprints (lowercase hex) of an
     * APK: every signer in the v2/v3/v3.1 signing block, plus v1
     * PKCS#7 certs when there is no signing block. Multi-signer
     * APKs return every signer. Empty when unsigned/unparseable.
     * Used by merge to refuse parts signed by different keys.
     */
    public static java.util.Set<String> signerFingerprints(File apk) {
        java.util.Set<String> out = new java.util.TreeSet<>();
        try {
            long len = apk.length();
            if (len < 22) return out;
            int tailLen = (int) Math.min(len, 22 + 65536);
            byte[] tail = readRange(apk, len - tailLen, tailLen);
            long cdOffset = -1;
            for (int i = tailLen - 22; i >= 0; i--) {
                if (Le.i32(tail, i) == 0x06054b50
                        && i + 22 + Le.u16(tail, i + 20) == tailLen) {
                    cdOffset = Le.i32(tail, i + 16) & 0xffffffffL;
                    break;
                }
            }
            if (cdOffset > 24 && cdOffset <= len) {
                byte[] footer = readRange(apk, cdOffset - 24, 24);
                boolean magic = true;
                for (int i = 0; i < 16; i++) {
                    if (footer[8 + i] != MAGIC[i]) magic = false;
                }
                long blockSize = Le.i64(footer, 0);
                if (magic && blockSize >= 24 && blockSize <= cdOffset
                        && blockSize <= 64L * 1024 * 1024) {
                    long blockStart = cdOffset - blockSize - 8;
                    byte[] block = readRange(apk, blockStart,
                            (int) (blockSize + 8));
                    if (Le.i64(block, 0) == blockSize) {
                        int pos = 8;
                        int end = block.length - 24;
                        while (pos + 12 <= end) {
                            long pairLen = Le.i64(block, pos);
                            if (pairLen < 4 || pos + 8 + pairLen > end + 8) break;
                            int id = Le.i32(block, pos + 8);
                            if (id == V2_BLOCK_ID || id == V3_BLOCK_ID
                                    || id == 0x1b93ad61) {
                                collectBlockCerts(block, pos + 12,
                                        (int) (pos + 8 + pairLen), out);
                            }
                            pos += 8 + (int) pairLen;
                        }
                    }
                }
            }
            if (!out.isEmpty()) return out;
            // v1-only: META-INF/*.RSA|DSA|EC PKCS#7 blocks.
            try (ZipFile zip = new ZipFile(apk)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                int scanned = 0;
                while (entries.hasMoreElements() && ++scanned <= 200000) {
                    ZipEntry e = entries.nextElement();
                    String name = e.getName();
                    String upper = name.toUpperCase(java.util.Locale.ROOT);
                    if (!upper.startsWith("META-INF/")
                            || !(upper.endsWith(".RSA")
                                || upper.endsWith(".DSA")
                                || upper.endsWith(".EC"))
                            || e.getSize() > 16L * 1024 * 1024) continue;
                    try (InputStream in = zip.getInputStream(e)) {
                        java.security.cert.CertificateFactory cf =
                                java.security.cert.CertificateFactory
                                        .getInstance("X.509");
                        for (java.security.cert.Certificate cert
                                : cf.generateCertificates(in)) {
                            out.add(sha256Hex(cert.getEncoded()));
                        }
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {
            // Unsigned/unparseable: empty set; merge refuses it.
        }
        return out;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /** Length-prefixed reader bounds: returns [start,end] or null. */
    private static int[] lp(byte[] b, int pos, int end) {
        if (pos < 0 || pos + 4 > end) return null;
        int len = Le.i32(b, pos);
        if (len < 0 || pos + 4 + len > end) return null;
        return new int[]{pos + 4, pos + 4 + len};
    }

    private static void collectBlockCerts(byte[] block, int start, int end,
                                          java.util.Set<String> out)
            throws Exception {
        // value = LP(sequence of LP(signer)); signer = LP(signedData)..
        // signedData = LP(digests) LP(certificates) ...
        // certificates = sequence of LP(cert DER)
        int[] seq = lp(block, start, end);
        if (seq == null) return;
        int pos = seq[0];
        while (pos < seq[1]) {
            int[] signer = lp(block, pos, seq[1]);
            if (signer == null) return;
            pos = signer[1];
            int[] signedData = lp(block, signer[0], signer[1]);
            if (signedData == null) continue;
            int[] digests = lp(block, signedData[0], signedData[1]);
            if (digests == null) continue;
            int[] certs = lp(block, digests[1], signedData[1]);
            if (certs == null) continue;
            int cpos = certs[0];
            while (cpos < certs[1]) {
                int[] cert = lp(block, cpos, certs[1]);
                if (cert == null) break;
                cpos = cert[1];
                byte[] der = java.util.Arrays.copyOfRange(
                        block, cert[0], cert[1]);
                out.add(sha256Hex(der));
            }
        }
    }

    /** Signs apkFile in place. cdOffset = CD offset in the unsigned file. */
    static void sign(File apkFile, long cdOffset, PrivateKey key, X509Certificate cert)
            throws Exception {
        validateKeyCert(key, cert);
        long fileLen = apkFile.length();
        long eocdOffset = fileLen - 22;
        if (eocdOffset < cdOffset || cdOffset < 0) {
            throw new IOException("invalid APK structure");
        }
        byte[] eocd = readRange(apkFile, eocdOffset, 22);
        if (Le.i32(eocd, 0) != 0x06054b50) throw new IOException("EOCD not found");
        // ZIP64 EOCD record + locator may precede the classic EOCD.
        long eocdSectionStart = eocdOffset;
        long entryCount = Le.u16(eocd, 10);
        if (eocdOffset >= 76) {
            byte[] locator = readRange(apkFile, eocdOffset - 20, 20);
            byte[] zip64 = readRange(apkFile, eocdOffset - 76, 56);
            if (Le.i32(locator, 0) == 0x07064b50
                    && Le.i32(zip64, 0) == 0x06064b50) {
                eocdSectionStart = eocdOffset - 76;
                entryCount = Le.i64(zip64, 32);
            }
        }
        long cdSize = eocdSectionStart - cdOffset;
        if (cdSize < 0 || cdSize > 256L * 1024 * 1024) {
            throw new IOException("central directory is implausibly large");
        }
        if (entryCount < 0 || entryCount > 100_000_000L) {
            throw new IOException("implausible ZIP entry count");
        }
        byte[] originalCd = readRange(apkFile, cdOffset, (int) cdSize);

        // --- v1: manifest + signature file + PKCS#7 block ---
        List<String[]> entryDigests = entryDigests(apkFile);
        if (entryDigests.size() != entryCount) {
            // Directory entries are not written by ZipRebuild, so the
            // counts must agree; a mismatch means a corrupt input.
            throw new IOException("ZIP entry count mismatch while signing");
        }
        byte[][] v1 = buildV1Files(entryDigests, key, cert);
        String[] v1Names = {"META-INF/MANIFEST.MF", "META-INF/CERT.SF", "META-INF/CERT.RSA"};

        // Assemble: entries + v1 entries, then signing block, then CD.
        File parent = apkFile.getAbsoluteFile().getParentFile();
        File tmp = File.createTempFile("clone-signed", ".apk", parent);
        boolean done = false;
        try {
            long newCdOffset;
            byte[] centralDir;
            try (RandomAccessFile in = new RandomAccessFile(apkFile, "r");
                 RandomAccessFile out = new RandomAccessFile(tmp, "rw")) {
                out.setLength(0);
                copyRange(in, out, 0, cdOffset);
                ByteArrayOutputStream cd = new ByteArrayOutputStream();
                cd.write(originalCd, 0, originalCd.length);
                for (int i = 0; i < v1Names.length; i++) {
                    long offset = writeStoredEntry(out, v1Names[i], v1[i]);
                    writeCentralEntry(cd, v1Names[i], v1[i], offset);
                }
                newCdOffset = out.getFilePointer();
                centralDir = cd.toByteArray();
                long finalCount = entryCount + v1Names.length;

                // The signing block length does not depend on the
                // digest value (fixed 32-byte digest, fixed-length
                // RSA signatures), so measure it with a dummy digest
                // first. The FINAL layout decides whether a ZIP64
                // EOCD exists: if the signing block pushes the CD
                // offset past 4 GB, the digest must be computed over
                // the ZIP64 EOCD section that will actually be
                // written, with only its CD-offset fields rewound to
                // the signing-block start (as verifiers do). Building
                // the digest EOCD from newCdOffset alone could pick
                // the non-ZIP64 form and produce a v2/v3 digest that
                // never verifies (stage 17, K1).
                int blockLength = signingBlock(new byte[32], key, cert).length;
                long finalCdOffset = newCdOffset + blockLength;
                byte[] finalEocd = ZipRebuild.endOfCentralDirectory(
                        finalCount, centralDir.length, finalCdOffset);
                byte[] eocdForDigest = eocdForDigest(finalEocd, newCdOffset);
                byte[] digest = contentDigest(tmp, newCdOffset, centralDir, eocdForDigest);

                byte[] block = signingBlock(digest, key, cert);
                if (block.length != blockLength) {
                    throw new IOException("signing block length changed "
                            + "while signing; refusing to write an APK "
                            + "whose signature would not verify");
                }
                out.write(block);
                out.write(centralDir);
                out.write(finalEocd);
            }
            if (!tmp.renameTo(apkFile)) {
                // Cross-filesystem or target exists: copy over, then
                // remove the temp. apkFile here is EchoApp's own
                // freshly built temp clone, never the source APK.
                try (RandomAccessFile in = new RandomAccessFile(tmp, "r");
                     RandomAccessFile out = new RandomAccessFile(apkFile, "rw")) {
                    out.setLength(0);
                    copyRange(in, out, 0, in.length());
                }
                tmp.delete();
            }
            done = true;
        } finally {
            if (!done) tmp.delete();
        }
    }

    /**
     * Copy of the final EOCD section with CD-offset fields rewound
     * to the signing-block start, for the v2/v3 content digest.
     * ZIP64 form (98 bytes: record + locator + classic EOCD): the
     * ZIP64 record's CD offset (at +48) is rewound; the classic
     * fields stay saturated and the locator keeps pointing at the
     * ZIP64 record's final position. Classic form (22 bytes): the
     * CD offset at +16 is rewound.
     */
    static byte[] eocdForDigest(byte[] finalEocd, long signingBlockOffset) {
        byte[] eocd = finalEocd.clone();
        if (eocd.length == 98 && Le.i32(eocd, 0) == 0x06064b50) {
            Le.putI64(eocd, 48, signingBlockOffset);
        } else if (eocd.length == 22) {
            Le.putI32(eocd, 16, (int) signingBlockOffset);
        } else {
            throw new IllegalArgumentException(
                    "unexpected EOCD section length " + eocd.length);
        }
        return eocd;
    }

    // --- v2 + v3 signing block ---

    private static byte[] signingBlock(byte[] digest, PrivateKey key,
                                       X509Certificate cert) throws Exception {
        byte[] v2Value = signerSequence(signerV2(digest, key, cert));
        byte[] v3Value = signerSequence(signerV3(digest, key, cert));
        long pairV2 = 4L + v2Value.length;
        long pairV3 = 4L + v3Value.length;
        long sizeOfBlock = (8 + pairV2) + (8 + pairV3) + 8 + 16;
        ByteArrayOutputStream block = new ByteArrayOutputStream();
        Le.writeI64(block, sizeOfBlock);
        Le.writeI64(block, pairV2);
        Le.writeI32(block, V2_BLOCK_ID);
        block.write(v2Value, 0, v2Value.length);
        Le.writeI64(block, pairV3);
        Le.writeI32(block, V3_BLOCK_ID);
        block.write(v3Value, 0, v3Value.length);
        Le.writeI64(block, sizeOfBlock);
        block.write(MAGIC, 0, MAGIC.length);
        return block.toByteArray();
    }

    /** Block value: length-prefixed sequence of length-prefixed signers. */
    private static byte[] signerSequence(byte[] signer) {
        ByteArrayOutputStream seq = new ByteArrayOutputStream();
        writeLengthPrefixed(seq, signer);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeLengthPrefixed(out, seq.toByteArray());
        return out.toByteArray();
    }

    private static byte[] digestsAndCerts(byte[] digest, X509Certificate cert)
            throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream digests = new ByteArrayOutputStream();
        ByteArrayOutputStream digestEntry = new ByteArrayOutputStream();
        Le.writeI32(digestEntry, SIG_ALG_RSA_PKCS1_SHA256);
        writeLengthPrefixed(digestEntry, digest);
        writeLengthPrefixed(digests, digestEntry.toByteArray());
        writeLengthPrefixed(out, digests.toByteArray());
        ByteArrayOutputStream certs = new ByteArrayOutputStream();
        writeLengthPrefixed(certs, cert.getEncoded());
        writeLengthPrefixed(out, certs.toByteArray());
        return out.toByteArray();
    }

    private static byte[] signatures(byte[] signedData, PrivateKey key) throws Exception {
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(key);
        sig.update(signedData);
        ByteArrayOutputStream signatures = new ByteArrayOutputStream();
        ByteArrayOutputStream sigEntry = new ByteArrayOutputStream();
        Le.writeI32(sigEntry, SIG_ALG_RSA_PKCS1_SHA256);
        writeLengthPrefixed(sigEntry, sig.sign());
        writeLengthPrefixed(signatures, sigEntry.toByteArray());
        return signatures.toByteArray();
    }

    private static byte[] signerV2(byte[] digest, PrivateKey key,
                                   X509Certificate cert) throws Exception {
        ByteArrayOutputStream signedData = new ByteArrayOutputStream();
        byte[] dc = digestsAndCerts(digest, cert);
        signedData.write(dc, 0, dc.length);
        writeLengthPrefixed(signedData, new byte[0]); // additional attributes
        byte[] signedDataBytes = signedData.toByteArray();
        ByteArrayOutputStream signer = new ByteArrayOutputStream();
        writeLengthPrefixed(signer, signedDataBytes);
        writeLengthPrefixed(signer, signatures(signedDataBytes, key));
        writeLengthPrefixed(signer, cert.getPublicKey().getEncoded());
        return signer.toByteArray();
    }

    private static byte[] signerV3(byte[] digest, PrivateKey key,
                                   X509Certificate cert) throws Exception {
        ByteArrayOutputStream signedData = new ByteArrayOutputStream();
        byte[] dc = digestsAndCerts(digest, cert);
        signedData.write(dc, 0, dc.length);
        Le.writeI32(signedData, V3_MIN_SDK);
        Le.writeI32(signedData, V3_MAX_SDK);
        writeLengthPrefixed(signedData, new byte[0]); // additional attributes
        byte[] signedDataBytes = signedData.toByteArray();
        ByteArrayOutputStream signer = new ByteArrayOutputStream();
        writeLengthPrefixed(signer, signedDataBytes);
        Le.writeI32(signer, V3_MIN_SDK);
        Le.writeI32(signer, V3_MAX_SDK);
        writeLengthPrefixed(signer, signatures(signedDataBytes, key));
        writeLengthPrefixed(signer, cert.getPublicKey().getEncoded());
        return signer.toByteArray();
    }

    /** Chunked content digest (v2/v3 scheme) over the three sections. */
    private static byte[] contentDigest(File apk, long entriesEnd, byte[] cd, byte[] eocd)
            throws Exception {
        List<byte[]> chunkDigests = new ArrayList<>();
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[64 * 1024];
        try (RandomAccessFile in = new RandomAccessFile(apk, "r")) {
            long pos = 0;
            while (pos < entriesEnd) {
                long chunkLen = Math.min(CHUNK, entriesEnd - pos);
                md.reset();
                md.update((byte) 0xa5);
                md.update(le32((int) chunkLen));
                long remaining = chunkLen;
                in.seek(pos);
                while (remaining > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (n <= 0) throw new IOException("failed reading APK while digesting");
                    md.update(buf, 0, n);
                    pos += n;
                    remaining -= n;
                }
                chunkDigests.add(md.digest());
            }
        }
        for (byte[] section : new byte[][]{cd, eocd}) {
            int pos = 0;
            while (pos < section.length) {
                int chunkLen = Math.min(CHUNK, section.length - pos);
                md.reset();
                md.update((byte) 0xa5);
                md.update(le32(chunkLen));
                md.update(section, pos, chunkLen);
                chunkDigests.add(md.digest());
                pos += chunkLen;
            }
        }
        md.reset();
        md.update((byte) 0x5a);
        md.update(le32(chunkDigests.size()));
        for (byte[] d : chunkDigests) md.update(d);
        return md.digest();
    }

    // --- v1 JAR signing ---

    /** [entryName, base64 SHA-256 of uncompressed content] in ZIP order. */
    private static List<String[]> entryDigests(File apk) throws Exception {
        List<String[]> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        byte[] buf = new byte[64 * 1024];
        try (ZipFile zip = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                // A CR/LF in a name would inject fake MANIFEST.MF
                // sections; duplicates would create ambiguous sections.
                ZipRebuild.checkEntryName(entry.getName());
                if (!seen.add(entry.getName())) {
                    throw new IOException("duplicate ZIP entry cannot be "
                            + "signed safely: " + entry.getName());
                }
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (InputStream in = zip.getInputStream(entry)) {
                    int n;
                    while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
                }
                out.add(new String[]{entry.getName(), base64(md.digest())});
            }
        }
        return out;
    }

    /** Returns {MANIFEST.MF, CERT.SF, CERT.RSA} bytes. */
    private static byte[][] buildV1Files(List<String[]> entryDigests, PrivateKey key,
                                         X509Certificate cert) throws Exception {
        ByteArrayOutputStream manifest = new ByteArrayOutputStream();
        writeAttribute(manifest, "Manifest-Version", "1.0");
        writeAttribute(manifest, "Created-By", "EchoApp");
        manifest.write('\r'); manifest.write('\n');
        byte[] mainSection = manifest.toByteArray();
        List<String[]> sectionDigests = new ArrayList<>();
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (String[] e : entryDigests) {
            ByteArrayOutputStream section = new ByteArrayOutputStream();
            writeAttribute(section, "Name", e[0]);
            writeAttribute(section, "SHA-256-Digest", e[1]);
            section.write('\r'); section.write('\n');
            byte[] sectionBytes = section.toByteArray();
            manifest.write(sectionBytes, 0, sectionBytes.length);
            sectionDigests.add(new String[]{e[0], base64(md.digest(sectionBytes))});
        }
        byte[] manifestBytes = manifest.toByteArray();

        ByteArrayOutputStream sf = new ByteArrayOutputStream();
        writeAttribute(sf, "Signature-Version", "1.0");
        writeAttribute(sf, "Created-By", "EchoApp");
        writeAttribute(sf, "SHA-256-Digest-Manifest", base64(md.digest(manifestBytes)));
        writeAttribute(sf, "SHA-256-Digest-Manifest-Main-Attributes",
                base64(md.digest(mainSection)));
        writeAttribute(sf, "X-Android-APK-Signed", "2, 3");
        sf.write('\r'); sf.write('\n');
        for (String[] e : sectionDigests) {
            writeAttribute(sf, "Name", e[0]);
            writeAttribute(sf, "SHA-256-Digest", e[1]);
            sf.write('\r'); sf.write('\n');
        }
        byte[] sfBytes = sf.toByteArray();
        byte[] rsaBytes = pkcs7(sfBytes, key, cert);
        return new byte[][]{manifestBytes, sfBytes, rsaBytes};
    }

    /** Manifest attribute with 72-byte line wrapping (CRLF + space). */
    private static void writeAttribute(ByteArrayOutputStream out, String name, String value)
            throws IOException {
        byte[] bytes = (name + ": " + value).getBytes(StandardCharsets.UTF_8);
        int pos = 0;
        boolean first = true;
        while (pos < bytes.length) {
            int limit = first ? 72 : 71; // continuation lines start with a space
            int take = Math.min(limit, bytes.length - pos);
            // Do not split a UTF-8 sequence.
            while (take > 1 && pos + take < bytes.length
                    && (bytes[pos + take] & 0xc0) == 0x80) take--;
            if (!first) out.write(' ');
            out.write(bytes, pos, take);
            out.write('\r'); out.write('\n');
            pos += take;
            first = false;
        }
    }

    /** PKCS#7 SignedData over the .SF content (JAR signature block). */
    private static byte[] pkcs7(byte[] content, PrivateKey key, X509Certificate cert)
            throws Exception {
        byte[] sha256Alg = seq(oid(2, 16, 840, 1, 101, 3, 4, 2, 1), tlv(0x05, new byte[0]));
        byte[] rsaAlg = seq(oid(1, 2, 840, 113549, 1, 1, 1), tlv(0x05, new byte[0]));
        // No authenticated attributes: the signature covers the .SF
        // content directly. Signed attributes are broken on Android
        // API < 19, and apksigner omits them for the same reason.
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(key);
        sig.update(content);
        byte[] signature = sig.sign();

        byte[] issuerAndSerial = seq(
                cert.getIssuerX500Principal().getEncoded(),
                integer(cert.getSerialNumber()));
        byte[] signerInfo = seq(
                integer(java.math.BigInteger.ONE),
                issuerAndSerial,
                sha256Alg,
                rsaAlg,
                octet(signature));
        byte[] encapContent = seq(oid(1, 2, 840, 113549, 1, 7, 1),
                tlv(0xa0, octet(content)));
        byte[] signedData = seq(
                integer(java.math.BigInteger.ONE),
                set(sha256Alg),
                encapContent,
                tlv(0xa0, cert.getEncoded()),
                set(signerInfo));
        return seq(oid(1, 2, 840, 113549, 1, 7, 2), tlv(0xa0, signedData));
    }

    // --- ZIP entry writing for v1 files (stored, 4-byte aligned) ---

    private static long writeStoredEntry(RandomAccessFile out, String name, byte[] data)
            throws IOException {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        CRC32 crc = new CRC32();
        crc.update(data);
        long offset = out.getFilePointer();
        long dataStart = offset + 30 + nameBytes.length;
        int pad = (int) ((4 - (dataStart % 4)) % 4);
        int extraLen = pad == 0 ? 0 : (pad < 4 ? pad + 4 : pad);
        writeI32(out, 0x04034b50);
        writeU16(out, 20);
        writeU16(out, 0x0800);
        writeU16(out, 0); // STORED
        writeU16(out, 0);
        writeU16(out, 0x21);
        writeI32(out, (int) crc.getValue());
        writeI32(out, data.length);
        writeI32(out, data.length);
        writeU16(out, nameBytes.length);
        writeU16(out, extraLen);
        out.write(nameBytes);
        if (extraLen > 0) {
            writeU16(out, 0xd935);
            writeU16(out, extraLen - 4);
            for (int i = 0; i < extraLen - 4; i++) out.write(0);
        }
        out.write(data);
        return offset;
    }

    private static void writeCentralEntry(ByteArrayOutputStream cd, String name,
                                          byte[] data, long offset) {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        CRC32 crc = new CRC32();
        crc.update(data);
        // ZIP64: a v1 entry starting at/after 4 GB needs its local
        // header offset in a ZIP64 extra field with the classic
        // field saturated; a plain (int) cast truncated it and
        // corrupted the central directory (stage 17, K1). Sizes are
        // small (manifest/signature files), so only the offset is
        // carried, in the standard usize/csize/offset order.
        boolean zip64Offset = offset >= 0xffffffffL;
        writeI32(cd, 0x02014b50);
        writeU16(cd, zip64Offset ? 45 : 20);
        writeU16(cd, zip64Offset ? 45 : 20);
        writeU16(cd, 0x0800);
        writeU16(cd, 0);
        writeU16(cd, 0);
        writeU16(cd, 0x21);
        writeI32(cd, (int) crc.getValue());
        writeI32(cd, data.length);
        writeI32(cd, data.length);
        writeU16(cd, nameBytes.length);
        writeU16(cd, zip64Offset ? 12 : 0); // extra: id+size+offset
        writeU16(cd, 0);
        writeU16(cd, 0);
        writeU16(cd, 0);
        writeI32(cd, 0);
        writeI32(cd, zip64Offset ? -1 : (int) offset);
        cd.write(nameBytes, 0, nameBytes.length);
        if (zip64Offset) {
            writeU16(cd, 0x0001); // ZIP64 extra
            writeU16(cd, 8);
            Le.writeI64(cd, offset);
        }
    }

    // --- Small helpers (Base64, DER, IO) ---

    private static final char[] B64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    static String base64(byte[] data) {
        StringBuilder sb = new StringBuilder((data.length + 2) / 3 * 4);
        for (int i = 0; i < data.length; i += 3) {
            int b0 = data[i] & 0xff;
            int b1 = i + 1 < data.length ? data[i + 1] & 0xff : 0;
            int b2 = i + 2 < data.length ? data[i + 2] & 0xff : 0;
            sb.append(B64[b0 >> 2]);
            sb.append(B64[((b0 & 3) << 4) | (b1 >> 4)]);
            sb.append(i + 1 < data.length ? B64[((b1 & 15) << 2) | (b2 >> 6)] : '=');
            sb.append(i + 2 < data.length ? B64[b2 & 63] : '=');
        }
        return sb.toString();
    }

    private static byte[] tlv(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = content.length;
        if (len < 128) {
            out.write(len);
        } else {
            int bytes = 0;
            for (int v = len; v > 0; v >>= 8) bytes++;
            out.write(0x80 | bytes);
            for (int i = bytes - 1; i >= 0; i--) out.write((len >> (8 * i)) & 0xff);
        }
        out.write(content, 0, content.length);
        return out.toByteArray();
    }

    private static byte[] concat(byte[][] parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }

    private static byte[] seq(byte[]... parts) { return tlv(0x30, concat(parts)); }
    private static byte[] set(byte[]... parts) { return tlv(0x31, concat(parts)); }
    private static byte[] octet(byte[] content) { return tlv(0x04, content); }

    private static byte[] integer(java.math.BigInteger v) {
        return tlv(0x02, v.toByteArray());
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

    private static byte[] le32(int v) {
        return new byte[]{(byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24)};
    }

    private static void writeLengthPrefixed(ByteArrayOutputStream out, byte[] bytes) {
        Le.writeI32(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static byte[] readRange(File f, long off, int len) throws IOException {
        byte[] b = new byte[len];
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            in.seek(off);
            in.readFully(b);
        }
        return b;
    }

    private static void copyRange(RandomAccessFile in, RandomAccessFile out, long off, long len)
            throws IOException {
        byte[] buf = new byte[64 * 1024];
        in.seek(off);
        long remaining = len;
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n <= 0) throw new IOException("failed copying APK");
            out.write(buf, 0, n);
            remaining -= n;
        }
    }

    private static void writeU16(RandomAccessFile out, int v) throws IOException {
        out.write(v & 0xff);
        out.write((v >> 8) & 0xff);
    }

    private static void writeI32(RandomAccessFile out, int v) throws IOException {
        out.write(v & 0xff);
        out.write((v >> 8) & 0xff);
        out.write((v >> 16) & 0xff);
        out.write((v >> 24) & 0xff);
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write(v & 0xff);
        out.write((v >> 8) & 0xff);
    }

    private static void writeI32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xff);
        out.write((v >> 8) & 0xff);
        out.write((v >> 16) & 0xff);
        out.write((v >> 24) & 0xff);
    }
}
