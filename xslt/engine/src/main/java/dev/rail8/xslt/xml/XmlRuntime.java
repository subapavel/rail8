package dev.rail8.xslt.xml;

import dev.rail8.xslt.tree.DocNames;
import dev.rail8.xslt.tree.Names;

import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What the parses of one engine share: the names table, the scratch pool, the counter that orders trees, the secret key
 * of every hash keyed by input bytes, and the closed table of encoding names. Thread-safe.
 */
public final class XmlRuntime {

    /** The fixed bounds that are not settings, and the window a scanner starts with; tests lower them. */
    record Bounds(int docNames, int prefixes, int nodes, int attributes, long text, long defaultsBase, int defaultsPerByte,
                  int window) {
        static final Bounds FIXED = new Bounds(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, 1 << 30, 1 << 30,
                Integer.MAX_VALUE - 64L, 65_536, 4, 64 << 10);
    }

    final long k0;
    final long k1;
    private final Names names;
    private final ScratchPool scratch;
    private final AtomicLong ids = new AtomicLong();
    private final Map<String, Charset> charsets;
    final Bounds bounds;

    /** A runtime whose hash key comes from {@link SecureRandom}. */
    public static XmlRuntime create() {
        SecureRandom r = new SecureRandom();
        return new XmlRuntime(r.nextLong(), r.nextLong());
    }

    /** A runtime with a fixed key, for tests. */
    public XmlRuntime(long key0, long key1) {
        this(key0, key1, new Names(key0, key1), ScratchPool.standard(), Bounds.FIXED);
    }

    /**
     * A runtime for tests of the refill: a fixed key, no scratch pool, and a window that starts at {@code window} bytes, so
     * that a short document already crosses refills and window growth.
     */
    public XmlRuntime(long key0, long key1, int window) {
        this(key0, key1, new Names(key0, key1), new ScratchPool(0, 0, 0), new Bounds(Bounds.FIXED.docNames(),
                Bounds.FIXED.prefixes(), Bounds.FIXED.nodes(), Bounds.FIXED.attributes(), Bounds.FIXED.text(),
                Bounds.FIXED.defaultsBase(), Bounds.FIXED.defaultsPerByte(), window));
    }

    XmlRuntime(long key0, long key1, Names names, ScratchPool scratch, Bounds bounds) {
        this.k0 = key0;
        this.k1 = key1;
        this.names = names;
        this.scratch = scratch;
        this.bounds = bounds;
        Map<String, Charset> m = new HashMap<>();
        for (Charset c : Charset.availableCharsets().values()) {
            m.put(c.name().toLowerCase(Locale.ROOT), c);
            for (String a : c.aliases()) m.putIfAbsent(a.toLowerCase(Locale.ROOT), c);
        }
        charsets = Map.copyOf(m);
    }

    public Names names() { return names; }

    public ScratchPool scratch() { return scratch; }

    /** The next tree's id, which orders trees among themselves. */
    public long nextTreeId() { return ids.incrementAndGet(); }

    /** The charset an encoding declaration names, compared without ASCII case, or null when the table has none. */
    Charset charset(String name) {
        StringBuilder lower = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            lower.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
        }
        return charsets.get(lower.toString());
    }
}
