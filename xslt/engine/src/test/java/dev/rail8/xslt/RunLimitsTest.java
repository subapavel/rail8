package dev.rail8.xslt;

import org.junit.jupiter.api.Test;

import javax.xml.namespace.QName;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** Each run limit ends a run with its own code, on a fake clock; a run inside its limits ends normally. */
class RunLimitsTest {

    /** A clock that moves only when told to, or by a step on every reading. */
    private static final class FakeClock implements InstantSource {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");
        private final Duration step;

        FakeClock(Duration step) { this.step = step; }

        void advance(Duration d) { now = now.plus(d); }

        @Override
        public Instant instant() {
            Instant t = now;
            now = now.plus(step);
            return t;
        }
    }

    private static Engine engine(InstantSource clock, Limits limits) {
        return new Engine(new Host(clock, ZoneOffset.UTC, Diagnostics.discard()), limits);
    }

    private static Program compile(Engine engine, String text) {
        return engine.compile(Source.xpath(text, Map.of(), Files.none(), Options.defaults()));
    }

    private static List<String> run(Program p, Input input) {
        return p.run(input, Want.strings(10), Bindings.none());
    }

    private static RunError runError(Program p, Input input) {
        return catchThrowableOfType(RunError.class, () -> run(p, input));
    }

    private static void assertLimit(RunError e, String code) {
        assertThat(e).isNotNull();
        assertThat(e.kind()).isEqualTo(RunError.Kind.LIMIT);
        assertThat(e.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, code));
    }

    private static Input document(String xml) {
        byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        return Input.of(() -> new ByteArrayInputStream(b), b.length, b.length);
    }

    @Test
    void aRunPastItsFuelIsLimitFuel() {
        Engine e = engine(new FakeClock(Duration.ZERO), Limits.defaults().fuel(10_000));
        assertLimit(runError(compile(e, "sum(for $i in 1 to 100000 return $i)"), Input.absent()), "LIMIT-FUEL");
        assertThat(run(compile(e, "sum(for $i in 1 to 100 return $i)"), Input.absent())).containsExactly("5050");
    }

    @Test
    void aRunPastItsDeadlineIsLimitTime() {
        FakeClock clock = new FakeClock(Duration.ofSeconds(1));
        Engine e = engine(clock, Limits.defaults());
        assertLimit(runError(compile(e, "sum(for $i in 1 to 10000000 return $i)"), Input.absent()), "LIMIT-TIME");
    }

    @Test
    void timeBlockedOnTheInputStreamIsNotCountedAgainstTheDeadline() {
        FakeClock clock = new FakeClock(Duration.ZERO);
        byte[] b = "<a>x</a>".getBytes(StandardCharsets.UTF_8);
        Input slow = Input.of(() -> new InputStream() {
            private final InputStream in = new ByteArrayInputStream(b);

            @Override
            public int read() throws IOException {
                clock.advance(Duration.ofSeconds(30));
                return in.read();
            }

            @Override
            public int read(byte[] buf, int off, int len) throws IOException {
                clock.advance(Duration.ofSeconds(30));
                return in.read(buf, off, Math.min(len, 1));
            }
        }, b.length, b.length);
        Program p = compile(engine(clock, Limits.defaults()), "(string(/a), sum(for $i in 1 to 1000000 return $i))");
        assertThat(run(p, slow)).containsExactly("x", "500000500000");
    }

    @Test
    void aReadOfTheInputThatStallsIsLimitIo() {
        Input stalled = Input.of(() -> new InputStream() {
            @Override
            public int read() throws IOException { throw new InterruptedIOException("the read timed out"); }
        }, -1, 1 << 20);
        assertLimit(runError(compile(engine(new FakeClock(Duration.ZERO), Limits.defaults()), "/a"), stalled), "LIMIT-IO");
    }

    @Test
    void callsNestedPastTheFrameLimitAreLimitFrames() {
        Engine e = engine(new FakeClock(Duration.ZERO), Limits.defaults().frames(50));
        String nested = "let $f := function($n, $f) { if ($n = 0) then 0 else 1 + $f($n - 1, $f) } return $f(%d, $f)";
        assertLimit(runError(compile(e, nested.formatted(100)), Input.absent()), "LIMIT-FRAMES");
        assertThat(run(compile(e, nested.formatted(40)), Input.absent())).containsExactly("40");
        String tail = "let $f := function($n, $f) { if ($n = 0) then 'done' else $f($n - 1, $f) } return $f(100000, $f)";
        assertThat(run(compile(e, tail), Input.absent())).containsExactly("done");
    }

    @Test
    void aStackThatEndsBeforeTheFrameLimitIsLimitFrames() throws InterruptedException {
        Engine e = engine(new FakeClock(Duration.ZERO), Limits.defaults());
        Program p = compile(e, "let $f := function($n, $f) { if ($n = 0) then 0 else 1 + $f($n - 1, $f) } return $f(4999, $f)");
        RunError[] error = new RunError[1];
        Thread t = new Thread(null, () -> error[0] = runError(p, Input.absent()), "small stack", 256 << 10);
        t.start();
        t.join();
        assertLimit(error[0], "LIMIT-FRAMES");
    }

    @Test
    void aRunThatBuildsPastItsLimitIsLimitBuilt() {
        Engine e = engine(new FakeClock(Duration.ZERO), Limits.defaults().builtBytes(10_000));
        assertLimit(runError(compile(e, "string-length(string-join(for $i in 1 to 10000 return 'abcdef'))"), Input.absent()),
                "LIMIT-BUILT");
        assertThat(run(compile(e, "string-length(string-join(for $i in 1 to 10 return 'abcdef'))"), Input.absent()))
                .containsExactly("60");
    }

    @Test
    void aTreePastTheBuiltLimitIsLimitBuilt() {
        Engine e = engine(new FakeClock(Duration.ZERO), Limits.defaults().builtBytes(10_000));
        assertLimit(runError(compile(e, "count(//b)"), document("<a>" + "<b/>".repeat(100_000) + "</a>")), "LIMIT-BUILT");
    }

    @Test
    void anInterruptEndsTheRunAsCancelledAndTheFlagStaysSet() {
        Program p = compile(engine(new FakeClock(Duration.ZERO), Limits.defaults()), "sum(for $i in 1 to 10000000 return $i)");
        Thread.currentThread().interrupt();
        try {
            assertLimit(runError(p, Input.absent()), "CANCELLED");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void anInterruptEndsACompileAsCancelled() {
        Engine e = engine(new FakeClock(Duration.ZERO), Limits.defaults());
        Thread.currentThread().interrupt();
        try {
            BuildError b = catchThrowableOfType(BuildError.class, () -> compile(e, "1 + 1"));
            assertThat(b.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, "CANCELLED"));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aCompilePastItsTimeIsLimitCompile() {
        Engine e = engine(new FakeClock(Duration.ofSeconds(1)), Limits.defaults().compileTime(Duration.ofMillis(500)));
        BuildError b = catchThrowableOfType(BuildError.class, () -> compile(e, "1 + 1"));
        assertThat(b.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, "LIMIT-COMPILE"));
        assertThat(b.where()).isPresent();
    }

    @Test
    void anInputThatIsNotWellFormedIsAnInputError() {
        RunError e = runError(compile(engine(new FakeClock(Duration.ZERO), Limits.defaults()), "/a"), document("<a>"));
        assertThat(e.kind()).isEqualTo(RunError.Kind.INPUT);
        assertThat(e.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, "INPUT"));
    }

    @Test
    void theFuelARunSpendsDependsOnlyOnItsInputs() {
        Engine e = engine(new FakeClock(Duration.ZERO), Limits.defaults().fuel(1_000));
        Program p = compile(e, "count(//b[@x = 1])");
        Input in = document("<a>" + "<b x='1'/>".repeat(300) + "</a>");
        RunError first = runError(p, in);
        RunError second = runError(p, in);
        assertLimit(first, "LIMIT-FUEL");
        assertLimit(second, "LIMIT-FUEL");
        assertThat(run(compile(engine(new FakeClock(Duration.ZERO), Limits.defaults()), "count(//b[@x = 1])"), in))
                .containsExactly("300");
    }
}
