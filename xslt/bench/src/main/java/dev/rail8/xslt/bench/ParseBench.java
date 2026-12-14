package dev.rail8.xslt.bench;

import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.steps.xslt.TodayReader;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xml.BenchRuntimes;
import dev.rail8.xslt.xml.ByteSource;
import dev.rail8.xslt.xml.InputLimits;
import dev.rail8.xslt.xml.Meter;
import dev.rail8.xslt.xml.ParseEnv;
import dev.rail8.xslt.xml.Shape;
import dev.rail8.xslt.xml.TreeBuilder;
import dev.rail8.xslt.xml.TreeWriter;
import dev.rail8.xslt.xml.Xml;
import dev.rail8.xslt.xml.XmlRuntime;
import dev.rail8.xslt.xml.XmlScanner;
import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.XdmNode;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import javax.xml.transform.stream.StreamSource;

/**
 * The XML parser against today's reader, in operations per second: {@code jdkSaxNoop} is today's reader with a handler that
 * does nothing, {@code todayTree} today's tree build, {@code scan} the engine's scanner to the end, and {@code tree} the
 * engine's tree. The inputs: P1 a 100 KB invoice, P2 a 100 KB invoice with prefixes, attributes and multi-byte characters,
 * P3 a 20 MB invoice, P4 a 2 KB invoice and P5 a 1 MB invoice whose lines carry 16 KB of base64 each.
 */
@Fork(value = 1, jvmArgsAppend = {"-Xms2g", "-Xmx2g"})
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public class ParseBench {

    /** The body of input {@code name}. */
    static byte[] input(String name) {
        return switch (name) {
            case "P1" -> Inputs.invoice(100_000);
            case "P2" -> Inputs.prefixedInvoice(100_000);
            case "P3" -> Inputs.invoice(20_000_000);
            case "P4" -> Inputs.invoice(2_000);
            case "P5" -> Inputs.attachments(1_000_000);
            default -> throw new IllegalArgumentException(name);
        };
    }

    /** A meter of one thread that only counts, as a step's meter does between its checks. */
    static final class Counter implements Meter {
        long held;

        @Override
        public void charge(long bytes) { held += bytes; }

        @Override
        public void release(long bytes) { held -= bytes; }
    }

    static ByteSource source(byte[] b) {
        return new ByteSource(() -> new ByteArrayInputStream(b), b.length, "urn:bench");
    }

    /** One input, and what each side needs to read it. */
    @State(Scope.Benchmark)
    public static class Input {
        @Param({"P1", "P2", "P3", "P4", "P5"})
        public String input;

        byte[] body;
        Processor processor;
        XmlRuntime runtime;
        InputLimits limits;

        @Setup(Level.Trial)
        public void setUp() {
            body = input(input);
            processor = new SaxonXml().processor();
            runtime = XmlRuntime.create();
            limits = InputLimits.defaults(1L << 30, 1L << 30);
        }
    }

    /** The meter of one benchmark thread. */
    @State(Scope.Thread)
    public static class PerThread {
        final Counter meter = new Counter();
    }

    static int sax(byte[] body) throws IOException, SAXException {
        var r = TodayReader.create();
        DefaultHandler nothing = new DefaultHandler();
        r.setContentHandler(nothing);
        r.parse(new InputSource(new ByteArrayInputStream(body)));
        return body.length;
    }

    static XdmNode today(Processor p, byte[] body) throws SaxonApiException {
        return p.newDocumentBuilder().build(new StreamSource(new ByteArrayInputStream(body)));
    }

    static int scan(XmlRuntime rt, InputLimits l, byte[] body, Meter m) {
        int n = 0;
        try (XmlScanner s = Xml.scan(source(body), Shape.DOCUMENT, new ParseEnv(rt, l, m, () -> { }))) {
            for (int t; (t = s.next()) != XmlScanner.EOF; ) n += t;
        }
        return n;
    }

    static Tree tree(XmlRuntime rt, InputLimits l, byte[] body, Meter m) {
        Tree t = Xml.parse(source(body), Shape.DOCUMENT, new ParseEnv(rt, l, m, () -> { }));
        m.release(t.bytes());
        return t;
    }

    @Benchmark
    public int jdkSaxNoop(Input in) throws IOException, SAXException { return sax(in.body); }

    @Benchmark
    public XdmNode todayTree(Input in) throws SaxonApiException { return today(in.processor, in.body); }

    @Benchmark
    public int scan(Input in, PerThread t) { return scan(in.runtime, in.limits, in.body, t.meter); }

    @Benchmark
    public Tree tree(Input in, PerThread t) { return tree(in.runtime, in.limits, in.body, t.meter); }

    /** {@code tree} on P1 in a fork whose warm-up first ran the scanner and {@code subtree} over P1 and P2. */
    @State(Scope.Benchmark)
    public static class AfterScan {
        byte[] p1;
        XmlRuntime runtime;
        InputLimits limits;

        @Setup(Level.Trial)
        public void setUp() {
            p1 = input("P1");
            byte[] p2 = input("P2");
            runtime = XmlRuntime.create();
            limits = InputLimits.defaults(1L << 30, 1L << 30);
            Counter m = new Counter();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            long sink = 0;
            while (System.nanoTime() < until) {
                for (byte[] b : new byte[][] {p1, p2}) {
                    sink += scan(runtime, limits, b, m);
                    try (XmlScanner s = Xml.scan(source(b), Shape.DOCUMENT, new ParseEnv(runtime, limits, m, () -> { }))) {
                        int starts = 0;
                        for (int t; (t = s.next()) != XmlScanner.EOF; ) {
                            if (t == XmlScanner.START && s.depth() == 3 && starts++ % 16 == 0) {
                                TreeWriter w = TreeWriter.fresh(runtime, runtime.names().snapshot(), 64, m);
                                TreeBuilder.subtree(s, w);
                                Tree t2 = w.finish("urn:bench");
                                sink += t2.nodes;
                                m.release(t2.bytes());
                            }
                        }
                    }
                }
            }
            if (sink == 42) System.out.print("");
        }
    }

    @Benchmark
    public Tree treeAfterScan(AfterScan in, PerThread t) { return tree(in.runtime, in.limits, in.p1, t.meter); }

    /** P1 and P4 with a pool of no sets: every parse takes a temporary set. */
    @State(Scope.Benchmark)
    public static class NoPool {
        @Param({"P1", "P4"})
        public String input;

        byte[] body;
        XmlRuntime runtime;
        InputLimits limits;

        @Setup(Level.Trial)
        public void setUp() {
            body = input(input);
            runtime = BenchRuntimes.pool(0x5eedL, 0xfeedL, 0);
            limits = InputLimits.defaults(1L << 30, 1L << 30);
        }
    }

    @Benchmark
    public Tree treeNoPool(NoPool in, PerThread t) { return tree(in.runtime, in.limits, in.body, t.meter); }

    /** P4 in a pool of one set, after the set has read P3 before each P4. */
    @State(Scope.Thread)
    public static class SmallAfterLarge {
        byte[] p3;
        byte[] p4;
        XmlRuntime runtime;
        InputLimits limits;
        final Counter meter = new Counter();

        @Setup(Level.Trial)
        public void setUp() {
            p3 = input("P3");
            p4 = input("P4");
            runtime = BenchRuntimes.pool(0x5eedL, 0xfeedL, 1);
            limits = InputLimits.defaults(1L << 30, 1L << 30);
        }

        @Setup(Level.Invocation)
        public void large() { tree(runtime, limits, p3, meter); }
    }

    @Benchmark
    public Tree treeSmallAfterLarge(SmallAfterLarge in) { return tree(in.runtime, in.limits, in.p4, in.meter); }

    /**
     * The control of {@link #treeSmallAfterLarge}: P3 is read before each P4 as there, but through a runtime of its own, so
     * the caches are as cold and the pool that reads P4 is untouched.
     */
    @State(Scope.Thread)
    public static class SmallAfterLargeElsewhere {
        byte[] p3;
        byte[] p4;
        XmlRuntime runtime;
        XmlRuntime other;
        InputLimits limits;
        final Counter meter = new Counter();

        @Setup(Level.Trial)
        public void setUp() {
            p3 = input("P3");
            p4 = input("P4");
            runtime = BenchRuntimes.pool(0x5eedL, 0xfeedL, 1);
            other = BenchRuntimes.pool(0x5eedL, 0xfeedL, 1);
            limits = InputLimits.defaults(1L << 30, 1L << 30);
        }

        @Setup(Level.Invocation)
        public void large() { tree(other, limits, p3, meter); }
    }

    @Benchmark
    public Tree treeSmallAfterLargeElsewhere(SmallAfterLargeElsewhere in) {
        return tree(in.runtime, in.limits, in.p4, in.meter);
    }

    /** P4 read by the JDK's reader and by today's tree build, each after it has read P3 before each P4. */
    public abstract static class ReferenceSmallAfterLarge {
        byte[] p3;
        byte[] p4;
        Processor processor;

        @Setup(Level.Trial)
        public void setUp() {
            p3 = input("P3");
            p4 = input("P4");
            processor = new SaxonXml().processor();
        }
    }

    /** The JDK's reader of {@link ReferenceSmallAfterLarge}, which reads P3 before each P4. */
    @State(Scope.Thread)
    public static class JdkSmallAfterLarge extends ReferenceSmallAfterLarge {
        @Setup(Level.Invocation)
        public void large() throws IOException, SAXException { sax(p3); }
    }

    /** Today's tree build of {@link ReferenceSmallAfterLarge}, which builds P3 before each P4. */
    @State(Scope.Thread)
    public static class TodaySmallAfterLarge extends ReferenceSmallAfterLarge {
        @Setup(Level.Invocation)
        public void large() throws SaxonApiException { today(processor, p3); }
    }

    @Benchmark
    public int jdkSaxNoopSmallAfterLarge(JdkSmallAfterLarge in) throws IOException, SAXException { return sax(in.p4); }

    @Benchmark
    public XdmNode todayTreeSmallAfterLarge(TodaySmallAfterLarge in) throws SaxonApiException {
        return today(in.processor, in.p4);
    }

    /** The pool shared: as many benchmark threads as processors, on P1 and P4. */
    @State(Scope.Benchmark)
    public static class Shared {
        @Param({"P1", "P4"})
        public String input;

        byte[] body;
        Processor processor;
        XmlRuntime runtime;
        InputLimits limits;

        @Setup(Level.Trial)
        public void setUp() {
            body = input(input);
            processor = new SaxonXml().processor();
            runtime = XmlRuntime.create();
            limits = InputLimits.defaults(1L << 30, 1L << 30);
        }
    }

    @Benchmark
    @Threads(Threads.MAX)
    public Tree threadsTree(Shared in, PerThread t) { return tree(in.runtime, in.limits, in.body, t.meter); }

    @Benchmark
    @Threads(Threads.MAX)
    public int threadsJdkSaxNoop(Shared in) throws IOException, SAXException { return sax(in.body); }

    @Benchmark
    @Threads(Threads.MAX)
    public XdmNode threadsTodayTree(Shared in) throws SaxonApiException { return today(in.processor, in.body); }
}
