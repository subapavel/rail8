package dev.rail8.xslt.xml;

/** Runtimes the parse benchmarks need that the engine does not make public: a scratch pool of a given number of sets. */
public final class BenchRuntimes {

    private BenchRuntimes() { }

    /** A runtime with the engine's bounds and a pool of {@code sets} sets, 64 MiB and sets of at most 4 MiB. */
    public static XmlRuntime pool(long key0, long key1, int sets) {
        return new XmlRuntime(key0, key1, new dev.rail8.xslt.tree.Names(key0, key1),
                new ScratchPool(sets, 64L << 20, 4L << 20), XmlRuntime.Bounds.FIXED);
    }
}
