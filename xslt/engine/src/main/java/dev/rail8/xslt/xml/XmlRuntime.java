package dev.rail8.xslt.xml;

import dev.rail8.xslt.tree.DocNames;
import dev.rail8.xslt.tree.Names;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What the parses of one engine share: the names table, the scratch pool, the counter that orders trees, the secret key
 * of every hash keyed by input bytes, and the charsets inputs have named. Thread-safe.
 */
public final class XmlRuntime {

    /** The fixed bounds that are not settings, and the window a scanner starts with; tests lower them. */
    record Bounds(int docNames, int prefixes, int nodes, int attributes, long text, long defaultsBase, int defaultsPerByte,
                  int window) {
        static final Bounds FIXED = new Bounds(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, 1 << 30, 1 << 30,
                (1L << 31) - 64, 65_536, 4, 64 << 10);
    }

    final long k0;
    final long k1;
    private final Names names;
    private final ScratchPool scratch;
    private final AtomicLong ids = new AtomicLong();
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
    }

    public Names names() { return names; }

    public ScratchPool scratch() { return scratch; }

    /** The next tree's id, which orders trees among themselves. */
    public long nextTreeId() { return ids.incrementAndGet(); }

    /** The charset an encoding declaration names, as {@link #named} gives it. */
    Charset charset(String name) { return named(name); }

    /**
     * The charset {@code name} names, by its name or an alias compared without ASCII case, or null when the JDK knows none
     * by that name; its decoder's and encoder's classes initialized ({@link #ready}).
     */
    public static Charset named(String name) {
        StringBuilder lower = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            lower.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
        }
        String key = lower.toString();
        Charset known = NAMED.get(key);
        if (known != null || !legal(key) || UNKNOWN.contains(key)) return known;
        Charset[] found = new Charset[1];
        onItsOwnThread(() -> {
            try {
                found[0] = Charset.forName(key);
            } catch (IllegalArgumentException notKnown) {
                return;
            }
            decode(found[0]);
        });
        if (found[0] != null) {
            READY.add(found[0]);
            NAMED.put(key, found[0]);
        } else if (key.length() <= 64 && UNKNOWN.size() < MAX_UNKNOWN) {
            UNKNOWN.add(key);
        }
        return found[0];
    }

    /** The lower-case names and aliases that have named a charset, in this JVM: at most the JDK's names and aliases. */
    private static final Map<String, Charset> NAMED = new ConcurrentHashMap<>();

    /** Lower-case names of at most 64 chars the JDK knows no charset by, at most {@link #MAX_UNKNOWN} of them, in this JVM. */
    private static final Set<String> UNKNOWN = ConcurrentHashMap.newKeySet();
    private static final int MAX_UNKNOWN = 1024;

    /** The charsets whose decoder's classes {@link #ready} has initialized, in this JVM. */
    private static final Set<Charset> READY = ConcurrentHashMap.newKeySet();

    /** Whether {@code name} is a legal charset name: a letter or digit, then letters, digits and {@code - + : _ .}. */
    private static boolean legal(String name) {
        if (name.isEmpty()) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean letterOrDigit = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9';
            if (!letterOrDigit && (i == 0 || "-+:_.".indexOf(c) < 0)) return false;
        }
        return true;
    }

    /**
     * Initializes the classes of {@code c}'s decoder and encoder, and their tables with them, the first time in the JVM that
     * an input or an output names it: on a platform thread of its own, so that a run deep in its stack never runs their initializers, which
     * would leave them failed for the life of the JVM if they met the end of the stack. Looking a charset up by name runs
     * on that thread too, as it initializes the charset's class; only the charsets that are named hold their tables in the
     * heap.
     */
    public static void ready(Charset c) {
        if (READY.contains(c)) return;
        onItsOwnThread(() -> decode(c));
        READY.add(c);
    }

    private static void decode(Charset c) {
        try {
            c.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(new byte[] {'<', '?'}));
        } catch (CharacterCodingException | RuntimeException notOneThatDecodesThese) {
            // its classes are initialized all the same
        }
        if (!c.canEncode()) return;
        try {
            c.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap("<?"));
        } catch (CharacterCodingException | RuntimeException notOneThatEncodesThese) {
            // its classes are initialized all the same
        }
    }

    /** Runs {@code work} on a platform thread of its own and waits for it, keeping the caller's interrupt. */
    private static void onItsOwnThread(Runnable work) {
        Thread t = Thread.ofPlatform().name("rail8-xslt-charset").start(work);
        boolean interrupted = false;
        while (true) {
            try {
                t.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
