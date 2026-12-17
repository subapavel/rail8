package dev.rail8.xslt.bench;

import dev.rail8.api.Envelope;
import dev.rail8.api.Stage;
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
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * S1 and S7's compile of today's stylesheet on the engine and on Saxon-HE side by side, in one fork. Each S1 operation is one
 * message written to the blob store as ingress writes it, transformed, and its result written to the store, as
 * {@link StepBench}'s S1 does. Each S7 operation compiles the invoice stylesheet from its file. Not part of the baselines'
 * report. Its forks have the stack the engine's README asks of its host.
 */
@Fork(value = 2, jvmArgsAppend = {"-Xms2g", "-Xmx2g", "-Xss16m"})
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class EngineStylesheet {

    /** One deployment per thread: the invoice stylesheet compiled by each side, and the body. */
    @State(Scope.Thread)
    public static class Flow {
        @Param({"100000"})
        public long bodyBytes;

        final SaxonXml xml = new SaxonXml();
        final Engine engine = new Engine(Host.sandboxed(), Limits.defaults());
        final Files files = Files.of(Map.of("invoice.xsl", Inputs.INVOICE_TO_PARTNER.getBytes(StandardCharsets.UTF_8)));
        Deployed deployed;
        Buffer body;
        Stage saxon;
        Program program;

        @Setup(Level.Trial)
        public void deploy() {
            deployed = new Deployed();
            body = Buffer.buffer(Inputs.invoice(bodyBytes));
            saxon = deployed.step(xml.steps().getFirst(), "invoice.xsl", Inputs.INVOICE_TO_PARTNER);
            program = compile();
        }

        Program compile() {
            return engine.compile(Source.stylesheet("invoice.xsl", files, Files.none(), Options.defaults()));
        }
    }

    /** S1 on Saxon-HE: today's step. */
    @Benchmark
    public Envelope saxonInvoice(Flow f) {
        return f.saxon.apply(f.deployed.message(f.body), e -> e);
    }

    /** S1 on the engine: the body read from the store, the result serialized and written to the store. */
    @Benchmark
    public Envelope engineInvoice(Flow f) {
        byte[] bytes = f.deployed.message(f.body).body().whole().getBytes();
        ByteArrayOutputStream out = new ByteArrayOutputStream(bytes.length);
        f.program.run(Input.of(() -> new ByteArrayInputStream(bytes), bytes.length, bytes.length),
                Want.serialized(out, Long.MAX_VALUE), Bindings.none());
        return f.deployed.message(Buffer.buffer(out.toByteArray()));
    }

    /** S7 on Saxon-HE: a fresh step factory compiling today's stylesheet from the package. */
    @Benchmark
    public Stage saxonCompile(Flow f) {
        return f.deployed.step(f.xml.steps().getFirst(), "invoice.xsl");
    }

    /** S7 on the engine: today's stylesheet compiled from its file. */
    @Benchmark
    public Program engineCompile(Flow f) {
        return f.compile();
    }
}
