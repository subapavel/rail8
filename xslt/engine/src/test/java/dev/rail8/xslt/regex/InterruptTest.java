package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The deadline and an interrupt, as a meter that throws: with each matcher forced in turn, during a compile and during
 * the building of an automaton, the work ends at the call that throws, charges come at most a chunk of work apart, and
 * the run works afterwards. The search for a pattern's literal is off where a matcher is under test, as it would answer
 * first.
 */
class InterruptTest {

    private static final long MAX_CHARGE = Work.CHUNK / 8;
    /** A pattern whose automata take several chunks of work to build. */
    private static final String BUILD = "[a-z]*a(?:[a-z]|[a-z]|[a-z]|[a-z]){8}";

    /** No call of the meter carries more than a chunk of work; a call with 0 sees the deadline and the interrupt. */
    private static void chargesAreChunked(Probe.Counting meter) {
        for (long c : meter.charges) assertThat(c).isBetween(0L, MAX_CHARGE);
    }

    @Test
    void eachMatcherEndsAtTheCallThatThrows() throws RegexError {
        int n = 1_000_000;
        String subject = "x".repeat(n);
        byte[] bytes = Probe.framed(subject);
        for (String pattern : new String[] {"(a|b)+c", "(?:a*)*c", "(x)\\1y", "^(x)[a-z]*\\1y"}) {
            Regex r = Probe.literal(pattern, "", Dialect.XPATH);
            for (int force : Probe.forces(r)) {
                for (int form = 0; form < 2; form++) {
                    String where = pattern + " matcher " + force + " form " + form;
                    Probe.Counting meter = new Probe.Counting();
                    meter.throwAt = 3;
                    RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
                    run.force = force;
                    run.prefilterFrom = Integer.MAX_VALUE;
                    boolean bytesForm = form == 1;
                    assertThatThrownBy(() -> {
                        if (bytesForm) r.matches(bytes, 3, n, true, run);
                        else r.matches(subject, run);
                    }).as(where).isInstanceOf(Probe.Stop.class);
                    assertThat(meter.calls).as(where).isEqualTo(3);
                    chargesAreChunked(meter);
                    // the run works afterwards, and the subject is charged in chunks as it is read, at least a unit of work per eight
                    meter.throwAt = -1;
                    long before = meter.calls;
                    boolean m = bytesForm ? r.matches(bytes, 3, n, true, run) : r.matches(subject, run);
                    assertThat(m).as(where).isFalse();
                    assertThat(meter.calls - before).as(where).isGreaterThanOrEqualTo(n / (8 * Work.CHUNK));
                    chargesAreChunked(meter);
                }
            }
        }
    }

    /**
     * With each matcher forced, no two calls of the meter are more than a chunk of work apart, whether the rule charges
     * that work or not, and the last call is at most a chunk before the end.
     */
    @Test
    void theMeterIsCalledAtLeastEveryChunkOfWork() throws RegexError {
        int n = 300_000;
        String subject = "x".repeat(n);
        byte[] bytes = Probe.framed(subject);
        for (String pattern : new String[] {"(a|b)+c", "(?:a*)*c", "(x)\\1y", "^(x)[a-z]*\\1y"}) {
            Regex r = Probe.literal(pattern, "", Dialect.XPATH);
            for (int force : Probe.forces(r)) {
                for (int form = 0; form < 2; form++) {
                    String where = pattern + " matcher " + force + " form " + form;
                    List<Long> at = new ArrayList<>();
                    RegexRun[] run = new RegexRun[1];
                    run[0] = new RegexRun(RegexLimits.defaults(), units -> at.add(run[0].work.total + run[0].free.total));
                    run[0].force = force;
                    run[0].prefilterFrom = Integer.MAX_VALUE;
                    at.add(0L);
                    if (form == 1) r.matches(bytes, 3, n, true, run[0]);
                    else r.matches(subject, run[0]);
                    Scan s = form == 1 ? r.scan(bytes, 3, n, true, true, run[0]) : r.scan(subject, true, run[0]);
                    while (s.next()) {
                        // every match of the walk
                    }
                    at.add(run[0].work.total + run[0].free.total);
                    assertThat(at.getLast()).as(where).isGreaterThan(n);
                    for (int i = 1; i < at.size(); i++) {
                        assertThat(at.get(i) - at.get(i - 1)).as(where + " call " + i).isLessThanOrEqualTo(Work.CHUNK);
                    }
                }
            }
        }
    }

    /**
     * The reverse automaton calls the meter as it reads, not when it is done: on a match that runs over four-byte
     * characters and then over ASCII, the reverse automaton, which reads from the end, calls the meter while it is still
     * on the ASCII part as often as its reads there fill chunks.
     */
    @Test
    void theReverseAutomatonCallsTheMeterAsItReads() throws RegexError {
        int chunks = 10;
        String subject = "\uD83D\uDE00x" + "\uD83D\uDE00".repeat(chunks * (int) Work.CHUNK) + "b".repeat(chunks * (int) Work.CHUNK) + "y";
        byte[] bytes = Probe.framed(subject);
        Regex r = Probe.literal("x.*y", "", Dialect.XPATH);
        List<Integer> widths = new ArrayList<>();
        RegexRun[] run = new RegexRun[1];
        // the width of the character read last, at each call made after the forward automaton set where it stopped
        run[0] = new RegexRun(RegexLimits.defaults(), units -> {
            if (run[0].stop > 0) widths.add(run[0].n);
        });
        run[0].force = RegexRun.FORCE_DFA;
        run[0].prefilterFrom = Integer.MAX_VALUE;
        run[0].stop = -1;
        Scan s = r.scan(bytes, 3, bytes.length - 6, false, false, run[0]);
        assertThat(s.next()).isTrue();
        assertThat(s.start()).isEqualTo(4);
        // the reverse automaton reads the ASCII part first, and its last read is the four-byte character before the match
        int ascii = 0;
        for (int w : widths) if (w == 1) ascii++;
        assertThat(ascii).isGreaterThanOrEqualTo(chunks - 1);
    }

    @Test
    void aLongSpanIsChargedAsItIsReadNotAllAtItsEnd() throws RegexError {
        Regex r = Probe.literal("^(x)[a-z]*\\1y", "", Dialect.XPATH);
        String subject = "x".repeat(1_000_000);
        List<Long> seen = new ArrayList<>();
        RegexRun[] run = new RegexRun[1];
        run[0] = new RegexRun(RegexLimits.defaults(), units -> seen.add(run[0].used));
        assertThat(r.matches(subject, run[0])).isFalse();
        // the work the VM had counted when each charge came: it grows from one charge to the next
        assertThat(seen).hasSizeGreaterThan(3);
        for (int i = 1; i < 4; i++) assertThat(seen.get(i)).as("charge " + i).isGreaterThan(seen.get(i - 1));
    }

    @Test
    void aBacktrackIsChargedAsItPopsItsFrames() throws RegexError {
        Regex r = Probe.literal("^(?:(a)\\1){50000}b", "", Dialect.XPATH);
        String subject = "a".repeat(100_000) + "c";
        List<Long> steps = new ArrayList<>();
        RegexRun[] run = new RegexRun[1];
        run[0] = new RegexRun(RegexLimits.defaults(), units -> steps.add(run[0].steps));
        run[0].prefilterFrom = Integer.MAX_VALUE;
        assertThat(r.matches(subject, run[0])).isFalse();
        // each step counts a unit of work at least, so no two charges are more than a chunk of steps apart
        steps.add(run[0].steps);
        assertThat(steps.getLast()).isGreaterThan(200_000);
        for (int i = 1; i < steps.size(); i++) {
            assertThat(steps.get(i) - steps.get(i - 1)).as("charge " + i).isLessThanOrEqualTo(Work.CHUNK);
        }
    }

    @Test
    void aSearchForALongPrefixIsChargedForEveryUnitItCompares() throws RegexError {
        int m = 1_000;
        int n = 100_000;
        Regex r = Probe.literal("a".repeat(m) + "(b)\\1", "", Dialect.XPATH);
        Probe.Counting meter = new Probe.Counting();
        RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
        run.prefilterFrom = Integer.MAX_VALUE;
        assertThat(r.matches("a".repeat(n), run)).isFalse();
        // close to m units compared at each of the first n - m positions, an eighth of a unit of work each
        assertThat(meter.fuel).isGreaterThanOrEqualTo((long) (n - m) * m / 64);
    }

    @Test
    void aCompileIsChargedForEveryInstructionItsSpansVisit() throws RegexError {
        int spans = 2_000;
        StringBuilder pattern = new StringBuilder();
        for (int i = 0; i < spans; i++) pattern.appendCodePoint(0x4E00 + i).append('*');
        Probe.Counting meter = new Probe.Counting();
        new Regexes(RegexLimits.defaults()).computed(pattern.toString(), "", Dialect.XPATH, meter);
        // the spans' sets are disjoint, so the walk from each span visits every span after it
        assertThat(meter.fuel).isGreaterThanOrEqualTo((long) spans * spans / 2 / 8);
    }

    @Test
    void aScanEndsAtTheCallThatThrowsAndTheRunWorksAfterwards() throws RegexError {
        Regex r = Probe.literal("a+", "", Dialect.XPATH);
        String subject = "b".repeat(1_000_000) + "a";
        for (int force : Probe.forces(r)) {
            Probe.Counting meter = new Probe.Counting();
            meter.throwAt = 2;
            RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
            run.force = force;
            run.prefilterFrom = Integer.MAX_VALUE;
            Scan s = r.scan(subject, true, run);
            assertThatThrownBy(s::next).isInstanceOf(Probe.Stop.class);
            assertThat(meter.calls).isEqualTo(2);
            meter.throwAt = -1;
            Scan again = r.scan(subject, true, run);
            assertThat(again.next()).isTrue();
            assertThat(again.start()).isEqualTo(1_000_000);
            chargesAreChunked(meter);
        }
    }

    @Test
    void aCompileEndsAtTheCallThatThrows() {
        String pattern = "[a-z]b".repeat(10_000);
        Probe.Counting meter = new Probe.Counting();
        meter.throwAt = 2;
        assertThatThrownBy(() -> new Regexes(RegexLimits.defaults()).literal(pattern, "", Dialect.XPATH, meter))
                .isInstanceOf(Probe.Stop.class);
        assertThat(meter.calls).isEqualTo(2);
        Probe.Counting computed = new Probe.Counting();
        computed.throwAt = 2;
        assertThatThrownBy(() -> new Regexes(RegexLimits.defaults()).computed(pattern, "", Dialect.XPATH, computed))
                .isInstanceOf(Probe.Stop.class);
        assertThat(computed.calls).isEqualTo(2);
        chargesAreChunked(meter);
    }

    @Test
    void anEndedBuildPublishesNothingAndCanBeTakenAgain() throws RegexError {
        Regex r = Probe.computed(BUILD, "", Dialect.XPATH);
        String subject = "b".repeat(100) + "a" + "c".repeat(8);
        Probe.Counting meter = new Probe.Counting();
        meter.throwAt = 1;
        RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
        run.force = RegexRun.FORCE_DFA;
        Regex whole = Probe.computed(BUILD, "", Dialect.XPATH);
        RegexRun measure = Probe.run();
        measure.force = RegexRun.FORCE_DFA;
        assertThat(whole.matches(subject, measure)).isTrue();
        assertThat(measure.free.total).isGreaterThan(2 * Work.CHUNK);
        assertThatThrownBy(() -> r.matches(subject, run)).isInstanceOf(Probe.Stop.class);
        assertThat(r.automata).isNull();
        assertThat(r.builds.get()).isZero();
        meter.throwAt = -1;
        assertThat(r.matches(subject, run)).isTrue();
        assertThat(r.automata).isNotNull();
        assertThat(r.automata.forward()).isNotNull();
        assertThat(r.builds.get()).isEqualTo(1);
        chargesAreChunked(meter);
    }

    /**
     * The linear matcher's lists for a call that asks for many groups pass 64 KiB: they are charged a unit of work per
     * 16 bytes, by what the call needs, the same on a fresh run and on one that ran the pattern before.
     */
    @Test
    void theLinearMatchersListsAreChargedByWhatTheCallNeeds() throws RegexError {
        Regex r = Probe.literal("(a)".repeat(200), "", Dialect.XPATH);
        RegexRun reused = Probe.run(RegexRun.FORCE_LINEAR);
        long[] work = new long[3];
        for (int i = 0; i < 3; i++) {
            RegexRun run = i == 0 ? Probe.run(RegexRun.FORCE_LINEAR) : reused;
            long before = run.work.total;
            assertThat(Probe.scanIn(r, "a".repeat(200), 0, true, run)).hasSize(1);
            work[i] = run.work.total - before;
        }
        assertThat(work[0]).isGreaterThan(100_000);
        assertThat(work[1]).isEqualTo(work[0]);
        assertThat(work[2]).isEqualTo(work[0]);
    }
}
