package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;

/**
 * Little-endian helpers. All reads/writes are bounds-checked so a
 * malformed APK fails with a clean IllegalArgumentException instead
 * of ArrayIndexOutOfBoundsException / NegativeArraySizeException.
 */
final class Le {
    private Le() {}

    static void check(byte[] d, int off, int need, String what) {
        if (d == null || off < 0 || need < 0 || off > d.length - need) {
            throw new IllegalArgumentException("malformed file: " + what
                    + " at offset " + off + " exceeds length "
                    + (d == null ? 0 : d.length));
        }
    }

    static int u16(byte[] d, int off) {
        check(d, off, 2, "u16 read");
        return (d[off] & 0xff) | ((d[off + 1] & 0xff) << 8);
    }

    static int i32(byte[] d, int off) {
        check(d, off, 4, "i32 read");
        return (d[off] & 0xff) | ((d[off + 1] & 0xff) << 8)
                | ((d[off + 2] & 0xff) << 16) | ((d[off + 3] & 0xff) << 24);
    }

    static long u32(byte[] d, int off) {
        return i32(d, off) & 0xffffffffL;
    }

    static long i64(byte[] d, int off) {
        check(d, off, 8, "i64 read");
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (d[off + i] & 0xffL);
        return v;
    }

    static void putU16(byte[] d, int off, int v) {
        check(d, off, 2, "u16 write");
        d[off] = (byte) v;
        d[off + 1] = (byte) (v >> 8);
    }

    static void putI32(byte[] d, int off, int v) {
        check(d, off, 4, "i32 write");
        d[off] = (byte) v;
        d[off + 1] = (byte) (v >> 8);
        d[off + 2] = (byte) (v >> 16);
        d[off + 3] = (byte) (v >> 24);
    }

    static void putI64(byte[] d, int off, long v) {
        check(d, off, 8, "i64 write");
        for (int i = 0; i < 8; i++) d[off + i] = (byte) (v >> (8 * i));
    }

    static void writeU16(ByteArrayOutputStream out, int v) {
        out.write(v & 0xff);
        out.write((v >> 8) & 0xff);
    }

    static void writeI32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xff);
        out.write((v >> 8) & 0xff);
        out.write((v >> 16) & 0xff);
        out.write((v >> 24) & 0xff);
    }

    static void writeI64(ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 8; i++) out.write((int) (v >> (8 * i)) & 0xff);
    }
}
