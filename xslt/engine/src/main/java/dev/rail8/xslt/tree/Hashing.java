package dev.rail8.xslt.tree;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * The two keyed hashes of every table keyed by bytes of the input: a fast one, and SipHash-2-4 for a table whose probes
 * show that the fast one is being attacked. Both take the runtime's secret key, so the input cannot choose collisions
 * without it.
 */
public final class Hashing {

    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long M = 0x9E3779B97F4A7C15L;

    private Hashing() { }

    /** The fast keyed hash of {@code len} bytes of {@code b} from {@code off}. */
    public static long fast(byte[] b, int off, int len, long k0, long k1) {
        long h = k0 ^ (len * M);
        int i = off;
        int end = off + len;
        while (end - i >= 8) {
            h = (h ^ (long) LONG.get(b, i)) * M;
            h ^= h >>> 29;
            i += 8;
        }
        return finish(h ^ tail(b, i, end - i), k1);
    }

    /** The {@code n < 8} bytes of {@code b} from {@code i} as one little-endian number: four, two, then one at a time. */
    private static long tail(byte[] b, int i, int n) {
        long t = 0;
        int s = 0;
        if ((n & 4) != 0) {
            t = (int) INT.get(b, i) & 0xFFFFFFFFL;
            i += 4;
            s = 32;
        }
        if ((n & 2) != 0) {
            t |= ((short) SHORT.get(b, i) & 0xFFFFL) << s;
            i += 2;
            s += 16;
        }
        if ((n & 1) != 0) t |= (b[i] & 0xFFL) << s;
        return t;
    }

    /**
     * Whether {@code len} bytes of {@code a} from {@code ao} equal those of {@code b} from {@code bo}, reading no byte outside
     * either range: eight at a time, then the rest as one number.
     */
    public static boolean same(byte[] a, int ao, byte[] b, int bo, int len) {
        return same(a, ao, ao + len, b, bo, bo + len, len);
    }

    /**
     * The same compare where the bytes of {@code a} may be read up to {@code aEnd} and those of {@code b} up to {@code bEnd},
     * each at most its array's length: fewer than eight bytes are then compared in one masked read of eight from each, when
     * both ends allow it. Faster than a range compare of the JDK on the short keys of a names table.
     */
    public static boolean same(byte[] a, int ao, int aEnd, byte[] b, int bo, int bEnd, int len) {
        if (wide(ao, aEnd, bo, bEnd, len)) {
            // one read of eight bytes each, the bytes past len masked off
            long m = (1L << (len << 3)) - 1;
            return (((long) LONG.get(a, ao) ^ (long) LONG.get(b, bo)) & m) == 0;
        }
        int i = 0;
        for (; len - i >= 8; i += 8) {
            if ((long) LONG.get(a, ao + i) != (long) LONG.get(b, bo + i)) return false;
        }
        int n = len - i;
        return n == 0 || tail(a, ao + i, n) == tail(b, bo + i, n);
    }

    /** Whether {@link #same} compares in one masked read: fewer than eight bytes, and eight readable before each end. */
    static boolean wide(int ao, int aEnd, int bo, int bEnd, int len) {
        return len < 8 && ao <= aEnd - 8 && bo <= bEnd - 8;
    }

    /** The fast keyed hash of one {@code long}. */
    public static long fast(long v, long k0, long k1) {
        return finish((k0 ^ v) * M, k1);
    }

    private static long finish(long h, long k1) {
        h ^= k1;
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        h *= 0xC4CEB9FE1A85EC53L;
        return h ^ (h >>> 33);
    }

    /** SipHash-2-4 of {@code len} bytes of {@code b} from {@code off} under the key ({@code k0}, {@code k1}). */
    public static long sip(byte[] b, int off, int len, long k0, long k1) {
        long v0 = k0 ^ 0x736F6D6570736575L;
        long v1 = k1 ^ 0x646F72616E646F6DL;
        long v2 = k0 ^ 0x6C7967656E657261L;
        long v3 = k1 ^ 0x7465646279746573L;
        int i = off;
        int end = off + len;
        while (end - i >= 8) {
            long m = (long) LONG.get(b, i);
            v3 ^= m;
            for (int r = 0; r < 2; r++) {
                v0 += v1; v1 = Long.rotateLeft(v1, 13); v1 ^= v0; v0 = Long.rotateLeft(v0, 32);
                v2 += v3; v3 = Long.rotateLeft(v3, 16); v3 ^= v2;
                v0 += v3; v3 = Long.rotateLeft(v3, 21); v3 ^= v0;
                v2 += v1; v1 = Long.rotateLeft(v1, 17); v1 ^= v2; v2 = Long.rotateLeft(v2, 32);
            }
            v0 ^= m;
            i += 8;
        }
        long m = (len & 0xFFL) << 56;
        for (int s = 0; i < end; i++, s += 8) m |= (b[i] & 0xFFL) << s;
        return sipEnd(v0, v1, v2, v3, m);
    }

    /** SipHash-2-4 of one {@code long}, as eight little-endian bytes. */
    public static long sip(long v, long k0, long k1) {
        long v0 = k0 ^ 0x736F6D6570736575L;
        long v1 = k1 ^ 0x646F72616E646F6DL;
        long v2 = k0 ^ 0x6C7967656E657261L;
        long v3 = k1 ^ 0x7465646279746573L;
        v3 ^= v;
        for (int r = 0; r < 2; r++) {
            v0 += v1; v1 = Long.rotateLeft(v1, 13); v1 ^= v0; v0 = Long.rotateLeft(v0, 32);
            v2 += v3; v3 = Long.rotateLeft(v3, 16); v3 ^= v2;
            v0 += v3; v3 = Long.rotateLeft(v3, 21); v3 ^= v0;
            v2 += v1; v1 = Long.rotateLeft(v1, 17); v1 ^= v2; v2 = Long.rotateLeft(v2, 32);
        }
        v0 ^= v;
        return sipEnd(v0, v1, v2, v3, 8L << 56);
    }

    private static long sipEnd(long v0, long v1, long v2, long v3, long m) {
        v3 ^= m;
        for (int r = 0; r < 2; r++) {
            v0 += v1; v1 = Long.rotateLeft(v1, 13); v1 ^= v0; v0 = Long.rotateLeft(v0, 32);
            v2 += v3; v3 = Long.rotateLeft(v3, 16); v3 ^= v2;
            v0 += v3; v3 = Long.rotateLeft(v3, 21); v3 ^= v0;
            v2 += v1; v1 = Long.rotateLeft(v1, 17); v1 ^= v2; v2 = Long.rotateLeft(v2, 32);
        }
        v0 ^= m;
        v2 ^= 0xFF;
        for (int r = 0; r < 4; r++) {
            v0 += v1; v1 = Long.rotateLeft(v1, 13); v1 ^= v0; v0 = Long.rotateLeft(v0, 32);
            v2 += v3; v3 = Long.rotateLeft(v3, 16); v3 ^= v2;
            v0 += v3; v3 = Long.rotateLeft(v3, 21); v3 ^= v0;
            v2 += v1; v1 = Long.rotateLeft(v1, 17); v1 ^= v2; v2 = Long.rotateLeft(v2, 32);
        }
        return v0 ^ v1 ^ v2 ^ v3;
    }

    /** The slot of hash {@code h} in a table of {@code mask + 1} slots. */
    static int slot(long h, int mask) {
        return (int) (h ^ (h >>> 32)) & mask;
    }
}
