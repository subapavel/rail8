package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The literal every match contains: which one a pattern has, that a long subject without it fails before any matcher
 * runs, that its search is charged as it reads and can be interrupted, and that every matcher gives the same answers
 * with and without it, whether the literal occurs often, never or only at the end.
 */
class RequiredLiteralTest {

    private static String literalOf(String pattern, String flags) throws RegexError {
        Ctx ctx = new Ctx(Probe.FREE, RegexLimits.defaults());
        Node tree = Parser.parse(pattern, Dialect.XPATH, Parser.flags(flags, Dialect.XPATH), ctx, new ArrayList<>(), new int[1]);
        Literal l = Literal.of(tree);
        return l == Literal.NONE ? null : l.text;
    }

    @Test
    void theLiteralIsTheRunWhoseRarestCharacterIsRarest() throws RegexError {
        assertThat(literalOf("[0-9]{3}-[0-9]{4}X", "")).isEqualTo("X");
        assertThat(literalOf("([A-Z]+)-([0-9]+)", "")).isEqualTo("-");
        assertThat(literalOf("a(bc)d+e", "")).isEqualTo("abc");
        assertThat(literalOf("(?:ab)|c", "")).isNull();
        assertThat(literalOf("a?b*", "")).isNull();
        assertThat(literalOf("x😀y", "")).isEqualTo("x😀y");
        // at most 16 units in either form: here 15 UTF-8 bytes around the first of the rarest characters
        assertThat(literalOf("x" + "é".repeat(10), "")).isEqualTo("x" + "é".repeat(7));
        assertThat(literalOf("a.b+c", "q")).isEqualTo("a.b+c");
        // under the flag i a letter with another case is a set, and one without stays a literal
        assertThat(literalOf("ab-", "i")).isEqualTo("-");
    }

    /**
     * A literal as long as the pattern: what is kept is short, so the search compares a bounded number of units at each
     * position, and the time between two charges stays short however long the pattern's literal is.
     */
    @Test
    void theSearchForALongLiteralComparesBoundedUnitsBetweenTwoCharges() throws RegexError {
        String pattern = "a".repeat(60_000) + "b";
        assertThat(literalOf(pattern, "")).isEqualTo("a".repeat(15) + "b");
        Regex r = Probe.literal(pattern, "", Dialect.XPATH);
        byte[] utf8 = "a".repeat(1 << 20).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        for (boolean bytes : new boolean[] {false, true}) {
            long[] start = new long[1];
            long[] untilCharged = new long[1];
            RegexRun run = new RegexRun(RegexLimits.defaults(), units -> {
                untilCharged[0] = System.nanoTime() - start[0];
                throw new Probe.Stop();
            });
            start[0] = System.nanoTime();
            assertThatThrownBy(() -> {
                if (bytes) r.matches(utf8, 0, utf8.length, true, run);
                else r.matches(new String(utf8, java.nio.charset.StandardCharsets.US_ASCII), run);
            }).isInstanceOf(Probe.Stop.class);
            assertThat(run.steps).isZero();
            // a charge comes after a bounded amount of work: far less than a second on any machine
            assertThat(untilCharged[0]).as(bytes ? "bytes" : "chars").isLessThan(1_000_000_000L);
            // the meter is called by what the search compares: 16 units at each position
            Probe.Counting meter = new Probe.Counting();
            RegexRun counted = new RegexRun(RegexLimits.defaults(), meter);
            assertThat(bytes ? r.matches(utf8, 0, utf8.length, true, counted)
                    : r.matches(new String(utf8, java.nio.charset.StandardCharsets.US_ASCII), counted)).isFalse();
            assertThat(meter.calls).as(bytes ? "bytes" : "chars").isGreaterThanOrEqualTo(16L * utf8.length / Literal.WINDOW);
        }
    }

    @Test
    void theReplacementCharacterIsNeverPartOfTheLiteral() throws RegexError {
        // a malformed subject reads as U+FFFD, which its units do not contain
        assertThat(literalOf("a\uFFFDb", "")).isEqualTo("b");
        assertThat(literalOf("\uFFFD", "")).isNull();
        // only a string holds a lone surrogate: its UTF-8 bytes would not
        String subject = "\uD800" + "b".repeat(300);
        for (String pattern : List.of("�", "�b")) {
            for (Regex r : List.of(Probe.literal(pattern, "", Dialect.XPATH), Probe.computed(pattern, "", Dialect.XPATH))) {
                for (int force : Probe.forces(r)) {
                    for (boolean prefilter : new boolean[] {true, false}) {
                        assertThat(r.matches(subject, Probe.run(force, prefilter))).as(pattern + " " + force).isTrue();
                    }
                }
            }
        }
    }

    @Test
    void aLongSubjectWithoutTheLiteralFailsBeforeAnyMatcherRuns() throws RegexError {
        // without the literal's search the VM tries each start and backtracks over the rest: steps by the billion
        String subject = "a".repeat(50_000);
        for (Regex r : List.of(Probe.computed("(a+)\\1X", "", Dialect.XPATH), Probe.literal("(a+)\\1X", "", Dialect.XPATH))) {
            RegexRun run = Probe.run();
            assertThat(r.matches(subject, run)).isFalse();
            assertThat(run.steps).isZero();
            Scan s = r.scan(subject, true, run);
            assertThat(s.next()).isFalse();
            assertThat(run.steps).isZero();
        }
    }

    @Test
    void theSearchIsChargedAsItReadsAndCanBeInterrupted() throws RegexError {
        int n = 1_000_000;
        String subject = "123-4567 ".repeat(n / 9);
        byte[] bytes = Probe.framed(subject);
        Regex r = Probe.literal("[0-9]{3}-[0-9]{4}X", "", Dialect.XPATH);
        for (int form = 0; form < 2; form++) {
            boolean bytesForm = form == 1;
            Probe.Counting meter = new Probe.Counting();
            RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
            boolean m = bytesForm ? r.matches(bytes, 3, bytes.length - 6, true, run) : r.matches(subject, run);
            assertThat(m).isFalse();
            assertThat(run.steps).isZero();
            assertThat(meter.fuel).as("form " + form).isGreaterThanOrEqualTo(subject.length() / 64);
            for (long c : meter.charges) assertThat(c).isBetween(0L, Work.CHUNK / 8);
            // the meter is called at least once every WINDOW units compared, here one at each position
            assertThat(meter.calls).as("form " + form).isGreaterThanOrEqualTo(subject.length() / Literal.WINDOW);
            Probe.Counting stop = new Probe.Counting();
            stop.throwAt = 2;
            RegexRun stopped = new RegexRun(RegexLimits.defaults(), stop);
            assertThatThrownBy(() -> {
                if (bytesForm) r.matches(bytes, 3, bytes.length - 6, true, stopped);
                else r.matches(subject, stopped);
            }).as("form " + form).isInstanceOf(Probe.Stop.class);
            // the search stopped at the meter's second call: two reads, far from the subject's end
            assertThat(stopped.work.total).as("form " + form).isLessThan(2L * Literal.WINDOW / 8 + 2);
        }
    }

    @Test
    void aLiteralAcrossTheEdgeOfTwoReadsIsFound() throws RegexError {
        // a read covers WINDOW / 3 positions of this literal of three units
        int edge = Literal.WINDOW / 3;
        for (int at = edge - 4; at <= edge + 1; at++) {
            String subject = "b".repeat(at) + "XYZ" + "b".repeat(300);
            assertThat(Probe.matches("b{2}XYZ", "", Dialect.XPATH, subject)).as("at " + at).isTrue();
            assertThat(Probe.scan("b{2}XYZ", "", subject)).as("at " + at).hasSize(1);
        }
    }

    @Test
    void theMatchersAgreeWhetherTheLiteralOccursOftenNeverOrOnlyAtTheEnd() throws RegexError {
        String often = "123-4567X ".repeat(60);
        String never = "123-4567 ".repeat(60);
        String atEnd = never + "123-4567X";
        String notAscii = "é€".repeat(150) + "😀x😀";
        assertThat(Probe.scan("[0-9]{3}-([0-9]{4})X", "", often)).hasSize(60);
        assertThat(Probe.scan("[0-9]{3}-([0-9]{4})X", "", never)).isEmpty();
        assertThat(Probe.scan("[0-9]{3}-([0-9]{4})X", "", atEnd)).hasSize(1);
        assertThat(Probe.scan("€*(😀x)", "", notAscii)).hasSize(1);
        assertThat(Probe.scan("€(😀y)", "", notAscii)).isEmpty();
        for (String subject : List.of(often, never, atEnd)) {
            Probe.matches("[0-9]{3}-[0-9]{4}X", "", Dialect.XPATH, subject);
            Probe.matches("([0-9]{3}-[0-9]{4}X? )*[0-9]{3}-[0-9]{4}X", "", Dialect.XSD11, subject);
            Probe.matches("(1(2)3-4567X? )*(1(2)3-4567X)?", "", Dialect.XSD11, subject);
        }
        assertThat(Probe.matches("(1(2)3-4567X? )*", "", Dialect.XSD11, never)).isTrue();
        assertThat(Probe.matches("(123-4567X )*", "", Dialect.XSD11, often)).isTrue();
        assertThat(Probe.matches(".*\\s123-4567X", "", Dialect.XSD11, atEnd)).isTrue();
    }

    @Test
    void theLiteralIsFoundOnTheFirstLongCallAndItsBytesAreCountedOnce() throws RegexError {
        Regexes regexes = new Regexes(RegexLimits.defaults());
        Regex r = regexes.computed("[0-9]{3}-[0-9]{4}X", "", Dialect.XPATH, Probe.FREE);
        RegexRun run = Probe.run();
        long before = regexes.bytes();
        // a short subject leaves the literal unsought
        assertThat(r.matches("123-4567X", run)).isTrue();
        assertThat(regexes.bytes()).isEqualTo(before);
        String subject = "123-4567 ".repeat(100);
        assertThat(r.matches(subject, run)).isFalse();
        long after = regexes.bytes();
        assertThat(after).isGreaterThan(before);
        assertThat(r.matches(subject, run)).isFalse();
        assertThat(r.scan(subject, true, run).next()).isFalse();
        assertThat(regexes.bytes()).isEqualTo(after);
        // a literal pattern found it when it was prepared: a long call adds nothing
        Regex l = regexes.literal("[0-9]{3}-[0-9]{4}X", "", Dialect.XPATH, Probe.FREE);
        long prepared = regexes.bytes();
        assertThat(l.matches(subject, run)).isFalse();
        assertThat(regexes.bytes()).isEqualTo(prepared);
    }
}
