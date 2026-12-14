package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The pass without a stack that takes a match's groups once the automata have located it: which programs may take it,
 * decided at compile; the same groups and the same work as the VM; charged as it reads and interruptible.
 */
class OnePassTest {

    private static Code code(String pattern, String flags) throws RegexError {
        Ctx ctx = new Ctx(Probe.FREE, RegexLimits.defaults());
        int[] groups = new int[1];
        Node tree = Parser.parse(pattern, Dialect.XPATH, Parser.flags(flags, Dialect.XPATH), ctx, new ArrayList<>(), groups);
        return Code.compile(tree, groups[0], Code.size(tree) + 1, false, ctx);
    }

    @Test
    void aProgramWithoutAChoiceTakesThePass() throws RegexError {
        assertThat(code("([A-Z]+)-([0-9]+)", "").straight).isTrue();
        assertThat(code("([a-z0-9._]+)@([a-z0-9.]+)\\.([a-z]{2,})", "").straight).isFalse();
        assertThat(code("^(ab)c[0-9]{2,4}$", "").straight).isTrue();
        assertThat(code("(a|b)c", "").straight).isFalse();
        assertThat(code("([a-z]+)[a-z]", "").straight).isFalse();
        assertThat(code("(a)\\1", "").straight).isFalse();
        assertThat(code("(?:ab)*", "").straight).isFalse();
        assertThat(code("[a-z]+?-", "").straight).isFalse();
    }

    /** The scan through the automata with groups, the pass on and off, and the work each counted. */
    private static long[] scan(String pattern, String subject, boolean onePass, List<List<Integer>> out) throws RegexError {
        Regex r = Probe.literal(pattern, "", Dialect.XPATH);
        RegexRun run = Probe.run(RegexRun.FORCE_DFA, false);
        run.noOnePass = !onePass;
        long before = run.work.total;
        out.addAll(Probe.scanIn(r, subject, 0, true, run));
        assertThat(run.straightPasses).isEqualTo(onePass ? out.size() : 0);
        return new long[] {run.work.total - before, run.steps};
    }

    @Test
    void thePassGivesTheVmsGroupsAndCountsTheVmsWork() throws RegexError {
        String subject = "AB-12 x Q-7 -9 ZZZ-0012345 A- -";
        for (String pattern : List.of("([A-Z]+)-([0-9]+)", "(([A-Z])[A-Z]*)-([0-9]{1,3})", "([A-Z]+)-([0-9]*)")) {
            List<List<Integer>> on = new ArrayList<>();
            List<List<Integer>> off = new ArrayList<>();
            long[] a = scan(pattern, subject, true, on);
            long[] b = scan(pattern, subject, false, off);
            assertThat(on).as(pattern).isEqualTo(off).isNotEmpty();
            assertThat(a).as(pattern).containsExactly(b);
        }
    }

    /**
     * The pass and the VM from one start, on runs that are equal before it: the same end, groups, work, steps and
     * allowance used. {@code grown} ints of stack are kept from an earlier call first, when it is not 0.
     */
    private static int sameAsTheVm(Code c, String subject, int start, RegexLimits limits, int grown) {
        int[] ends = new int[2];
        int[][] caps = new int[2][2 * (c.groups + 1)];
        long[][] counted = new long[2][];
        for (int i = 0; i < 2; i++) {
            RegexRun run = new RegexRun(limits, Probe.FREE);
            run.subject(subject);
            if (grown > 0) run.scratch(RegexRun.STACK, grown);
            long before = run.work.total;
            ends[i] = i == 0
                    ? Vm.straight(c, run, start, Long.MAX_VALUE, caps[i])
                    : Vm.find(c, run, start, false, Long.MAX_VALUE, false, caps[i]);
            counted[i] = new long[] {run.work.total - before, run.steps, run.used};
        }
        String what = subject + " from " + start;
        assertThat(ends[0]).as(what).isEqualTo(ends[1]);
        if (ends[1] >= 0) assertThat(caps[0]).as(what).containsExactly(caps[1]);
        assertThat(counted[0]).as(what).containsExactly(counted[1]);
        return ends[0];
    }

    @Test
    void aPathThatFailsCountsWhatTheVmCountsWhenItPopsItsFrames() throws RegexError {
        Code c = code("([A-Z]+)-([0-9]+)", "");
        RegexLimits d = RegexLimits.defaults();
        sameAsTheVm(c, "AB-x", 0, d, 0);
        sameAsTheVm(c, "ABx", 0, d, 0);
        sameAsTheVm(c, "AB-", 0, d, 0);
        sameAsTheVm(c, "xAB-1", 0, d, 0);
        sameAsTheVm(c, "xAB-12", 1, d, 0);
    }

    @Test
    void theStackBoundIsReadFromTheFramesTheVmWouldHold() throws RegexError {
        Code c = code("(a)".repeat(60), "");
        assertThat(c.straight).isTrue();
        String subject = "a".repeat(60);
        RegexLimits d = RegexLimits.defaults();
        assertThat(sameAsTheVm(c, subject, 0, d, 0)).isEqualTo(60);
        assertThat(sameAsTheVm(c, subject, 0, d, 8_192)).isEqualTo(60);
        // 122 saves hold 366 ints of frames, past a bound of 128: both stop there, whatever stack an earlier call kept
        RegexLimits small = new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(),
                d.dfaBuildWork(), d.backtrackSteps(), 512, d.cacheEntries(), d.cacheBytes(), d.literalDfaBytes());
        assertThat(sameAsTheVm(c, subject, 0, small, 0)).isEqualTo(Vm.ABORT_STACK);
        assertThat(sameAsTheVm(c, subject, 0, small, 8_192)).isEqualTo(Vm.ABORT_STACK);
    }

    @Test
    void aLongSpanIsChargedAsItIsReadAndCanBeInterrupted() throws RegexError {
        Regex r = Probe.literal("([a-z]+)-([0-9]+)", "", Dialect.XPATH);
        String subject = "a".repeat(1_000_000) + "-1";
        // the work the pass had counted when each charge came: it grows while the pass reads the span
        List<Long> seen = new ArrayList<>();
        RegexRun[] run = new RegexRun[1];
        run[0] = new RegexRun(RegexLimits.defaults(), units -> seen.add(run[0].used));
        run[0].force = RegexRun.FORCE_DFA;
        assertThat(r.scan(subject, true, run[0]).next()).isTrue();
        assertThat(run[0].straightPasses).isEqualTo(1);
        assertThat(seen.stream().filter(u -> u > 0).distinct().count()).isGreaterThan(3);
        // a meter that throws during the pass ends it
        RegexRun[] stopped = new RegexRun[1];
        stopped[0] = new RegexRun(RegexLimits.defaults(), units -> {
            if (stopped[0].used > 0) throw new Probe.Stop();
        });
        stopped[0].force = RegexRun.FORCE_DFA;
        assertThatThrownBy(() -> r.scan(subject, true, stopped[0]).next()).isInstanceOf(Probe.Stop.class);
        // the same work as the VM's
        RegexRun off = Probe.run(RegexRun.FORCE_DFA, false);
        off.noOnePass = true;
        r.scan(subject, true, off).next();
        RegexRun on = Probe.run(RegexRun.FORCE_DFA, false);
        r.scan(subject, true, on).next();
        assertThat(on.work.total).isEqualTo(off.work.total);
    }
}
