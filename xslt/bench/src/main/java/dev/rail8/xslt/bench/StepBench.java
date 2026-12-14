package dev.rail8.xslt.bench;

import dev.rail8.api.Envelope;
import dev.rail8.api.Stage;
import dev.rail8.api.StepFactory;
import dev.rail8.steps.xslt.SaxonXml;
import io.vertx.core.buffer.Buffer;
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
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.BenchmarkParams;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Today's {@code xslt} step and {@code xpath} conditions on Saxon-HE, as a flow runs them: each operation is one message,
 * written to the blob store as ingress writes it, then evaluated. The write is part of every operation; {@link #ingressOnly}
 * measures it alone.
 */
@Fork(value = 2, jvmArgsAppend = {"-Xms2g", "-Xmx2g"})
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class StepBench {

    /** One step's factory and its compiled stylesheets, shared by every thread as one node shares them. */
    @State(Scope.Benchmark)
    public static class Node {
        final SaxonXml xml = new SaxonXml();
        final StepFactory factory = xml.steps().getFirst();
    }

    /** One thread's deployment: its stages, conditions and inputs. */
    @State(Scope.Thread)
    public static class Flow {
        /** The body's size in bytes; S1 and S8 run at 100 KB only. */
        @Param({"100000"})
        public long bodyBytes;

        Deployed deployed;
        Buffer body;
        Stage invoice;
        Stage accumulator;
        Stage iterate;
        Stage fork;
        List<Predicate<Envelope>> conditions;

        @Setup(Level.Trial)
        public void deploy(Node node) {
            deployed = new Deployed();
            body = Buffer.buffer(Inputs.invoice(bodyBytes));
            invoice = deployed.step(node.factory, "invoice.xsl", Inputs.INVOICE_TO_PARTNER);
            accumulator = deployed.step(node.factory, "accumulator.xsl", Inputs.SHAPE_ACCUMULATOR);
            iterate = deployed.step(node.factory, "iterate.xsl", Inputs.SHAPE_ITERATE);
            fork = deployed.step(node.factory, "fork.xsl", Inputs.SHAPE_FORK);
            conditions = Arrays.stream(Inputs.CONDITIONS).map(c -> deployed.condition(node.xml, c)).toList();
        }
    }

    /** The cost every operation here carries: writing the message's body to the store. */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    public Envelope ingressOnly(Flow f) {
        return f.deployed.message(f.body);
    }

    /** S1: the invoice-to-partner stylesheet over a 100 KB invoice. */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    public Envelope s1Invoice(Flow f) {
        return f.invoice.apply(f.deployed.message(f.body), e -> e);
    }

    /** S8's fork: records its peak heap when the trial ends, with the size of one body, as S3 does. */
    @State(Scope.Benchmark)
    public static class Shapes {
        @TearDown(Level.Trial)
        public void peak(BenchmarkParams params) {
            ProcessorBench.peak(params.getBenchmark(), Inputs.invoice(Long.parseLong(params.getParam("bodyBytes"))).length);
        }
    }

    /** S8: three shapes a streaming processor runs in one pass, eight messages at a time: messages per second of all eight. */
    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @OutputTimeUnit(TimeUnit.SECONDS)
    @Threads(8)
    public Envelope s8Accumulator(Flow f, Shapes s) {
        return f.accumulator.apply(f.deployed.message(f.body), e -> e);
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @OutputTimeUnit(TimeUnit.SECONDS)
    @Threads(8)
    public Envelope s8Iterate(Flow f, Shapes s) {
        return f.iterate.apply(f.deployed.message(f.body), e -> e);
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @OutputTimeUnit(TimeUnit.SECONDS)
    @Threads(8)
    public Envelope s8Fork(Flow f, Shapes s) {
        return f.fork.apply(f.deployed.message(f.body), e -> e);
    }

    /** S2: the conditions a route evaluates, at a small and a large body, with their latency percentiles. */
    @State(Scope.Thread)
    public static class Routed {
        @Param({"2000", "100000"})
        public long bodyBytes;

        Flow flow = new Flow();

        @Setup(Level.Trial)
        public void deploy(Node node) {
            flow.bodyBytes = bodyBytes;
            flow.deploy(node);
        }
    }

    /** S2a: five conditions, the last one true, then the step. */
    @Benchmark
    @BenchmarkMode(Mode.SampleTime)
    public Envelope s2FiveConditionsThenStep(Routed r) {
        Envelope e = r.flow.deployed.message(r.flow.body);
        for (Predicate<Envelope> c : r.flow.conditions) {
            if (c.test(e)) return r.flow.invoice.apply(e, x -> x);
        }
        throw new IllegalStateException("no condition held");
    }

    /** S2b: one condition on its own. */
    @Benchmark
    @BenchmarkMode(Mode.SampleTime)
    public boolean s2OneCondition(Routed r) {
        return r.flow.conditions.getLast().test(r.flow.deployed.message(r.flow.body));
    }
}
