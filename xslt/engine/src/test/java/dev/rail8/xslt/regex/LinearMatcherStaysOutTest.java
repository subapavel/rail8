package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReferenceArray;
import org.junit.jupiter.api.Test;

/**
 * On a pattern that can have automata the linear matcher runs only for groups, also while another thread builds them:
 * calls that need the automata wait for the build, which runs once; when the build ends without a result, by its meter
 * or by another error, a waiting call takes it over; a waiting call that is interrupted ends with its meter's error.
 */
class LinearMatcherStaysOutTest {

    /** A linear pattern that is not plain, so every call needs its automata, whose build takes several chunks. */
    private static final String PATTERN = "[a-z]*a(?:[a-z]|[a-z]|[a-z]|[a-z]){8}(?:x?)*";
    private static final String YES = "zzzabcdefghi";
    private static final String NO = "zzzbbbbbbbbbbb";
    private static final int WAITERS = 64;

    /** What the builder's meter does once the waiters wait: go on, throw for the meter, or throw another error. */
    private enum End { GO_ON, METER, ERROR }

    /** An error that is not the meter's. */
    private static final class Broken extends Error {
        private static final long serialVersionUID = 1L;

        Broken() { super("not the meter's", null, false, false); }
    }

    /** A meter that throws when its thread was interrupted, as the engine's does. */
    private static final class Interruptible extends Probe.Counting {
        @Override
        public void charge(long units) {
            if (Thread.currentThread().isInterrupted()) throw new Probe.Stop();
            super.charge(units);
        }
    }

    /** One call's answers and the counters of its run. */
    private record Answer(boolean matches, boolean found, long pike, boolean expected) {}

    private static Answer call(Regex r, String subject, Meter meter) {
        RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
        boolean m = r.matches(subject, run);
        boolean found = r.scan(subject, false, run).next();
        return new Answer(m, found, run.pikeMatches + run.pikeLocates, subject.equals(YES));
    }

    private static void waitFor(Regex r, int waits, List<Future<Answer>> calls) {
        while (r.waits.get() < waits) {
            for (Future<Answer> f : calls) {
                if (f.isDone()) throw new AssertionError("a call ended while the build was held: " + state(f));
            }
            Thread.onSpinWait();
        }
    }

    private static String state(Future<Answer> f) {
        try {
            return String.valueOf(f.get());
        } catch (InterruptedException | ExecutionException e) {
            return e.toString();
        }
    }

    /**
     * Holds the first build open in its meter until {@link #WAITERS} calls wait for it, interrupting one of them when
     * {@code interrupt}, then ends it as {@code end} says.
     */
    private static void held(End end, boolean interrupt) throws Exception {
        Regex r = new Regexes(RegexLimits.defaults()).computed(PATTERN, "", Dialect.XPATH, Probe.FREE);
        CountDownLatch go = new CountDownLatch(1);
        Meter builder = units -> {
            if (!r.building()) return;
            try {
                go.await();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            if (end == End.METER) throw new Probe.Stop();
            if (end == End.ERROR) throw new Broken();
        };
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                Future<Answer> first = pool.submit(() -> call(r, YES, builder));
                while (!r.building()) {
                    if (first.isDone()) throw new AssertionError("the build ended unheld: " + state(first));
                    Thread.onSpinWait();
                }
                List<Future<Answer>> calls = new ArrayList<>();
                AtomicReferenceArray<Thread> threads = new AtomicReferenceArray<>(WAITERS);
                for (int i = 0; i < WAITERS; i++) {
                    String subject = i % 2 == 0 ? YES : NO;
                    int k = i;
                    calls.add(pool.submit(() -> {
                        threads.set(k, Thread.currentThread());
                        return call(r, subject, new Interruptible());
                    }));
                }
                waitFor(r, WAITERS, calls);
                Future<Answer> interrupted = null;
                if (interrupt) {
                    // the call waits to enter the build's monitor; an interrupt does not end that wait
                    Thread waiting = threads.get(0);
                    while (waiting.getState() != Thread.State.BLOCKED) {
                        if (calls.getFirst().isDone()) throw new AssertionError("ended: " + state(calls.getFirst()));
                        Thread.onSpinWait();
                    }
                    waiting.interrupt();
                    interrupted = calls.removeFirst();
                    assertThat(interrupted.isDone()).isFalse();
                    assertThat(r.building()).isTrue();
                }
                go.countDown();
                if (interrupted != null) assertThatThrownBy(interrupted::get).hasCauseInstanceOf(Probe.Stop.class);
                if (end == End.GO_ON) {
                    assertThat(first.get()).isEqualTo(new Answer(true, true, 0, true));
                } else {
                    assertThatThrownBy(first::get).hasCauseInstanceOf(end == End.METER ? Probe.Stop.class : Broken.class);
                }
                for (Future<Answer> f : calls) {
                    Answer a = f.get();
                    assertThat(a.pike()).as("the linear matcher answered").isZero();
                    assertThat(a.matches()).isEqualTo(a.found()).isEqualTo(a.expected());
                }
            } finally {
                // a failed check must not leave the build held, or the pool would wait for it forever
                go.countDown();
            }
        }
        assertThat(r.builds.get()).as("built once").isOne();
        assertThat(r.automata.forward()).isNotNull();
        assertThat(r.building()).isFalse();
    }

    @Test
    void callsWaitForTheBuildUnderWayAndAnswerFromTheAutomata() throws Exception {
        held(End.GO_ON, false);
    }

    @Test
    void aBuildItsMeterEndsIsTakenOverByAWaitingCall() throws Exception {
        held(End.METER, false);
    }

    @Test
    void aBuildAnotherErrorEndsIsTakenOverByAWaitingCall() throws Exception {
        held(End.ERROR, false);
    }

    @Test
    void anInterruptedWaitingCallEndsWithItsMetersErrorWhenTheBuildEndsAndTheOthersAnswer() throws Exception {
        held(End.GO_ON, true);
    }

    @Test
    void thePlainPatternsLinearMatcherTakesOnlyGroups() throws RegexError {
        Regex r = new Regexes(RegexLimits.defaults()).computed("([a-z]+)@([a-z]+)\\.com", "", Dialect.XPATH, Probe.FREE);
        String subject = "me@example.com, " + "q".repeat(5_000) + "@x.com, " + "(x+x+)+y";
        long pike = 0;
        for (int i = 0; i < 2 * Regex.BUILD_AT; i++) {
            RegexRun run = Probe.run();
            r.matches(subject, run);
            Scan s = r.scan(subject, true, run);
            while (s.next()) {
                // every match and its groups
            }
            pike += run.pikeMatches + run.pikeLocates;
        }
        assertThat(pike).isZero();
        assertThat(r.builds.get()).isOne();
    }
}
