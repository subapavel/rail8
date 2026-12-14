package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A pattern with a back-reference inside nested quantifiers ends at the step bound, after exactly that many steps. */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StepBoundTest {

    private static final String PATTERN = "((a*)*\\2)*c";
    private static final String SUBJECT = "a".repeat(30);

    private static RegexLimits withSteps(long steps) {
        RegexLimits d = RegexLimits.defaults();
        return new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(), d.dfaBuildWork(), steps,
                d.stackBytes(), d.cacheEntries(), d.cacheBytes(), d.literalDfaBytes());
    }

    private static void endsAtTheBound(long steps) throws RegexError {
        RegexLimits limits = withSteps(steps);
        Probe.Counting meter = new Probe.Counting();
        Regex r = new Regexes(limits).literal(PATTERN, "", Dialect.XPATH, Probe.FREE);
        assertThat(r.kind).isEqualTo(Regex.NONLINEAR);
        RegexRun run = new RegexRun(limits, meter);
        assertThatThrownBy(() -> r.matches(SUBJECT, run))
                .isInstanceOfSatisfying(RegexLimit.class, e -> assertThat(e.detail()).isEqualTo("backtrack steps"));
        assertThat(run.steps).isEqualTo(steps);
        assertThat(meter.fuel * 8).isGreaterThanOrEqualTo(steps);
        // the run is usable again, and a scan's next() has the same bound
        assertThat(r.matches("aac", run)).isTrue();
        Scan s = r.scan(SUBJECT, false, run);
        assertThatThrownBy(s::next).isInstanceOf(RegexLimit.class);
        assertThat(run.steps).isEqualTo(steps);
    }

    @Test
    void atAThousandSteps() throws RegexError {
        endsAtTheBound(1_000);
    }

    @Test
    void atTheDefault() throws RegexError {
        endsAtTheBound(RegexLimits.defaults().backtrackSteps());
    }
}
