package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The pass without a stack, on random programs that make no choice: from every start, under every stack bound and an
 * allowance, it ends where the VM ends, with the VM's groups, work, steps and count, and stops where the VM stops for
 * its stack or its allowance; a walk with groups answers and is charged the same with the pass switched off.
 */
class PassWithoutStackTest {

    private static final String[] ITEMS = {"a", "b", "\u4E2D", "[a-z]", "[0-9]", "\u4E2D*", "[0-9]+", "b{2,3}",
        "[a-z]{0,4}", "-", "x"};

    private static RegexLimits stack(long bytes) {
        RegexLimits d = RegexLimits.defaults();
        return new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(), d.dfaBuildWork(),
                d.backtrackSteps(), bytes, d.cacheEntries(), d.cacheBytes(), d.literalDfaBytes());
    }

    private static final List<RegexLimits> STACKS = List.of(RegexLimits.defaults(), stack(64), stack(256), stack(1_000));

    /** A random pattern of items, some in groups, nested at most twice. */
    private static String pattern(Random rnd, int depth) {
        StringBuilder p = new StringBuilder();
        int n = 1 + rnd.nextInt(5);
        for (int i = 0; i < n; i++) {
            if (depth < 2 && rnd.nextInt(3) == 0) p.append('(').append(pattern(rnd, depth + 1)).append(')');
            else p.append(ITEMS[rnd.nextInt(ITEMS.length)]);
        }
        return p.toString();
    }

    private static String subject(Random rnd) {
        String alphabet = "ab\u4E2Dxz09-";
        StringBuilder s = new StringBuilder();
        int n = rnd.nextInt(24);
        for (int i = 0; i < n; i++) s.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
        return s.toString();
    }

    /** The pass and the VM from {@code start} on equal runs: what each answers and counts. */
    private static void same(Regex r, Rule.Subject subject, int start, RegexLimits limits, long allowance, String where) {
        int[] ends = new int[2];
        int[][] caps = new int[2][2 * (r.groupCount() + 1)];
        List<List<Long>> counted = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            RegexRun run = new RegexRun(limits, Probe.FREE);
            if (subject.form() == 0) {
                run.subject(subject.text());
            } else {
                byte[] b = subject.bytes();
                run.subject(b, 3, b.length - 6, subject.form() == 2);
            }
            run.used = 0;
            run.allow = allowance;
            run.grows = false;
            run.from = start;
            ends[i] = i == 0 ? Vm.straight(r.code, run, start, caps[i]) : Vm.find(r.code, run, start, false, false, caps[i]);
            counted.add(List.of(run.free.total, run.steps, run.used, ends[i] >= 0 ? run.attemptWork : -1));
        }
        String what = where + " from " + start + " allowance " + allowance;
        assertThat(ends[0]).as(what).isEqualTo(ends[1]);
        if (ends[1] >= 0) assertThat(caps[0]).as(what).containsExactly(caps[1]);
        assertThat(counted.get(0)).as(what).isEqualTo(counted.get(1));
    }

    /** The matches, groups and fuel of a walk with groups. */
    private static List<Object> walk(Regex r, Rule.Subject subject, RegexLimits limits, boolean pass) {
        Probe.Counting meter = new Probe.Counting();
        RegexRun run = new RegexRun(limits, meter);
        run.noOnePass = !pass;
        List<Object> out = new ArrayList<>();
        Scan s = subject.scan(r, true, run);
        while (s.next()) {
            List<Integer> m = new ArrayList<>(List.of(s.start(), s.end()));
            for (int g = 1; g <= r.groupCount(); g++) {
                m.add(s.start(g));
                m.add(s.end(g));
            }
            out.add(m);
            out.add(meter.fuel);
        }
        out.add(meter.fuel);
        return out;
    }

    @Test
    void thePassCountsAsTheVmUnderEveryStackBound() throws RegexError {
        Random rnd = new Random(ChargeByRuleTest.SEED + 4);
        int straight = 0;
        for (int i = 0; i < 3_000; i++) {
            String p = pattern(rnd, 0);
            for (RegexLimits limits : STACKS) {
                Regex r = new Regexes(limits).literal(p, "", Dialect.XPATH, Probe.FREE);
                if (!r.code.straight) continue;
                straight++;
                for (int k = 0; k < 4; k++) {
                    String text = subject(rnd);
                    for (Rule.Subject subject : Rule.forms(text)) {
                        String where = "/" + p + "/ stack " + limits.stackBytes() + " form " + subject.form() + " \"" + text + "\"";
                        int end = subject.end();
                        // the starts the VM attempts: the pass is called only on a match the automata located
                        for (int start = subject.base(); end - start >= r.code.minLen; start++) {
                            if (r.code.anchored && start != subject.base()) break;
                            same(r, subject, start, limits, Long.MAX_VALUE, where);
                            same(r, subject, start, limits, rnd.nextInt(12), where);
                        }
                        assertThat(walk(r, subject, limits, true)).as(where).isEqualTo(walk(r, subject, limits, false));
                    }
                }
            }
        }
        assertThat(straight).isGreaterThan(1_000);
    }

    @Test
    void aSpanOfMoreThanAChunkOfThreeByteCharactersCountsAsTheVm() throws RegexError {
        String text = "x" + "\u4E2D".repeat(12_000) + "-7";
        for (RegexLimits limits : STACKS) {
            Regex r = new Regexes(limits).literal("x([\u4E2D]*)-([0-9])", "", Dialect.XPATH, Probe.FREE);
            assertThat(r.code.straight).isTrue();
            for (Rule.Subject subject : Rule.forms(text)) {
                String where = "stack " + limits.stackBytes() + " form " + subject.form();
                same(r, subject, subject.base(), limits, Long.MAX_VALUE, where);
                same(r, subject, subject.base(), limits, 5_000, where);
                assertThat(walk(r, subject, limits, true)).as(where).isEqualTo(walk(r, subject, limits, false));
            }
        }
    }
}
