package dev.rail8.xslt.bench;

import dev.rail8.api.Envelope;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * S2's first message after deploy: in a fresh JVM, the flow's step compiled and its conditions prepared, then one message
 * through the five conditions and the step, timed once. Each fork is one deploy.
 */
@Fork(value = 10, jvmArgsAppend = {"-Xms2g", "-Xmx2g"})
@Warmup(iterations = 0)
@Measurement(iterations = 1)
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class FirstMessageBench {

    @Benchmark
    public Envelope s2FirstMessageAfterDeploy(StepBench.Routed r) {
        Envelope e = r.flow.deployed.message(r.flow.body);
        for (Predicate<Envelope> c : r.flow.conditions) {
            if (c.test(e)) return r.flow.invoice.apply(e, x -> x);
        }
        throw new IllegalStateException("no condition held");
    }
}
