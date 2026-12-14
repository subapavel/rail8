package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Runs one pattern on one subject through every matcher the pattern may use, in every form of the subject, and holds
 * them to the same answer, with and without the search for the literal every match contains and the pass without a
 * stack for groups. Offsets are given in {@code char}s of the subject string.
 */
final class Probe {

    /** A meter that counts its calls and the fuel charged, and throws at a chosen call. */
    static final class Counting implements Meter {
        long calls;
        long fuel;
        long throwAt = -1;
        long fuelLimit = Long.MAX_VALUE;
        final List<Long> charges = new ArrayList<>();

        @Override
        public void charge(long units) {
            calls++;
            fuel += units;
            charges.add(units);
            if (calls == throwAt || fuel > fuelLimit) throw new Stop();
        }
    }

    /** What a meter throws to end the work, as the engine's deadline does. */
    static final class Stop extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Stop() { super("stopped by the meter", null, false, false); }
    }

    static final Meter FREE = units -> { };

    static final int[] FORCES = {RegexRun.AUTO, RegexRun.FORCE_VM, RegexRun.FORCE_LINEAR, RegexRun.FORCE_DFA};

    private Probe() {}

    static Regex literal(String pattern, String flags, Dialect dialect) throws RegexError {
        return new Regexes(RegexLimits.defaults()).literal(pattern, flags, dialect, FREE);
    }

    static Regex computed(String pattern, String flags, Dialect dialect) throws RegexError {
        return new Regexes(RegexLimits.defaults()).computed(pattern, flags, dialect, FREE);
    }

    static RegexRun run() { return new RegexRun(RegexLimits.defaults(), FREE); }

    /** The step bound of a run that forces the VM alone, which a pattern without back-references may meet. */
    static final long FORCED_VM_STEPS = 200_000;

    /** The runs of the VM alone that met their step bound, so had no answer to compare. */
    static long vmAloneBounded;

    /**
     * A run for {@code force} that searches the required literal on every span, however short, or never: the VM forced
     * alone gets a lower step bound.
     */
    static RegexRun run(int force, boolean prefilter) {
        RegexRun run = run(force);
        run.prefilterFrom = prefilter ? 0 : Integer.MAX_VALUE;
        return run;
    }

    /** A run for {@code force}: the VM forced alone gets a lower step bound. */
    static RegexRun run(int force) {
        RegexLimits d = RegexLimits.defaults();
        RegexLimits limits = force != RegexRun.FORCE_VM ? d : new RegexLimits(d.patternBytes(), d.nesting(),
                d.programBytes(), d.dfaStates(), d.dfaBuildWork(), FORCED_VM_STEPS, d.stackBytes(), d.cacheEntries(),
                d.cacheBytes(), d.literalDfaBytes());
        RegexRun run = new RegexRun(limits, FREE);
        run.force = force;
        return run;
    }

    /** The matchers a pattern may use, as values of {@link RegexRun#force}. */
    static int[] forces(Regex r) {
        if (r.kind == Regex.NONLINEAR) return new int[] {RegexRun.AUTO};
        if (r.kind == Regex.LINEAR) return new int[] {RegexRun.AUTO, RegexRun.FORCE_LINEAR, RegexRun.FORCE_DFA};
        return FORCES;
    }

    /** {@code matches} through every matcher and subject form; fails when two disagree. */
    static boolean matches(String pattern, String flags, Dialect dialect, String subject) throws RegexError {
        Boolean answer = null;
        for (Regex r : List.of(literal(pattern, flags, dialect), computed(pattern, flags, dialect))) {
            for (int force : forces(r)) {
                for (int form = 0; form < 3; form++) {
                    for (int variant = 0; variant < 3; variant++) {
                        boolean possessive = variant != 1;
                        boolean prefilter = variant != 2;
                        RegexRun run = run(force, prefilter);
                        run.noPossessive = !possessive;
                        boolean m;
                        try {
                            m = matchesIn(r, subject, form, run);
                        } catch (RegexLimit limit) {
                            if (force != RegexRun.FORCE_VM || r.kind == Regex.NONLINEAR) throw limit;
                            vmAloneBounded++;
                            continue;
                        }
                        String where = "matcher " + force + " form " + form + " possessive " + possessive + " prefilter " + prefilter;
                        if (answer == null) answer = m;
                        else assertThat(m).as(where).isEqualTo(answer);
                    }
                }
            }
        }
        return answer;
    }

    /** Matches in subject form 0 (String), 1 (UTF-8 bytes in a larger array) or 2 (ASCII bytes, when it is ASCII). */
    static boolean matchesIn(Regex r, String subject, int form, RegexRun run) {
        if (form == 0) return r.matches(subject, run);
        byte[] utf8 = framed(subject);
        boolean ascii = form == 2 && isAscii(subject);
        return r.matches(utf8, 3, utf8.length - 6, ascii, run);
    }

    /** The matches of a scan through every matcher and form: [start, end, group starts and ends...] each. */
    static List<List<Integer>> scan(String pattern, String flags, String subject) throws RegexError {
        List<List<Integer>> answer = null;
        for (Regex r : List.of(literal(pattern, flags, Dialect.XPATH), computed(pattern, flags, Dialect.XPATH))) {
            for (int force : forces(r)) {
                for (int form = 0; form < 3; form++) {
                    for (int variant = 0; variant < 4; variant++) {
                        boolean groups = variant != 2;
                        boolean prefilter = variant != 1;
                        boolean onePass = variant != 3;
                        RegexRun run = run(force, prefilter);
                        run.noOnePass = !onePass;
                        List<List<Integer>> got;
                        try {
                            got = scanIn(r, subject, form, groups, run);
                        } catch (RegexLimit limit) {
                            if (force != RegexRun.FORCE_VM || r.kind == Regex.NONLINEAR) throw limit;
                            vmAloneBounded++;
                            continue;
                        }
                        if (!groups) {
                            if (answer != null) assertThat(starts(got)).as("without groups, matcher " + force + " form " + form).isEqualTo(starts(answer));
                            continue;
                        }
                        if (answer == null) answer = got;
                        else assertThat(got).as("matcher " + force + " form " + form + " literal " + r.literal + " prefilter " + prefilter + " one pass " + onePass).isEqualTo(answer);
                    }
                }
            }
        }
        return answer;
    }

    private static List<List<Integer>> starts(List<List<Integer>> ms) {
        List<List<Integer>> out = new ArrayList<>();
        for (List<Integer> m : ms) out.add(m.subList(0, 2));
        return out;
    }

    static List<List<Integer>> scanIn(Regex r, String subject, int form, boolean groups, RegexRun run) {
        Scan s;
        int[] toChar;
        if (form == 0) {
            s = r.scan(subject, groups, run);
            toChar = null;
        } else {
            byte[] utf8 = framed(subject);
            s = r.scan(utf8, 3, utf8.length - 6, form == 2 && isAscii(subject), groups, run);
            toChar = byteToChar(subject);
        }
        List<List<Integer>> out = new ArrayList<>();
        int g = groups ? r.groupCount() : 0;
        while (s.next()) {
            int[] m = new int[2 + 2 * g];
            m[0] = s.start();
            m[1] = s.end();
            for (int i = 1; i <= g; i++) {
                m[2 * i] = s.start(i);
                m[2 * i + 1] = s.end(i);
            }
            List<Integer> row = new ArrayList<>();
            for (int v : m) row.add(toChar == null || v < 0 ? v : toChar[v]);
            out.add(row);
        }
        return out;
    }

    /** The subject's UTF-8 bytes with three bytes of padding each side, so no matcher may read outside its range. */
    static byte[] framed(String subject) {
        byte[] b = subject.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[b.length + 6];
        Arrays.fill(out, (byte) 'a');
        System.arraycopy(b, 0, out, 3, b.length);
        return out;
    }

    /** For each byte offset that starts a code point, the char offset. */
    static int[] byteToChar(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        int[] map = new int[b.length + 1];
        Arrays.fill(map, -2);
        int bi = 0;
        for (int ci = 0; ci < s.length(); ) {
            map[bi] = ci;
            int cp = s.codePointAt(ci);
            bi += new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
            ci += Character.charCount(cp);
        }
        map[b.length] = s.length();
        return map;
    }

    static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) >= 0x80) return false;
        return true;
    }
}
