package dev.rail8.xslt.xml;

import dev.rail8.xslt.run.Limit;
import dev.rail8.xslt.tree.DocNames;
import dev.rail8.xslt.tree.Names;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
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
     * The charset {@code name} names, by its name or an alias compared without ASCII case, or null when the JDK has none by
     * that name; its decoder's and encoder's classes initialized ({@link #ready}). A name the JDK has no charset by starts
     * no thread and is not kept. CANCELLED ({@link Limit}) when the thread is interrupted while it waits for the charset.
     */
    public static Charset named(String name) {
        String key = lower(name);
        Charset known = NAMED.get(key);
        if (known != null) return known;
        String canonical = CharsetNames.canonical(key);
        if (canonical == null) return null;
        Charset c = readied(canonical);
        NAMED.put(key, c);
        return c;
    }

    /**
     * Initializes the classes of {@code c}'s decoder and encoder, and their tables with them, the first time in the JVM that
     * anything names it. CANCELLED ({@link Limit}) when the thread is interrupted while it waits.
     */
    public static void ready(Charset c) {
        named(c.name());
    }

    /**
     * The charset the JDK has by the lower-case {@code canonical}, looked up and its coders' classes initialized on a platform thread of
     * its own, the first time in the JVM: so that a run deep in its stack never runs their initializers, which would leave
     * them failed for the life of the JVM if they met the end of the stack. Callers that ask for one charset at once wait
     * for one thread, and each joins it, so none outlives the call. An interrupt ends the wait, not the thread, which
     * finishes for the next caller.
     */
    private static Charset readied(String canonical) {
        Helper h = READIED.get(canonical);
        if (h == null) {
            FutureTask<Charset> task = new FutureTask<>(() -> {
                Charset c = Charset.forName(canonical);
                decode(c);
                return c;
            });
            Helper mine = new Helper(task, Thread.ofPlatform().name("rail8-xslt-charset").unstarted(task));
            h = READIED.putIfAbsent(canonical, mine);
            if (h == null) {
                h = mine;
                HELPERS.incrementAndGet();
                mine.thread().start();
            }
        }
        try {
            Charset c = h.task().get();
            h.thread().join();
            return c;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Limit("CANCELLED", "the run was cancelled");
        } catch (ExecutionException e) {
            throw new IllegalStateException("the charset " + canonical + " could not be initialized", e.getCause());
        }
    }

    /** The thread that looks a charset up and initializes it, and its result. */
    private record Helper(FutureTask<Charset> task, Thread thread) { }

    /** {@code s} with ASCII letters in lower case, as the JDK compares charset names. */
    private static String lower(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            b.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
        }
        return b.toString();
    }

    /** The lower-case names and aliases that have named a charset, in this JVM: at most the JDK's names and aliases. */
    private static final Map<String, Charset> NAMED = new ConcurrentHashMap<>();

    /** The charsets looked up and initialized, or being so, by their own names, in this JVM: at most the JDK's charsets. */
    private static final Map<String, Helper> READIED = new ConcurrentHashMap<>();

    /** The threads {@link #readied} has started, in this JVM. */
    private static final AtomicInteger HELPERS = new AtomicInteger();

    static int helpers() { return HELPERS.get(); }

    /** The names and charsets this JVM keeps. */
    static int kept() { return NAMED.size() + READIED.size(); }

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
}
