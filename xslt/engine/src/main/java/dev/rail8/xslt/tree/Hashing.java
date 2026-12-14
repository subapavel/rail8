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
        long t = 0;
        for (int s = 0; i < end; i++, s += 8) t |= (b[i] & 0xFFL) << s;
        return finish(h ^ t, k1);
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
