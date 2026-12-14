package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The matchers agree: random patterns from the whole grammar, random flags and random subjects, with each matcher forced
 * in turn, give the same answers in every form of the subject. A part of the grammar is also held to
 * {@code java.util.regex}, which agrees with it there.
 */
class AgreementPropertyTest {

    private static final long SEED = Long.getLong("regex.seed", 20_261_214L);
    private static final int PATTERNS = Integer.getInteger("regex.patterns", 3_000);

    /** The alphabet: a newline and characters of one, two, three and four UTF-8 bytes. */
    private static final String[] CHARS = {"a", "b", "A", "\n", "é", "€", "😀"};
    private static final String[] WRITTEN = {"a", "b", "A", "\\n", "é", "€", "😀"};
    private static final String[] ESCAPES = {"\\s", "\\S", "\\w", "\\W", "\\d", "\\i", "\\c", "\\p{L}", "\\p{Lu}",
        "\\P{Ll}", "\\p{IsBasicLatin}", "\\p{So}", "\\P{Sc}"};
    private static final String[] QUANTIFIERS = {"?", "*", "+", "{0}", "{1}", "{2}", "{0,2}", "{1,3}", "{2,}", "{0,}"};

    @Test
    void theMatchersAgreeOnTheWholeGrammar() throws RegexError {
        Random rnd = new Random(SEED);
        int compiled = 0;
        for (int i = 0; i < PATTERNS; i++) {
            Gen g = new Gen(rnd);
            String pattern = g.regExp(0);
            String flags = flags(rnd);
            Regex r;
            try {
                r = Probe.literal(pattern, flags, Dialect.XPATH);
            } catch (RegexError e) {
                continue;
            }
            compiled++;
            boolean xsd = flags.isEmpty() && compiles(pattern, Dialect.XSD11);
            String where = "pattern /" + pattern + "/ flags " + flags + " seed " + SEED + " case " + i;
            try {
                assertThat(Probe.matches(pattern, flags, Dialect.XPATH, "")).as(where).isEqualTo(r.matchesEmpty());
                for (int k = 0; k < 6; k++) {
                    String subject = subject(rnd, k == 5 ? 40 : 9);
                    String w = where + " subject \"" + subject + "\"";
                    try {
                        Probe.matches(pattern, flags, Dialect.XPATH, subject);
                        walk(Probe.scan(pattern, flags, subject), w);
                        countedAndWrittenOut(pattern, flags, subject, w);
                        if (xsd) Probe.matches(pattern, "", Dialect.XSD11, subject);
                    } catch (AssertionError e) {
                        throw new AssertionError(w + ": " + e.getMessage(), e);
                    }
                }
            } catch (RegexLimit limit) {
                // a pattern with a back-reference may reach the step bound; its other answers were held equal
                assertThat(r.kind).as(where).isEqualTo(Regex.NONLINEAR);
            }
        }
        assertThat(compiled).isGreaterThan(PATTERNS / 2);
        assertThat(unbounded).as("subjects on which the VM alone met its step bound").isLessThan(PATTERNS / 100 + 1);
    }

    private static boolean compiles(String pattern, Dialect dialect) {
        try {
            Probe.literal(pattern, "", dialect);
            return true;
        } catch (RegexError e) {
            return false;
        }
    }

    /** A scan's matches never overlap and never start before the position the walk had reached. */
    private static void walk(List<List<Integer>> matches, String where) {
        int pos = 0;
        boolean afterEmpty = false;
        int lastStart = -1;
        for (List<Integer> row : matches) {
            int[] m = {row.get(0), row.get(1)};
            assertThat(m[0]).as(where).isGreaterThanOrEqualTo(pos);
            if (afterEmpty) assertThat(m[0]).as(where).isGreaterThan(lastStart);
            assertThat(m[1]).as(where).isGreaterThanOrEqualTo(m[0]);
            pos = m[1];
            afterEmpty = m[1] == m[0];
            lastStart = m[0];
        }
    }

    /** The subjects on which the VM alone met its step bound, so had no answer to compare. */
    private static int unbounded;
    /** The subjects on which java.util.regex passed its bound of reads, so had no answer to compare. */
    private static int javaGaveUp;

    /** A subject that java.util.regex may read at most {@code LIMIT} times. */
    private record Bounded(String s, int[] reads) implements CharSequence {
        static final int LIMIT = 10_000_000;

        static final class Exhausted extends RuntimeException {
            private static final long serialVersionUID = 1L;

            Exhausted() { super(null, null, false, false); }
        }

        Bounded(String s) { this(s, new int[1]); }

        @Override
        public char charAt(int index) {
            if (++reads[0] > LIMIT) throw new Exhausted();
            return s.charAt(index);
        }

        @Override
        public int length() { return s.length(); }

        @Override
        public CharSequence subSequence(int start, int end) { return s.subSequence(start, end); }

        @Override
        public String toString() { return s; }
    }

    /** The counted form and the written-out form of the VM's program accept the same strings as the linear matcher. */
    private static void countedAndWrittenOut(String pattern, String flags, String subject, String where)
            throws RegexError {
        Ctx ctx = new Ctx(Probe.FREE, RegexLimits.defaults());
        int[] groups = new int[1];
        Node tree = Parser.parse(pattern, Dialect.XPATH, Parser.flags(flags, Dialect.XPATH), ctx, new ArrayList<>(), groups);
        long size = Code.size(tree) + 1;
        if (size > Code.EXPAND_LIMIT || Code.hasBackref(tree)) return;
        Code counted = Code.compile(tree, groups[0], Code.EXPAND_LIMIT + 1, false, ctx);
        Code written = Code.compile(tree, groups[0], size, false, ctx);
        Expanded x = Expanded.of(tree, true, false, new Code.SetTable(), ctx.work);
        RegexRun run = Probe.run();
        run.subject(subject);
        int[] caps = new int[2 * (groups[0] + 1)];
        boolean a;
        boolean b;
        try {
            a = Vm.find(counted, run, 0, true, Long.MAX_VALUE, true, caps) >= 0;
            run.subject(subject);
            b = Vm.find(written, run, 0, true, Long.MAX_VALUE, true, caps) >= 0;
        } catch (RegexLimit limit) {
            // the VM alone, without the allowance that hands such a pattern to the linear matcher, met its step bound
            unbounded++;
            return;
        }
        run.subject(subject);
        boolean c = Pike.run(x, run, 0, true, true, -1, false, 2, caps) >= 0;
        assertThat(a).as(where + " counted against written out").isEqualTo(b);
        assertThat(b).as(where + " VM against the linear matcher").isEqualTo(c);
    }

    @Test
    void aPartOfTheGrammarAgreesWithJavaUtilRegex() throws RegexError {
        Random rnd = new Random(SEED + 1);
        for (int i = 0; i < PATTERNS; i++) {
            JavaGen g = new JavaGen(rnd);
            String pattern = g.sequence();
            boolean dotAll = rnd.nextBoolean();
            String flags = dotAll ? "s" : "";
            Pattern java = Pattern.compile(pattern, dotAll ? Pattern.DOTALL : 0);
            for (int k = 0; k < 6; k++) {
                StringBuilder sb = new StringBuilder();
                int len = rnd.nextInt(k == 5 ? 30 : 8);
                for (int j = 0; j < len; j++) sb.append("ab01c".charAt(rnd.nextInt(5)));
                String subject = sb.toString();
                String where = "pattern /" + pattern + "/ flags " + flags + " subject \"" + subject + "\" case " + i;
                if (Boolean.getBoolean("regex.trace")) System.err.println("TRACE " + where);
                Matcher m = java.matcher(new Bounded(subject));
                List<List<Integer>> expected = new ArrayList<>();
                try {
                    while (m.find()) {
                        List<Integer> row = new ArrayList<>(List.of(m.start(), m.end()));
                        for (int gi = 1; gi <= m.groupCount(); gi++) {
                            row.add(m.start(gi));
                            row.add(m.end(gi));
                        }
                        expected.add(row);
                    }
                } catch (Bounded.Exhausted e) {
                    // java.util.regex backtracks without a bound; past this many reads it gives no answer to compare
                    javaGaveUp++;
                    continue;
                }
                assertThat(Probe.matches(pattern, flags, Dialect.XPATH, subject)).as(where).isEqualTo(!expected.isEmpty());
                assertThat(Probe.scan(pattern, flags, subject)).as(where).isEqualTo(expected);
            }
        }
        assertThat(javaGaveUp).as("subjects on which java.util.regex gave no answer").isLessThan(PATTERNS / 100 + 1);
    }

    private static String flags(Random rnd) {
        StringBuilder f = new StringBuilder();
        for (char c : new char[] {'s', 'm', 'i', 'x'}) if (rnd.nextInt(3) == 0) f.append(c);
        if (rnd.nextInt(40) == 0) f.append('q');
        return f.toString();
    }

    private static String subject(Random rnd, int max) {
        StringBuilder sb = new StringBuilder();
        int len = rnd.nextInt(max + 1);
        for (int i = 0; i < len; i++) sb.append(CHARS[rnd.nextInt(CHARS.length)]);
        return sb.toString();
    }

    /** Patterns from the whole grammar of the XPATH dialect. */
    private static final class Gen {
        final Random rnd;
        int groups;
        final List<Integer> closed = new ArrayList<>();

        Gen(Random rnd) { this.rnd = rnd; }

        String regExp(int depth) {
            StringBuilder sb = new StringBuilder(branch(depth));
            while (rnd.nextInt(4) == 0) sb.append('|').append(branch(depth));
            return sb.toString();
        }

        String branch(int depth) {
            StringBuilder sb = new StringBuilder();
            int n = rnd.nextInt(4);
            for (int i = 0; i < n; i++) sb.append(piece(depth));
            return sb.toString();
        }

        String piece(int depth) {
            String atom = atom(depth);
            if (atom.equals("^") || atom.equals("$") || rnd.nextInt(3) != 0) return atom;
            String q = QUANTIFIERS[rnd.nextInt(QUANTIFIERS.length)];
            return atom + q + (rnd.nextInt(3) == 0 ? "?" : "");
        }

        String atom(int depth) {
            int k = rnd.nextInt(depth < 3 ? 12 : 9);
            switch (k) {
                case 0, 1, 2 -> {
                    return WRITTEN[rnd.nextInt(WRITTEN.length)];
                }
                case 3 -> {
                    return ".";
                }
                case 4 -> {
                    return charClass();
                }
                case 5 -> {
                    return ESCAPES[rnd.nextInt(ESCAPES.length)];
                }
                case 6 -> {
                    return rnd.nextBoolean() ? "^" : "$";
                }
                case 7, 8 -> {
                    if (closed.isEmpty()) return "b";
                    return "\\" + closed.get(rnd.nextInt(closed.size()));
                }
                default -> {
                    if (rnd.nextBoolean()) return "(?:" + regExp(depth + 1) + ")";
                    int g = ++groups;
                    String inner = regExp(depth + 1);
                    closed.add(g);
                    return "(" + inner + ")";
                }
            }
        }

        String charClass() {
            StringBuilder sb = new StringBuilder("[");
            if (rnd.nextBoolean()) sb.append('^');
            int n = 1 + rnd.nextInt(3);
            for (int i = 0; i < n; i++) {
                switch (rnd.nextInt(4)) {
                    case 0 -> sb.append("a-z");
                    case 1 -> sb.append("à-⃿");
                    case 2 -> sb.append(ESCAPES[rnd.nextInt(ESCAPES.length)]);
                    default -> sb.append(WRITTEN[rnd.nextInt(WRITTEN.length)]);
                }
            }
            if (rnd.nextInt(4) == 0) sb.append("-[b").append(WRITTEN[rnd.nextInt(WRITTEN.length)]).append(']');
            return sb.append(']').toString();
        }
    }

    /** Patterns in the part of the grammar where XPath and java.util.regex agree. */
    private static final class JavaGen {
        final Random rnd;
        int groups;
        /** Groups that every path through the pattern has passed. */
        final List<Integer> passed = new ArrayList<>();

        JavaGen(Random rnd) { this.rnd = rnd; }

        String sequence() {
            StringBuilder sb = new StringBuilder();
            if (rnd.nextInt(4) == 0) sb.append('^');
            int n = 1 + rnd.nextInt(4);
            for (int i = 0; i < n; i++) {
                if (!passed.isEmpty() && rnd.nextInt(5) == 0) {
                    sb.append('\\').append(passed.get(rnd.nextInt(passed.size())));
                    continue;
                }
                int before = groups;
                boolean quantified = rnd.nextInt(3) == 0;
                String item = item(0, !quantified);
                String q = quantified ? quantifier() : "";
                sb.append(item).append(q);
                if (!quantified && item.startsWith("(") && !item.startsWith("(?:") && groups == before + 1 && !item.contains("|")) {
                    passed.add(before + 1);
                }
            }
            if (rnd.nextInt(4) == 0) sb.append('$');
            return sb.toString();
        }

        /**
         * An item that cannot match the zero-length string; {@code nested} allows capturing groups inside it. Inside a
         * quantified item java.util.regex keeps a group that an attempt set and then left by backtracking, so such items
         * capture only at their top.
         */
        String item(int depth, boolean nested) {
            int k = rnd.nextInt(depth < 2 ? 6 : 4);
            switch (k) {
                case 0 -> {
                    return String.valueOf("ab01".charAt(rnd.nextInt(4)));
                }
                case 1 -> {
                    return rnd.nextBoolean() ? "[ab]" : rnd.nextBoolean() ? "[^a]" : "[a-c0]";
                }
                case 2 -> {
                    return ".";
                }
                case 3 -> {
                    return "0";
                }
                default -> {
                    int before = groups;
                    StringBuilder sb = new StringBuilder(item(depth + 1, nested));
                    if (rnd.nextBoolean()) sb.append(item(depth + 1, nested));
                    if (rnd.nextInt(3) == 0) sb.append('|').append(item(depth + 1, nested));
                    if (rnd.nextBoolean() || (!nested && depth > 0)) return "(?:" + sb + ")";
                    if (!nested && groups != before) return "(?:" + sb + ")";
                    groups++;
                    return "(" + sb + ")";
                }
            }
        }

        String quantifier() {
            String[] q = {"?", "*", "+", "{1,2}", "{0,3}", "{2}"};
            return q[rnd.nextInt(q.length)] + (rnd.nextInt(3) == 0 ? "?" : "");
        }
    }
}
