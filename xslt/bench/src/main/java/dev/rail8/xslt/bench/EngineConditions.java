package dev.rail8.xslt.bench;

import dev.rail8.api.Envelope;
import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.xslt.Bindings;
import dev.rail8.xslt.Engine;
import dev.rail8.xslt.Files;
import dev.rail8.xslt.Host;
import dev.rail8.xslt.Input;
import dev.rail8.xslt.Limits;
import dev.rail8.xslt.Options;
import dev.rail8.xslt.Program;
import dev.rail8.xslt.Source;
import dev.rail8.xslt.Want;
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
import org.openjdk.jmh.annotations.Warmup;

import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * S2's conditions on the engine and on Saxon-HE side by side, in one fork: each operation is one message written to the
 * blob store as ingress writes it, its body parsed, and the conditions evaluated on it, as {@link StepBench}'s S2 does.
 * The five conditions run without the step, which the engine cannot run yet. Not part of the baselines' report. Its
 * forks have the stack the engine's README asks of its host.
 */
@Fork(value = 2, jvmArgsAppend = {"-Xms2g", "-Xmx2g", "-Xss16m"})
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class EngineConditions {

    /** One deployment per thread: the conditions compiled by each side, and the body. */
    @State(Scope.Thread)
    public static class Routed {
        @Param({"2000", "100000"})
        public long bodyBytes;

        Deployed deployed;
        Buffer body;
        List<Predicate<Envelope>> saxon;
        List<Program> engine;

        @Setup(Level.Trial)
        public void deploy() {
            deployed = new Deployed();
            body = Buffer.buffer(Inputs.invoice(bodyBytes));
            SaxonXml xml = new SaxonXml();
            saxon = Arrays.stream(Inputs.CONDITIONS).map(c -> deployed.condition(xml, c)).toList();
            Engine e = new Engine(Host.sandboxed(), Limits.defaults());
            engine = Arrays.stream(Inputs.CONDITIONS)
                    .map(c -> e.compile(Source.xpath(c, Map.of(), Files.none(), Options.defaults()))).toList();
        }
    }

    /** The message's body as the engine's input, read from the store as Saxon's side reads it. */
    private static Input input(Envelope m) {
        byte[] bytes = m.body().whole().getBytes();
        return Input.of(() -> new ByteArrayInputStream(bytes), bytes.length, bytes.length);
    }

    /** S2b on Saxon-HE: one condition on its own. */
    @Benchmark
    @BenchmarkMode(Mode.SampleTime)
    public boolean saxonOneCondition(Routed r) {
        return r.saxon.getLast().test(r.deployed.message(r.body));
    }

    /** S2b on the engine: one condition on its own. */
    @Benchmark
    @BenchmarkMode(Mode.SampleTime)
    public boolean engineOneCondition(Routed r) {
        return r.engine.getLast().run(input(r.deployed.message(r.body)), Want.truth(), Bindings.none());
    }

    /** S2a's conditions on Saxon-HE, the last one true, without the step. */
    @Benchmark
    @BenchmarkMode(Mode.SampleTime)
    public boolean saxonFiveConditions(Routed r) {
        Envelope m = r.deployed.message(r.body);
        for (Predicate<Envelope> c : r.saxon) {
            if (c.test(m)) return true;
        }
        throw new IllegalStateException("no condition held");
    }

    /** S2a's conditions on the engine, the last one true, without the step: the body parsed once for all five. */
    @Benchmark
    @BenchmarkMode(Mode.SampleTime)
    public boolean engineFiveConditions(Routed r) {
        Input in = input(r.deployed.message(r.body));
        for (Program p : r.engine) {
            if (p.run(in, Want.truth(), Bindings.none())) return true;
        }
        throw new IllegalStateException("no condition held");
    }
}
