package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * A search whose program begins with an unbounded span: when its count is free, a start that fails sends the search past
 * the run of units the span read, so the VM reads each run once; when its count is charged, it tries every start. Both
 * find the same match with the same groups.
 */
class LeadingSpanTest {

    /** The VM's count of a search from 0, and its answer in {@code caps}: the match, or -1s and the failure. */
    private static long search(Regex r, String subject, boolean charged, int[] caps) {
        RegexRun v = Probe.run();
        v.subject(subject);
        v.used = 0;
        v.allow = Long.MAX_VALUE;
        v.grows = false;
        v.from = 0;
        v.vmCharged = charged;
        int e = Vm.find(r.code, v, 0, true, false, caps);
        if (e < 0) Arrays.fill(caps, -1);
        caps[1] = e;
        return v.used;
    }

    @Test
    void aFreeSearchReadsEachRunOfItsLeadingSpanOnce() throws RegexError {
        int n = 20_000;
        String subject = "a".repeat(n);
        Regex r = Probe.computed("[a-z]+@", "", Dialect.XPATH);
        int[] caps = new int[2];
        long free = search(r, subject, false, caps);
        assertThat(caps[1]).isEqualTo(Vm.FAIL);
        long charged = search(r, subject, true, caps);
        assertThat(caps[1]).isEqualTo(Vm.FAIL);
        assertThat(free).as("free count").isLessThan(2L * n);
        assertThat(charged).as("charged count").isGreaterThan((long) n * n / 32);
    }

    @Test
    void theMatchAndItsGroupsAreThoseOfEveryStart() throws RegexError {
        String[] patterns = {"([A-Z]+)-([0-9]+)", "[a-z0-9._]+@[a-z0-9.]+\\.[a-z]{2,}", "(a+)(b?)c", "a+(?:b|ab)",
            "[a-c]+c", "(x+)+y", "a+$", "(a+)\\1b"};
        String[] subjects = {"AB-x ABC-12 Z-9", "ab.c d@e x.y@foo.org", "aaab aac", "aaaab", "abcabc", "xxxz xxy",
            "aab aaa", "aaab aaaab"};
        for (String p : patterns) {
            Regex r = Probe.computed(p, "", Dialect.XPATH);
            for (String s : subjects) {
                int[] free = new int[2 * (r.groupCount() + 1)];
                int[] charged = new int[free.length];
                search(r, s, false, free);
                search(r, s, true, charged);
                assertThat(free).as(p + " on " + s).isEqualTo(charged);
            }
        }
        assertThat(Arrays.asList(Probe.computed("(a+)\\1b", "", Dialect.XPATH).code.lead,
                Probe.computed("a+?b", "", Dialect.XPATH).code.lead,
                Probe.computed("a{1,5}b", "", Dialect.XPATH).code.lead)).as("no skip").containsOnly(-1);
    }
}
