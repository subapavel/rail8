package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * A call that meets the end of its thread's stack while it compiles a computed pattern, inserts it into the cache or
 * builds what a pattern lacks leaves the cache usable: straight after it every lookup returns a pattern of the asked
 * key or none, no monitor is held and everything the index reaches is on the list; once a call has entered the cache,
 * its audit passes, its bytes and its count of patterns are within the bounds, and no build stays under way. Each run
 * is in a JVM of its own, once as the JVM runs by default and once with the interpreter alone.
 */
class StackEndTest {

    private static final int ENTRIES = 8;
    private static final String PREFIX = "[a-z]*q[a-z]{3}";
    private static final String GROUPS = "([a-z]*)q([a-z]{3})";
    private static final String LONG = "q".repeat(300);

    private static RegexLimits limits() {
        RegexLimits d = RegexLimits.defaults();
        return new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(), d.dfaBuildWork(),
                d.backtrackSteps(), d.stackBytes(), ENTRIES, d.cacheBytes(), d.literalDfaBytes());
    }

    /**
     * What one dive works on: a small cache it fills, by calls and by inserts of patterns it compiled beforehand, whose
     * literals it then publishes; and compiled patterns whose automata and programs it builds.
     */
    private static final class Dive {
        final Regexes small = new Regexes(limits());
        final Regexes large = new Regexes(RegexLimits.defaults());
        final List<Regex> compiled = new ArrayList<>();
        final List<Regex> ready = new ArrayList<>();
        final List<Literal> literals = new ArrayList<>();
        int next;
        int built;
        int inserted;
        /** The depth from which each frame works; the deepest depth a frame was entered at. */
        int from = Integer.MAX_VALUE;
        int deepest;

        Dive(int patterns) throws RegexError {
            for (int i = 0; i < patterns; i++) compiled.add(large.computed(GROUPS + i, "", Dialect.XPATH, Probe.FREE));
            for (int i = 0; i < patterns; i++) {
                String p = PREFIX + "p" + i;
                Regex r = Regex.compile(p, "", Dialect.XPATH, small.hash(Dialect.XPATH, "", p), small, false,
                        new Ctx(Probe.FREE, limits()));
                ready.add(r);
                literals.add(Regex.compile(p, "", Dialect.XPATH, null, false, new Ctx(Probe.FREE, limits())).required());
            }
        }
    }

    /**
     * At every depth down to the stack's end: compiles a fresh pattern into the small cache; inserts a pattern compiled
     * beforehand, so that the end of the stack can be met inside the write, which a compile reaches deeper than; publishes
     * the literal of the one inserted before it; and builds the automata, the literal and the expanded program of the
     * next compiled pattern. Each step may end in a {@link StackOverflowError}, which this frame catches before it goes
     * one frame deeper.
     */
    private static void dive(Dive d, int depth) {
        d.deepest = depth;
        if (depth >= d.from) work(d);
        if (depth < 1_000_000) dive(d, depth + 1);
    }

    private static void work(Dive d) {
        try {
            d.small.computed(PREFIX + d.next++, "", Dialect.XPATH, Probe.FREE);
        } catch (StackOverflowError expected) {
            // the end of the stack met inside a call: the state it left is checked when the dive is over
        } catch (RegexError e) {
            throw new AssertionError(e);
        }
        try {
            if (d.inserted < d.ready.size()) {
                int i = d.inserted++;
                d.small.insert(d.ready.get(i));
                if (i > 0) {
                    Literal l = d.literals.get(i - 1);
                    d.small.publish(d.ready.get(i - 1), Regex.REQUIRED, l, l.bytes());
                }
            }
        } catch (StackOverflowError expected) {
            // as above
        }
        try {
            if (d.built < d.compiled.size()) {
                Regex r = d.compiled.get(d.built++);
                RegexRun run = new RegexRun(RegexLimits.defaults(), Probe.FREE);
                run.force = RegexRun.FORCE_DFA;
                r.matches(LONG, run);
                run.force = RegexRun.FORCE_LINEAR;
                r.scan("qabc", true, run).next();
            }
        } catch (StackOverflowError expected) {
            // as above
        }
    }

    /** Runs {@code then} below {@code a} frames of one size and {@code b} of another, so the stack's end falls elsewhere. */
    private static void pad(int a, int b, Runnable then) {
        if (a > 0) {
            long x = a;
            long y = x * 31;
            pad(a - 1, b, then);
            if (x + y < 0) throw new IllegalStateException();
        } else if (b > 0) {
            padOther(b, then);
        } else {
            then.run();
        }
    }

    private static void padOther(int b, Runnable then) {
        if (b == 0) {
            then.run();
            return;
        }
        int x = b;
        padOther(b - 1, then);
        if (x < 0) throw new IllegalStateException();
    }

    /** Dives to the end of the stack: once without work, to find how deep it goes, then working in its last frames. */
    private static void diveToTheEnd(Dive d) {
        try {
            dive(d, 0);
        } catch (StackOverflowError end) {
            // a dive goes on until a frame of its own finds no room
        }
        d.from = Math.max(0, d.deepest - WORKING);
        try {
            dive(d, 0);
        } catch (StackOverflowError end) {
            // as above
        }
    }

    private static void check(boolean holds, String what) {
        if (!holds) throw new AssertionError(what);
    }

    /** The checks straight after a cut: lookups of {@code keys} are right, no monitor is held, the index is on the list. */
    private static void straightAfter(Regexes regexes, List<String> keys) {
        check(!Thread.holdsLock(regexes), "a monitor is held");
        for (String k : keys) {
            Regex r = regexes.lookup(k, "", Dialect.XPATH);
            check(r == null || r.pattern.equals(k), "a lookup of " + k + " returned " + (r == null ? "" : r.pattern));
        }
        String off = regexes.offList();
        check(off == null, String.valueOf(off));
    }

    /** The checks once a call has entered the cache: the audit, the bounds, no build under way. */
    private static void afterEntering(Regexes regexes, RegexLimits limits) {
        long bytes = regexes.bytes();
        String audit = regexes.audit();
        check(audit == null, String.valueOf(audit));
        check(bytes <= 128 + limits.cacheBytes(), "bytes " + bytes);
        check(regexes.cached() <= limits.cacheEntries(), "patterns " + regexes.cached());
        for (Regex r : regexes.list()) check(!r.building(), "a build under way for " + r.pattern);
    }

    private static List<String> keys(String prefix, int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(prefix + i);
        return out;
    }

    /** The frames at the bottom of a dive that work. */
    private static final int WORKING = 48;

    /** Runs {@code args[0]} dives, each below a padding of its own, on a small stack; prints "ok". */
    public static void main(String[] args) throws Exception {
        int dives = Integer.parseInt(args[0]);
        int patterns = 2 * WORKING;
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(null, () -> {
            try {
                for (int i = 0; i < dives; i++) {
                    Dive d = new Dive(patterns);
                    pad(i % 17, i / 17 % 17, () -> diveToTheEnd(d));
                    List<String> small = keys(PREFIX, d.next);
                    small.addAll(keys(PREFIX + "p", d.inserted));
                    straightAfter(d.small, small);
                    straightAfter(d.large, keys(GROUPS, patterns));
                    afterEntering(d.small, limits());
                    afterEntering(d.large, RegexLimits.defaults());
                    // every cached pattern still answers, and builds what it lacks
                    for (Regex r : d.small.list()) {
                        RegexRun run = new RegexRun(RegexLimits.defaults(), Probe.FREE);
                        run.force = RegexRun.FORCE_DFA;
                        check(r.matches("zqabc" + r.pattern.substring(PREFIX.length()), run), r.pattern);
                    }
                    for (Regex r : d.compiled) {
                        RegexRun run = new RegexRun(RegexLimits.defaults(), Probe.FREE);
                        run.force = RegexRun.FORCE_DFA;
                        check(r.matches("zqabc" + r.pattern.substring(GROUPS.length()), run), r.pattern);
                    }
                    afterEntering(d.small, limits());
                    afterEntering(d.large, RegexLimits.defaults());
                }
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "small stack", 192 * 1024);
        t.start();
        t.join();
        if (failed.get() != null) {
            failed.get().printStackTrace(System.out);
            System.exit(1);
        }
        System.out.println("ok");
    }

    private static Path location(Class<?> c) throws Exception {
        return Paths.get(c.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static void inItsOwnJvm(List<String> flags, String dives) throws Exception {
        String launcher = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        String path = location(Regexes.class) + java.io.File.pathSeparator + location(StackEndTest.class);
        List<String> command = new ArrayList<>(List.of(launcher));
        command.addAll(flags);
        command.addAll(List.of("-cp", path, StackEndTest.class.getName(), dives));
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        assertThat(out).contains("ok");
    }

    @Test
    void theCacheStaysUsableAtTheEndOfTheStack() throws Exception {
        inItsOwnJvm(List.of(), "289");
    }

    @Test
    void theCacheStaysUsableAtTheEndOfTheStackWithTheInterpreterAlone() throws Exception {
        inItsOwnJvm(List.of("-Xint"), "289");
    }
}
