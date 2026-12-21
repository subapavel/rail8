package dev.rail8.xslt;

import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xml.ByteSource;
import dev.rail8.xslt.xml.InputLimits;
import dev.rail8.xslt.xml.ParseEnv;
import dev.rail8.xslt.xml.Shape;
import dev.rail8.xslt.xml.Xml;
import dev.rail8.xslt.xml.XmlRuntime;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * A run's principal input: the bytes of one XML document, or none. It keeps the tree the first run that reads it builds,
 * so every later run of the same engine on it shares that one parse; a tree belongs to the engine that built it.
 */
public final class Input {

    private static final Input ABSENT = new Input(null, -1, 0);

    /** The longest a run waits for another run's parse before it checks its own deadline again, in milliseconds. */
    private static final long WAIT_MILLIS = 50;

    private final Supplier<InputStream> open;
    private final long size;
    private final long maxBytes;

    /** Guards the tree, who built it, its bytes and whether a run is parsing it. */
    private final Object lock = new Object();
    private Tree tree;
    private XmlRuntime builtBy;
    private long treeBytes;
    private boolean parsing;

    private Input(Supplier<InputStream> open, long size, long maxBytes) {
        this.open = open;
        this.size = size;
        this.maxBytes = maxBytes;
    }

    /**
     * An input whose bytes {@code open} gives, a fresh stream from the first byte each time it is called; {@code size} is
     * their number, −1 when it is not known; at most {@code maxBytes} of them are read.
     */
    public static Input of(Supplier<InputStream> open, long size, long maxBytes) {
        Objects.requireNonNull(open, "open");
        if (size < -1) throw new IllegalArgumentException("size must be −1 or more");
        if (maxBytes < 0) throw new IllegalArgumentException("maxBytes must be 0 or more");
        return new Input(open, size, maxBytes);
    }

    /** No input: a run has no context item. */
    public static Input absent() { return ABSENT; }

    boolean isAbsent() { return open == null; }

    /**
     * The tree of the input, built by {@code xml} on its first read in {@code run}, whose built bytes it counts; a later
     * run is charged the same bytes for it. The time a read of the stream blocks is not counted against the deadline. A
     * run that finds another one parsing the input waits for it, the wait counted against its own deadline and ended by
     * an interrupt of its thread; when that parse fails, it parses the input itself.
     */
    Tree tree(XmlRuntime xml, Run run) {
        synchronized (lock) {
            while (true) {
                if (tree != null && builtBy == xml) {
                    run.chargeBuilt(treeBytes);
                    run.share(tree);
                    return tree;
                }
                if (!parsing) break;
                run.check();
                try {
                    lock.wait(Math.clamp((run.deadline() - run.now()) / 1_000_000, 1, WAIT_MILLIS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            parsing = true;
        }
        try {
            long before = run.built();
            Supplier<InputStream> timed = () -> new Timed(open.get(), run);
            Tree t = Xml.parse(new ByteSource(timed, size, null), Shape.DOCUMENT,
                    new ParseEnv(xml, InputLimits.defaults(maxBytes, maxBytes), run.xmlMeter(), run));
            synchronized (lock) {
                tree = t;
                builtBy = xml;
                treeBytes = run.built() - before;
            }
            run.share(t);
            return t;
        } finally {
            synchronized (lock) {
                parsing = false;
                lock.notifyAll();
            }
        }
    }

    /** The tree the input keeps, or null. */
    Tree kept() {
        synchronized (lock) {
            return tree;
        }
    }

    /** A stream whose reads report the time they were blocked to the run. */
    private static final class Timed extends FilterInputStream {
        private final Run run;

        Timed(InputStream in, Run run) {
            super(Objects.requireNonNull(in, "the input's stream"));
            this.run = run;
        }

        @Override
        public int read() throws IOException {
            long t = run.now();
            try {
                return super.read();
            } finally {
                run.blocked(run.now() - t);
            }
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            long t = run.now();
            try {
                return in.read(b, off, len);
            } finally {
                run.blocked(run.now() - t);
            }
        }
    }
}
