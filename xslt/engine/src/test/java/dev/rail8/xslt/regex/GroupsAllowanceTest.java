package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The groups of a match come from the VM when the attempt that won costs at most 16 × the match's units + 64 of the VM's
 * count, and from the linear matcher, its count charged, when it costs one unit more: on the route with automata and on
 * the one before they exist. The groups are the same either way.
 */
class GroupsAllowanceTest {

    /** Eighteen alternatives that fail at the match's start, three units each, and {@code optional} optional characters. */
    private static String pattern(int optional) {
        List<String> alts = new ArrayList<>();
        for (char c : "1234567890qwertyui".toCharArray()) alts.add("a" + c);
        return "(?:" + String.join("|", alts) + ")?(b)" + "c?".repeat(optional);
    }

    private static final String SUBJECT = "abx";

    /** The VM's count of the attempt from the match's start, minus the groups' allowance. */
    private static long overAllowance(Regex r, int start, int end) {
        RegexRun v = Probe.run();
        v.subject(SUBJECT);
        v.used = 0;
        v.allow = Long.MAX_VALUE;
        v.grows = false;
        v.from = start;
        int[] caps = new int[2 * (r.groupCount() + 1)];
        assertThat(Vm.find(r.code, v, start, false, false, caps)).isEqualTo(end);
        return v.attemptWork - (16L * (end - start) + 64);
    }

    /** A walk with groups: the match, its group, the fuel, and how many groups the linear matcher took. */
    private static List<Long> walk(Regex r) {
        Probe.Counting meter = new Probe.Counting();
        RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
        Scan s = r.scan(SUBJECT, true, run);
        assertThat(s.next()).isTrue();
        List<Long> out = List.of((long) s.start(), (long) s.end(), (long) s.start(1), (long) s.end(1), meter.fuel,
                run.pikeGroups);
        return out;
    }

    @Test
    void theVmGivesTheGroupsUpToItsAllowanceAndTheLinearMatcherOneUnitBeyond() throws RegexError {
        for (int over = 0; over <= 1; over++) {
            String p = pattern(22 + over);
            Regex literal = Probe.literal(p, "", Dialect.XPATH);
            assertThat(literal.kind).isEqualTo(Regex.PLAIN);
            assertThat(literal.automata.forward()).isNotNull();
            assertThat(overAllowance(literal, 1, 2)).as("the attempt's count past the allowance").isEqualTo(over);
            List<Long> withAutomata = walk(literal);
            Regex computed = Probe.computed(p, "", Dialect.XPATH);
            List<Long> before = walk(computed);
            assertThat(computed.automata).as("no automata yet").isNull();
            assertThat(withAutomata.subList(0, 4)).containsExactly(1L, 2L, 1L, 2L);
            assertThat(withAutomata.getLast()).as("groups by the linear matcher, with automata").isEqualTo(over);
            assertThat(before.getLast()).as("groups by the linear matcher, before automata").isEqualTo(over);
            assertThat(before).isEqualTo(withAutomata);
        }
    }
}
