package dev.rail8.xslt.xml;

import dev.rail8.xslt.tree.Names;
import dev.rail8.xslt.tree.Tree;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Where XML comes in: a whole input to a tree, text already in UTF-8 to a tree, or a scanner for a reader with its own loop.
 * A parse checks well-formedness to the end of its input and returns a finished tree or throws; a parse that throws
 * releases every byte it charged.
 */
public final class Xml {

    private Xml() { }

    /** Reads {@code src} to its end and returns its tree. Blocks only on {@code src}. */
    public static Tree parse(ByteSource src, Shape shape, ParseEnv env) {
        return run(src, null, 0, 0, shape, env, null);
    }

    /** The same for text already in UTF-8: an encoding declaration is checked and ignored. */
    public static Tree parseText(byte[] utf8, int off, int len, Shape shape, ParseEnv env) {
        return parseText(utf8, off, len, shape, env, null);
    }

    /** The same, the tree given {@code baseUri} as its base URI and no system identifier. */
    public static Tree parseText(byte[] utf8, int off, int len, Shape shape, ParseEnv env, String baseUri) {
        if (off < 0 || len < 0 || off > utf8.length - len) throw new IndexOutOfBoundsException("off and len outside the bytes");
        return run(null, utf8, off, len, shape, env, baseUri);
    }

    /** A scanner for a reader that runs its own loop; the caller closes it. Its tables are charged to the meter. */
    public static XmlScanner scan(ByteSource src, Shape shape, ParseEnv env) {
        Meter m = env.meter();
        Guard g = new Guard(m, env.checkpoint());
        m.charge(XmlScanner.BASE_BYTES);
        XmlScanner s = new XmlScanner();
        try {
            s.start(env.runtime(), shape, env.limits(), g, g, src, g.wrap(src), null, 0, 0, false, false,
                    env.runtime().names().snapshot());
            s.charged += XmlScanner.BASE_BYTES;
            return s;
        } catch (Throwable t) {
            long held = s.charged;
            s.handOver();
            s.closeStream();
            m.release(held + XmlScanner.BASE_BYTES);
            throw t instanceof ParseError e ? s.located(e) : Feed.sneaky(t);
        }
    }

    private static Tree run(ByteSource src, byte[] text, int off, int len, Shape shape, ParseEnv env, String baseUri) {
        XmlRuntime rt = env.runtime();
        Meter m = env.meter();
        Guard g = new Guard(m, env.checkpoint());
        ScratchPool pool = rt.scratch();
        long size = text != null ? len : src.size();
        ScratchPool.Set set = pool.take();
        if (set == null) {
            // its window, too, is sized from the body: no larger than a known body, and it grows as any window does
            int w = size >= 0 ? (int) Math.min(64 << 10, Math.max(size + 1, 256)) : 64 << 10;
            long bytes = XmlScanner.BASE_BYTES + w + TreeWriter.sizedBytes(size);
            m.charge(bytes);
            set = new ScratchPool.Set(true, TreeWriter.sized(size));
            set.scanner.firstWindow = w;
            set.charge = bytes;
        }
        XmlScanner s = set.scanner;
        s.writer = set.writer;
        s.set = set;
        s.guard = g;
        try {
            Names.Snapshot at = rt.names().snapshot();
            s.start(rt, shape, env.limits(), g, g, src, text != null ? null : g.wrap(src), text, off, len, true, true, at);
            s.baseUri = baseUri;
            set.writer.begin(rt, at, s, g, size, shape == Shape.MODULE);
            return TreeBuilder.build(s, shape, env);
        } catch (Throwable t) {
            boolean own = t instanceof ParseError || g.thrown;
            long held = s.charged + set.writer.charged;
            set.writer.charged = 0;
            s.handOver();
            s.closeStream();
            m.release(held + set.charge);
            if (!set.temporary) {
                if (own) {
                    pool.give(set, false);
                } else {
                    pool.drop(set);
                }
            }
            throw t instanceof ParseError e ? s.located(e) : Feed.sneaky(t);
        }
    }

    /** The end of the tree path, called by {@link TreeBuilder#build} once the input is read: the tree finished, the set given back. */
    static Tree finish(XmlScanner s, Shape shape, ParseEnv env) {
        ScratchPool.Set set = s.set;
        ScratchPool pool = env.runtime().scratch();
        boolean keep = !set.temporary && pool.keep(set);
        s.closeStream();
        Tree t = set.writer.finish(s.systemId(), s.baseUri != null ? s.baseUri : s.systemId(), keep, s, shape == Shape.MODULE);
        s.close();
        env.meter().release(set.charge);
        set.charge = 0;
        if (!set.temporary) pool.give(set, keep);
        return t;
    }

    /**
     * The meter, the checkpoint and the stream of one parse, remembering whether one of them threw: an exception of theirs
     * leaves the scratch set reusable, any other drops it.
     */
    static final class Guard implements Meter, Checkpoint {
        private final Meter meter;
        private final Checkpoint checkpoint;
        boolean thrown;

        Guard(Meter meter, Checkpoint checkpoint) {
            this.meter = meter;
            this.checkpoint = checkpoint;
        }

        @Override
        public void charge(long bytes) {
            try {
                meter.charge(bytes);
            } catch (RuntimeException | Error e) {
                thrown = true;
                throw e;
            }
        }

        @Override
        public void release(long bytes) {
            meter.release(bytes);
        }

        @Override
        public void check() {
            try {
                checkpoint.check();
            } catch (RuntimeException | Error e) {
                thrown = true;
                throw e;
            }
        }

        /**
         * {@code src}'s fresh stream, its failures remembered. A read that reports more bytes than it was asked for fails as
         * the stream's own error; a read that returns none calls the checkpoint, so a stream that never delivers can be cancelled.
         */
        InputStream wrap(ByteSource src) {
            InputStream in;
            try {
                in = src.open().get();
            } catch (RuntimeException | Error e) {
                thrown = true;
                throw e;
            }
            return new FilterInputStream(in) {
                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int r;
                    try {
                        r = super.read(b, off, len);
                    } catch (IOException | RuntimeException | Error e) {
                        thrown = true;
                        throw e;
                    }
                    if (r > len || r < -1) {
                        thrown = true;
                        throw new IOException("the stream reported more bytes than it was asked for, or a negative count");
                    }
                    if (r == 0 && len > 0) check();
                    return r;
                }

                @Override
                public int read() throws IOException {
                    try {
                        return super.read();
                    } catch (IOException | RuntimeException | Error e) {
                        thrown = true;
                        throw e;
                    }
                }
            };
        }
    }
}
