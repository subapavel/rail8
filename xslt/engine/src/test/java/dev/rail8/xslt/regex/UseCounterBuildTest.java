package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * While a build that the use counter started is held open, calls that the VM answers within its allowance return
 * without waiting, and a call that needs the automata waits to enter the build's monitor. A waiting call whose run is
 * interrupted ends with its meter's error once the held build ends, and starts no build.
 */
class UseCounterBuildTest {

    private static final String PATTERN = "[a-z]*a[a-z]{10}";

    /** The methods of {@link Regex} that take the claim of a build. */
    private static final List<String> CLAIM_METHODS = List.of("startBuild", "needAutomata");

    /**
     * How many spins a call may take to end or to wait for a claim. A correct call ends or blocks within a few
     * thousand spins on an idle machine; the bound is only a net against a hang, and is set to outlast a call that
     * waits for a processor on a loaded one.
     */
    private static final long MAX_SPINS = 1_000_000_000L;

    /**
     * How many times a blocked call's stack may be read without finding it in a method that takes the claim. A read
     * of a stack is slow, so this bound is far lower than {@link #MAX_SPINS}; a correct call is blocked elsewhere only
     * for the moment another thread loads a class.
     */
    private static final long MAX_STACK_READS = 20_000L;

    /** A meter that throws when its thread was interrupted, as the engine's does. */
    private static final class Interruptible implements Meter {
        @Override
        public void charge(long units) {
            if (Thread.currentThread().isInterrupted()) throw new Probe.Stop();
        }
    }

    /** A call on a platform thread of its own, with what it answered or threw. */
    private static final class Call {
        final AtomicReference<Object> result = new AtomicReference<>();
        final Thread thread;

        Call(Regex r, String subject, int force, Meter meter) {
            thread = Thread.ofPlatform().start(() -> {
                RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
                run.force = force;
                try {
                    result.set(r.matches(subject, run));
                } catch (Throwable e) {
                    result.set(e);
                }
            });
        }

        /**
         * Spins until the call has ended, true, or waits to enter the claim of a build, false. A call waits there when
         * it is blocked in one of the two methods that take the claim, which take no other monitor before it; a call
         * blocked elsewhere for a moment, such as on a class another thread is loading, goes on spinning. The state is
         * read after the frames, so a call seen in one of those methods before the claim, and blocked afterwards, is
         * blocked on the claim. A call that does neither within {@link #MAX_SPINS} spins or {@link #MAX_STACK_READS} stack reads fails the test.
         */
        boolean endsOrWaits() {
            long spins = 0;
            long reads = 0;
            for (; spins < MAX_SPINS && reads < MAX_STACK_READS; spins++) {
                if (!thread.isAlive()) return true;
                if (thread.getState() == Thread.State.BLOCKED) {
                    reads++;
                    StackTraceElement[] frames = thread.getStackTrace();
                    if (frames.length > 0 && takesTheClaim(frames[0]) && thread.getState() == Thread.State.BLOCKED) return false;
                }
                Thread.onSpinWait();
            }
            throw new AssertionError("the call neither ended nor blocked in " + CLAIM_METHODS + " of Regex within "
                    + spins + " spins and " + reads + " stack reads; its state is " + thread.getState());
        }
    }

    /** Whether the frame is in a method of {@link Regex} that takes the claim of a build. */
    static boolean takesTheClaim(StackTraceElement frame) {
        return frame.getClassName().equals(Regex.class.getName())
                && CLAIM_METHODS.contains(frame.getMethodName());
    }

    @Test
    void theMethodsThatTakeTheClaimExistOnRegex() {
        for (String name : CLAIM_METHODS) {
            assertThat(Arrays.stream(Regex.class.getDeclaredMethods()).map(Method::getName))
                    .as("Regex has the method %s that takes the claim of a build", name)
                    .contains(name);
        }
    }

    static void usesUpTo(Regex r, int uses) throws ReflectiveOperationException {
        Field f = Regex.class.getDeclaredField("uses");
        f.setAccessible(true);
        f.setInt(r, uses);
    }

    @Test
    void callsTheVmAnswersGoOnAndACallThatNeedsTheAutomataWaits() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        // the first build is held inside its claim, before it builds, then cut short
        Regexes regexes = Caches.make(RegexLimits.defaults(), -1L, point -> {
            if (point != 51 || !first.compareAndSet(true, false)) return;
            held.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            throw new Caches.Cut(point);
        });
        Regex r = regexes.computed(PATTERN, "", Dialect.XPATH, Probe.FREE);
        assertThat(r.kind).isEqualTo(Regex.PLAIN);
        usesUpTo(r, Regex.BUILD_AT - 1);
        Call build = new Call(r, "zzzabcdefghijk", RegexRun.AUTO, Probe.FREE);
        try {
            held.await();
            assertThat(r.building()).isTrue();
            List<Call> answered = new ArrayList<>();
            for (int i = 0; i < 8; i++) answered.add(new Call(r, i % 2 == 0 ? "zzzabcdefghijk" : "zzzbbb", RegexRun.AUTO, Probe.FREE));
            for (Call c : answered) {
                assertThat(c.endsOrWaits()).as("a call the VM answers does not wait").isTrue();
                assertThat(c.result.get()).isInstanceOf(Boolean.class);
            }
            assertThat(r.waits.get()).as("no call the VM answers counted a wait").isZero();
            Call waiting = new Call(r, "zzzabcdefghijk", RegexRun.FORCE_DFA, new Interruptible());
            assertThat(waiting.endsOrWaits()).as("a call that needs the automata waits").isFalse();
            assertThat(r.waits.get()).as("the waiting call counted its wait").isOne();
            waiting.thread.interrupt();
            assertThat(waiting.endsOrWaits()).as("an interrupt does not end the wait").isFalse();
            go.countDown();
            build.thread.join();
            assertThat(build.result.get()).isInstanceOf(Caches.Cut.class);
            waiting.thread.join();
            assertThat(waiting.result.get()).isInstanceOf(Probe.Stop.class);
            assertThat(r.builds.get()).as("the interrupted call started no build").isZero();
            assertThat(r.building()).isFalse();
        } finally {
            go.countDown();
        }
        // a later call builds them
        RegexRun run = Probe.run();
        run.force = RegexRun.FORCE_DFA;
        assertThat(r.matches("zzzabcdefghijk", run)).isTrue();
        assertThat(r.builds.get()).isOne();
    }
}
