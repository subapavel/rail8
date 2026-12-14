package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The bounds of a compile: pattern bytes, nesting, program bytes, huge counts and the cost of wide ranges. */
class CompileLimitsTest {

    private static void limit(String pattern, RegexLimits limits) {
        assertThatThrownBy(() -> new Regexes(limits).literal(pattern, "", Dialect.XPATH, Probe.FREE))
                .isInstanceOfSatisfying(RegexError.class, e -> assertThat(e.kind()).isEqualTo(RegexError.Kind.LIMIT));
    }

    private static Regex compile(String pattern, RegexLimits limits) throws RegexError {
        return new Regexes(limits).literal(pattern, "", Dialect.XPATH, Probe.FREE);
    }

    @Test
    void patternBytes() throws RegexError {
        RegexLimits d = RegexLimits.defaults();
        int max = (int) d.patternBytes();
        compile("é".repeat(max / 2), d);
        limit("é".repeat(max / 2) + "a", d);
        compile("a".repeat(max), d);
        limit("a".repeat(max + 1), d);
    }

    @Test
    void nesting() throws RegexError {
        RegexLimits d = RegexLimits.defaults();
        int max = d.nesting();
        compile("(".repeat(max) + "a" + ")".repeat(max), d);
        limit("(".repeat(max + 1) + "a" + ")".repeat(max + 1), d);
        compile("[a" + "-[a".repeat(max - 1) + "]".repeat(max), d);
        limit("[a" + "-[a".repeat(max) + "]".repeat(max + 1), d);
    }

    @Test
    void programBytes() throws RegexError {
        RegexLimits d = RegexLimits.defaults();
        RegexLimits small = new RegexLimits(d.patternBytes(), d.nesting(), 4_096, d.dfaStates(), d.dfaBuildWork(),
                d.backtrackSteps(), d.stackBytes(), d.cacheEntries(), d.cacheBytes(), d.literalDfaBytes());
        compile("[a-z]{1,30}", small);
        limit("a".repeat(2_000), small);
        limit("\\p{L}", small);
    }

    @Test
    void hugeCounts() throws RegexError {
        assertThat(Probe.matches("a{2147483647}", "", Dialect.XPATH, "aaa")).isFalse();
        assertThat(Probe.matches("(ab){2147483647}", "", Dialect.XPATH, "aaa")).isFalse();
        assertThat(Probe.matches("(a?){2147483647}", "", Dialect.XPATH, "aaa")).isTrue();
        assertThat(Probe.matches("(a?){2147483647}", "", Dialect.XSD10, "aaa")).isTrue();
        Regex nested = Probe.literal("((a{2147483647}){2147483647}){2147483647}", "", Dialect.XPATH);
        assertThat(nested.kind).isEqualTo(Regex.NONLINEAR);
        assertThat(nested.matches("aaa", Probe.run())).isFalse();
    }

    @Test
    void wideRangesUnderIAreChargedForEveryTableEntry() throws RegexError {
        String one = "[a-￿]";
        int ranges = (int) (RegexLimits.defaults().patternBytes() / one.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        String pattern = one.repeat(ranges);
        int entries = 0;
        for (int k : Unicode.Variants.KEYS) if (k >= 'a' && k <= 0xFFFF) entries++;
        Probe.Counting meter = new Probe.Counting();
        new Regexes(RegexLimits.defaults()).literal(pattern, "i", Dialect.XPATH, meter);
        assertThat(meter.fuel * 8).isGreaterThanOrEqualTo((long) ranges * entries);
        Probe.Counting stop = new Probe.Counting();
        stop.throwAt = 5;
        assertThatThrownBy(() -> new Regexes(RegexLimits.defaults()).literal(pattern, "i", Dialect.XPATH, stop))
                .isInstanceOf(Probe.Stop.class);
        assertThat(stop.calls).isEqualTo(5);
    }
}
