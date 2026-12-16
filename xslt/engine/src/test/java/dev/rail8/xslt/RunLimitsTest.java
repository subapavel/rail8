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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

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
    void aReadThatReturnsAfterLongerThanItsLimitIsLimitIo() {
        FakeClock clock = new FakeClock(Duration.ZERO);
        Duration perRead = Duration.ofSeconds(2);
        Input slow = Input.of(() -> new ByteArrayInputStream("<a>x</a>".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public synchronized int read(byte[] buf, int off, int len) {
                clock.advance(perRead);
                return super.read(buf, off, Math.min(len, 1));
            }
        }, 8, 8);
        Program stalls = compile(engine(clock, Limits.defaults().ioStall(Duration.ofSeconds(1))), "string(/a)");
        assertLimit(runError(stalls, slow), "LIMIT-IO");
        Program waits = compile(engine(clock, Limits.defaults().ioStall(Duration.ofSeconds(3))), "string(/a)");
        assertThat(run(waits, slow)).containsExactly("x");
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

    /** {@code $f} called {@code n + 1} times, each call but the last nested in the one before, its body a few expressions deep. */
    private static final List<String> NESTED_CALLS = List.of(
            "let $f := function($n, $f) { if ($n = 0) then 0 else 1 + $f($n - 1, $f) } return $f(%d, $f)",
            "let $f := function($n, $f) { if ($n = 0) then 0 else (let $x := $f($n - 1, $f) return for $y in $x return $y + 1) }"
                    + " return $f(%d, $f)",
            "let $f := function($n, $f) { if ($n = 0) then () else ($n, $f($n - 1, $f)) } return count($f(%d, $f))",
            "let $f := function($n, $f) { if ($n = 0) then 0 else sum(($f($n - 1, $f), 1)[. > -1]) } return $f(%d, $f)");

    /** What {@code work} returns on a new virtual thread, or what it throws. */
    private static Object onVirtualThread(Supplier<Object> work) throws InterruptedException {
        AtomicReference<Object> out = new AtomicReference<>();
        Thread.ofVirtual().start(() -> out.set(outcome(work))).join();
        return out.get();
    }

    /** What {@code work} returns on a new platform thread of {@code stackBytes} of stack, or what it throws. */
    private static Object onStackOf(long stackBytes, Supplier<Object> work) throws InterruptedException {
        AtomicReference<Object> out = new AtomicReference<>();
        Thread t = new Thread(null, () -> out.set(outcome(work)), "small stack", stackBytes);
        t.start();
        t.join();
        return out.get();
    }

    private static Object outcome(Supplier<Object> work) {
        try {
            return work.get();
        } catch (RuntimeException | Error e) {
            return e;
        }
    }

    @Test
    void callsNestedUpToTheFrameLimitFitTheStackTheHostGivesAVirtualThread() throws InterruptedException {
        // the build runs the tests with the stack the README asks of the engine's host, which a virtual thread has too
        Engine e = engine(new FakeClock(Duration.ZERO), Limits.defaults());
        for (String calls : NESTED_CALLS) {
            Program atTheLimit = compile(e, calls.formatted(Limits.defaults().frames() - 1));
            Program pastIt = compile(e, calls.formatted(Limits.defaults().frames()));
            assertThat(onVirtualThread(() -> run(atTheLimit, Input.absent()))).as(calls).isEqualTo(List.of("4999"));
            Object past = onVirtualThread(() -> run(pastIt, Input.absent()));
            assertThat(past).as(calls).isInstanceOf(RunError.class);
            assertLimit((RunError) past, "LIMIT-FRAMES");
        }
    }

    @Test
    void aStackThatEndsBeforeTheFrameLimitIsLimitFrames() throws InterruptedException {
        Engine e = engine(new FakeClock(Duration.ZERO), Limits.defaults());
        for (String calls : NESTED_CALLS) {
            Program p = compile(e, calls.formatted(Limits.defaults().frames() - 1));
            Object out = onStackOf(256 << 10, () -> run(p, Input.absent()));
            assertThat(out).as(calls).isInstanceOf(RunError.class);
            assertLimit((RunError) out, "LIMIT-FRAMES");
        }
    }

    /** What {@code work} returns when it runs below {@code depth} more Java frames. */
    private static Object below(int depth, Supplier<Object> work) {
        return depth == 0 ? work.get() : below(depth - 1, work);
    }

    @Test
    void aRunThatOutgrowsItsStackLeavesTheEngineAndItsInputReadyForTheNextRun() throws InterruptedException {
        Engine e = engine(new FakeClock(Duration.ZERO), Limits.defaults());
        String xml = "<a>" + "<b/>".repeat(100) + "</a>";
        Program p = compile(e, "let $f := function($n, $f, $d) { if ($n = 0) then count($d//b) else 1 + $f($n - 1, $f, $d) }"
                + " return $f(50, $f, .)");
        Program next = compile(e, "count(//b) + 1");
        int ended = 0;
        int overflowed = 0;
        // each run starts deeper in a small stack, so the stack runs out at each point of a run in turn, its parse of the
        // input among them, until it runs out before the run starts
        for (int depth = 0; ; depth++) {
            int d = depth;
            Input in = document(xml);
            Object out = onStackOf(256 << 10, () -> below(d, () -> run(p, in)));
            if (out instanceof StackOverflowError) break;
            if (out instanceof RunError r) {
                assertLimit(r, "LIMIT-FRAMES");
                overflowed++;
            } else {
                assertThat(out).isEqualTo(List.of("150"));
                ended++;
            }
            assertThat(run(next, in)).isEqualTo(List.of("101"));
            assertThat(run(p, in)).isEqualTo(List.of("150"));
            assertThat(run(next, document(xml))).isEqualTo(List.of("101"));
        }
        assertThat(ended).isPositive();
        assertThat(overflowed).isPositive();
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
    void aLongCompileChecksItsTimeAsItGoesNotOnlyBetweenItsPhases() {
        // each reading of this clock is a second later, as if the compile's work between two readings took that long
        Engine e = engine(new FakeClock(Duration.ofSeconds(1)), Limits.defaults().compileTime(Duration.ofSeconds(30)));
        StringBuilder lets = new StringBuilder("let $v0 := .");
        for (int i = 1; i < 65_535; i++) lets.append(", $v").append(i).append(" := $v").append(i - 1);
        lets.append(" return $v65534");
        BuildError b = catchThrowableOfType(BuildError.class, () -> compile(e, lets.toString()));
        assertThat(b).isNotNull();
        assertThat(b.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, "LIMIT-COMPILE"));
        assertThat(compile(e, "let $v0 := . return $v0")).isNotNull();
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
