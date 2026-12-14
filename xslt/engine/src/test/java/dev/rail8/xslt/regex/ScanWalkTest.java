package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The walk of a scan over zero-length matches, at the start, in the middle and at the end of the subject. */
class ScanWalkTest {

    private static List<List<Integer>> scan(String pattern, String subject) throws RegexError {
        return Probe.scan(pattern, "", subject);
    }

    @Test
    void aZeroLengthMatchAtTheStartMovesOneCodePoint() throws RegexError {
        assertThat(scan("a*", "baaac")).isEqualTo(List.of(
                List.of(0, 0), List.of(1, 4), List.of(4, 4), List.of(5, 5)));
    }

    @Test
    void aMatchEndingWhereAZeroLengthMatchStartsIsFollowedByIt() throws RegexError {
        assertThat(scan("b|", "ab")).isEqualTo(List.of(List.of(0, 0), List.of(1, 2), List.of(2, 2)));
    }

    @Test
    void aZeroLengthMatchAtTheEndIsTheLast() throws RegexError {
        assertThat(scan("$", "ab")).isEqualTo(List.of(List.of(2, 2)));
        assertThat(scan("^", "ab")).isEqualTo(List.of(List.of(0, 0)));
        assertThat(scan("x*", "")).isEqualTo(List.of(List.of(0, 0)));
    }

    @Test
    void theWalkStepsOverWholeCodePoints() throws RegexError {
        String subject = "a😀éb";
        assertThat(scan("", subject)).isEqualTo(List.of(
                List.of(0, 0), List.of(1, 1), List.of(3, 3), List.of(4, 4), List.of(5, 5)));
    }

    @Test
    void groupsOfZeroLengthMatches() throws RegexError {
        assertThat(scan("(a?)(b?)", "ba")).isEqualTo(List.of(
                List.of(0, 1, 0, 0, 0, 1), List.of(1, 2, 1, 2, 2, 2), List.of(2, 2, 2, 2, 2, 2)));
    }

    @Test
    void aScanStaysOpenWhileOtherCallsUseTheRun() throws RegexError {
        Regex r = Probe.literal("a+", "", Dialect.XPATH);
        Regex other = Probe.literal("(x)\\1", "", Dialect.XPATH);
        RegexRun run = Probe.run();
        Scan s = r.scan("aa-a", false, run);
        assertThat(s.next()).isTrue();
        assertThat(other.matches("xx", run)).isTrue();
        assertThat(s.next()).isTrue();
        assertThat(s.start()).isEqualTo(3);
        assertThat(s.next()).isFalse();
        assertThat(s.next()).isFalse();
    }
}
