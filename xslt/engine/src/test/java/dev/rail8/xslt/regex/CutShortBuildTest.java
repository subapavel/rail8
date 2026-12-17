package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * A build that the use counter started and that is cut short at any of its points (at the call into the build, before
 * it, inside it by the meter and by another error, between the build and the publication, inside the publication,
 * after it) while 64 calls wait for it: every waiting call answers from automata, the pattern is built at most once
 * more, the build's field is clear once no build is under way, and the cache's audit passes. After a cut at the call
 * into the build with no call waiting, a later call of the use counter starts the build.
 */
class CutShortBuildTest {

    /** Linear and not plain, so every call needs its automata, whose build takes several chunks of work. */
    private static final String PATTERN = "[a-z]*a(?:[a-z]|[a-z]|[a-z]|[a-z]){8}(?:x?)*";
    private static final String YES = "zzzabcdefghi";
    private static final String NO = "zzzbbbbbbbbbbb";
    private static final int WAITERS = 64;
    /** The points a test meter cuts at: by the meter's error, and by another error. */
    private static final int METER = -1;
    private static final int ERROR = -2;

    /** An error that is not the meter's. */
    private static final class Broken extends Error {
        private static final long serialVersionUID = 1L;

        Broken() { super("not the meter's", null, false, false); }
    }

    private static void usesUpTo(Regex r, int uses) throws ReflectiveOperationException {
        Field f = Regex.class.getDeclaredField("uses");
        f.setAccessible(true);
        f.setInt(r, uses);
    }

    private record Answer(boolean matches, long pike, boolean expected) {}

    private static Answer call(Regex r, String subject) {
        RegexRun run = Probe.run();
        boolean m = r.matches(subject, run);
        return new Answer(m, run.pikeMatches + run.pikeLocates, subject.equals(YES));
    }

    private static String state(Future<?> f) {
        try {
            return String.valueOf(f.get());
        } catch (InterruptedException | ExecutionException e) {
            return e.toString();
        }
    }

    /** Holds the build at {@code point} until the waiters wait, then cuts it there. */
    private static void cutAt(int point) throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        AtomicBoolean once = new AtomicBoolean(true);
        int holdAt = point < 0 ? 51 : point;
        Regexes regexes = Caches.make(RegexLimits.defaults(), -1L, p -> {
            if (p != holdAt || !once.compareAndSet(true, false)) return;
            held.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            if (point >= 0) throw new Caches.Cut(point);
        });
        Regex r = regexes.computed(PATTERN, "", Dialect.XPATH, Probe.FREE);
        usesUpTo(r, Regex.BUILD_AT - 1);
        // the builder's meter cuts the build inside it, once the hold is over
        Meter builder = units -> {
            if (point >= 0 || !r.building() || once.get()) return;
            if (point == METER) throw new Probe.Stop();
            throw new Broken();
        };
        String what = "cut at " + point;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                Future<Boolean> build = pool.submit(() -> r.matches(YES, new RegexRun(RegexLimits.defaults(), builder)));
                held.await();
                List<Future<Answer>> calls = new ArrayList<>();
                for (int i = 0; i < WAITERS; i++) {
                    String subject = i % 2 == 0 ? YES : NO;
                    calls.add(pool.submit(() -> call(r, subject)));
                }
                // every call waits for the build, or answered from what it published
                while (true) {
                    int done = 0;
                    for (Future<Answer> f : calls) if (f.isDone()) done++;
                    if (r.waits.get() + done >= WAITERS) break;
                    Thread.onSpinWait();
                }
                go.countDown();
                try {
                    build.get();
                    throw new AssertionError(what + ": the build was not cut");
                } catch (ExecutionException e) {
                    Class<?> cut = point == METER ? Probe.Stop.class : point == ERROR ? Broken.class : Caches.Cut.class;
                    assertThat(e.getCause()).as(what).isInstanceOf(cut);
                }
                for (Future<Answer> f : calls) {
                    Answer a = f.get();
                    assertThat(a.pike()).as(what + ": answered from automata " + state(f)).isZero();
                    assertThat(a.matches()).as(what).isEqualTo(a.expected());
                }
            } finally {
                go.countDown();
            }
        }
        assertThat(r.builds.get()).as(what + ": built at most once more").isLessThanOrEqualTo(2);
        assertThat(r.automata).as(what).isNotNull();
        assertThat(r.building()).as(what).isFalse();
        // a call that enters the cache repairs what a cut publication left
        regexes.bytes();
        assertThat(regexes.audit()).as(what).isNull();
    }

    @Test
    void atTheCallIntoTheBuild() throws Exception {
        cutAt(50);
    }

    @Test
    void beforeTheBuild() throws Exception {
        cutAt(51);
    }

    @Test
    void insideItByTheMeter() throws Exception {
        cutAt(METER);
    }

    @Test
    void insideItByAnotherError() throws Exception {
        cutAt(ERROR);
    }

    @Test
    void betweenTheBuildAndThePublication() throws Exception {
        cutAt(52);
    }

    @Test
    void insideThePublication() throws Exception {
        cutAt(21);
    }

    @Test
    void afterThePublication() throws Exception {
        cutAt(53);
    }

    @Test
    void afterACutAtTheCallIntoTheBuildALaterCallOfTheUseCounterBuilds() throws Exception {
        AtomicBoolean once = new AtomicBoolean(true);
        Regexes regexes = Caches.make(RegexLimits.defaults(), -1L, p -> {
            if (p == 50 && once.compareAndSet(true, false)) throw new Caches.Cut(p);
        });
        Regex r = regexes.computed("[a-z]*a[a-z]{10}", "", Dialect.XPATH, Probe.FREE);
        assertThat(r.kind).isEqualTo(Regex.PLAIN);
        usesUpTo(r, Regex.BUILD_AT - 1);
        RegexRun run = Probe.run();
        try {
            r.matches("zzzabcdefghijk", run);
            throw new AssertionError("the build was not cut");
        } catch (Caches.Cut expected) {
            // the call into the build was cut
        }
        assertThat(r.building()).isFalse();
        assertThat(r.automata).isNull();
        // a call the VM answers, sent to build by the use counter
        assertThat(r.matches("zzzabcdefghijk", Probe.run())).isTrue();
        assertThat(r.builds.get()).isOne();
        assertThat(r.automata).isNotNull();
        assertThat(regexes.audit()).isNull();
    }
}
