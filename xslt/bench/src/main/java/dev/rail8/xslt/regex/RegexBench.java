package dev.rail8.xslt.regex;

import dev.rail8.xslt.OneCall;
import net.sf.saxon.Configuration;
import net.sf.saxon.regex.RegexIterator;
import net.sf.saxon.regex.RegularExpression;
import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.QName;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.XPathCompiler;
import net.sf.saxon.s9api.XPathSelector;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmItem;
import net.sf.saxon.s9api.XdmValue;
import net.sf.saxon.str.StringView;
import net.sf.saxon.str.UnicodeString;
import net.sf.saxon.trans.XPathException;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.OptionsBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * The regex package against Saxon's, the reference, on the same subjects in the same run, one thread: rows R1 to R17
 * of the engine's speed targets. A method {@code rNNEngine…} runs this engine, {@code rNNReference…} runs Saxon
 * through its public interface ({@link Configuration#compileRegularExpression}); a row's ratio is the reference's time
 * over the engine's. R16 calls the functions as XPath expressions of each processor.
 *
 * <p>Usage: {@code java -cp benchmarks.jar dev.rail8.xslt.regex.RegexBench <out-dir>} runs every row with the allocation
 * profiler, writes {@code regex.tsv} and {@code REGEX.md} into the directory, and exits with status 1 when a row is
 * slower than the reference: the reference is the floor. A row that beats the reference but misses its target is
 * reported as a miss, not a failure.
 */
@Fork(value = 1, jvmArgsAppend = {"-Xms2g", "-Xmx2g"})
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class RegexBench {

    static final Meter FREE = units -> { };
    static final RegexLimits LIMITS = RegexLimits.defaults();

    static final String P1 = "[A-Z]{2}[0-9]{2}[A-Z0-9]{1,30}";
    static final String P2 = "\\d{4}-\\d{2}-\\d{2}";
    static final String P3 = "ERROR|WARN|FATAL";
    static final String P4 = "[a-z0-9._]+@[a-z0-9.]+\\.[a-z]{2,}";
    static final String P5 = "([A-Z]+)-([0-9]+)";
    static final String P6 = ",\\s*";
    static final String P7 = "[0-9]{3}-[0-9]{4}X";
    static final String P8 = "([a-z0-9._]+)@([a-z0-9.]+)\\.([a-z]{2,})";
    static final String P15 = "(\\w+) \\1";
    /** A linear pattern that is not plain: its loop's body can match the zero-length string. */
    static final String PNP = "(\\s*[a-z]*)*@";

    /** The patterns of R10 and R13 by row: pattern, flags, dialect. */
    static final Map<String, String[]> PATTERNS = Map.of(
            "R1", new String[] {P1, "", "XSD11"},
            "R2", new String[] {P2, "", "XSD11"},
            "R3", new String[] {P3, "", "XPATH"},
            "R4", new String[] {P4, "", "XPATH"},
            "R5", new String[] {P5, "", "XPATH"},
            "R6", new String[] {P6, "", "XPATH"},
            "R7", new String[] {P7, "", "XPATH"},
            "R8", new String[] {P8, "", "XPATH"},
            "R15", new String[] {P15, "", "XPATH"});

    static RegularExpression saxon(Configuration config, String pattern, String flags, String dialect) {
        try {
            return config.compileRegularExpression(StringView.of(pattern), flags, dialect.equals("XPATH") ? "XP31" : dialect,
                    new ArrayList<>());
        } catch (XPathException e) {
            throw new IllegalStateException(e);
        }
    }

    static Regex engine(Regexes regexes, String pattern, String flags, String dialect, boolean literal) {
        try {
            Dialect d = Dialect.valueOf(dialect);
            return literal ? regexes.literal(pattern, flags, d, FREE) : regexes.computed(pattern, flags, d, FREE);
        } catch (RegexError e) {
            throw new IllegalStateException(e);
        }
    }

    /** The subjects, the prepared patterns of both processors, and the runs; one per thread. */
    @State(Scope.Thread)
    public static class Data {
        static final int N = 64;

        final Configuration config = new Configuration();
        final RegexRun run = new RegexRun(LIMITS, FREE);
        final RegexRun vm = new RegexRun(LIMITS, FREE);
        int i;

        String[] r1, r2, r3, r4, r5, r9a, r9b, r9c, r14a, r14b, r15;
        String r6, r7, r8;
        UnicodeString[] u1, u2, u3, u4, u5, u9a, u9b, u9c, u14a, u14b, u15;
        UnicodeString u6, u7, u8;
        Regex e1, e2, e3, e4, e5, e6, e7, e8, e8g, e14a, e14b, e15;
        RegularExpression s1, s2, s3, s4, s5, s6, s7, s8g, s14a, s14b, s15;

        @Setup(Level.Trial)
        public void setUp() {
            vm.force = RegexRun.FORCE_VM;
            Random rnd = new Random(20261214);
            r1 = fill(() -> code(rnd));
            r2 = fill(() -> String.format(Locale.ROOT, "%04d-%02d-%02d", 1900 + rnd.nextInt(200), 1 + rnd.nextInt(12),
                    1 + rnd.nextInt(28)));
            r3 = fill(() -> line(rnd, 120, rnd.nextInt(4) == 0 ? new String[] {"ERROR", "WARN", "FATAL"}[rnd.nextInt(3)] : null,
                    WORDS));
            r4 = fill(() -> line(rnd, 80, rnd.nextBoolean() ? email(rnd) : null, WORDS));
            r5 = fill(() -> row(rnd, WORDS));
            r9a = fill(() -> code(rnd).substring(0, 21) + "Ä");
            r9b = fill(() -> line(rnd, 80, rnd.nextBoolean() ? email(rnd) : null, WIDE));
            r9c = fill(() -> row(rnd, WIDE));
            r14a = fill(() -> mixCase(rnd, code(rnd)));
            r14b = fill(() -> line(rnd, 80, rnd.nextBoolean() ? mixCase(rnd, email(rnd)) : null, WORDS));
            r15 = fill(() -> {
                String w = WORDS[rnd.nextInt(WORDS.length)];
                return line(rnd, 80, rnd.nextInt(4) == 0 ? w + " " + w : null, WORDS);
            });
            StringBuilder b = new StringBuilder();
            while (b.length() < 1_000_000) b.append(WORDS[rnd.nextInt(WORDS.length)]).append(SEPARATORS[rnd.nextInt(3)]);
            r6 = b.substring(0, 1_000_000);
            b.setLength(0);
            while (b.length() < 1_000_000) {
                b.append(String.format(Locale.ROOT, "%03d-%04d", rnd.nextInt(1000), rnd.nextInt(10_000)))
                        .append(rnd.nextBoolean() ? "Y " : " 12-34 ");
            }
            r7 = b.substring(0, 1_000_000);
            b.setLength(0);
            while (b.length() < 80_000) b.append(line(rnd, 80, rnd.nextBoolean() ? email(rnd) : null, WORDS)).append('\n');
            r8 = b.toString();

            u1 = wrap(r1);
            u2 = wrap(r2);
            u3 = wrap(r3);
            u4 = wrap(r4);
            u5 = wrap(r5);
            u9a = wrap(r9a);
            u9b = wrap(r9b);
            u9c = wrap(r9c);
            u14a = wrap(r14a);
            u14b = wrap(r14b);
            u15 = wrap(r15);
            u6 = StringView.of(r6);
            u7 = StringView.of(r7);
            u8 = StringView.of(r8);

            Regexes regexes = new Regexes(LIMITS);
            e1 = engine(regexes, P1, "", "XSD11", true);
            e2 = engine(regexes, P2, "", "XSD11", true);
            e3 = engine(regexes, P3, "", "XPATH", true);
            e4 = engine(regexes, P4, "", "XPATH", true);
            e5 = engine(regexes, P5, "", "XPATH", true);
            e6 = engine(regexes, P6, "", "XPATH", true);
            e7 = engine(regexes, P7, "", "XPATH", true);
            e8 = e4;
            e8g = engine(regexes, P8, "", "XPATH", true);
            e14a = engine(regexes, "^" + P1 + "$", "i", "XPATH", true);
            e14b = engine(regexes, P4, "i", "XPATH", true);
            e15 = engine(regexes, P15, "", "XPATH", true);
            s1 = saxon(config, P1, "", "XSD11");
            s2 = saxon(config, P2, "", "XSD11");
            s3 = saxon(config, P3, "", "XPATH");
            s4 = saxon(config, P4, "", "XPATH");
            s5 = saxon(config, P5, "", "XPATH");
            s6 = saxon(config, P6, "", "XPATH");
            s7 = saxon(config, P7, "", "XPATH");
            s8g = saxon(config, P8, "", "XPATH");
            s14a = saxon(config, "^" + P1 + "$", "i", "XPATH");
            s14b = saxon(config, P4, "i", "XPATH");
            s15 = saxon(config, P15, "", "XPATH");
            check();
        }

        /** Both processors give the same answers on every subject, so each row times the same work. */
        private void check() {
            same(r1, u1, e1, s1);
            same(r2, u2, e2, s2);
            same(r3, u3, e3, s3);
            same(r4, u4, e4, s4);
            same(r9a, u9a, e1, s1);
            same(r9b, u9b, e4, s4);
            same(r14a, u14a, e14a, s14a);
            same(r14b, u14b, e14b, s14b);
            same(r15, u15, e15, s15);
            for (int k = 0; k < N; k++) {
                if (engineGroups(e5, r5[k], run) != referenceGroups(s5, u5[k])
                        || engineGroups(e5, r9c[k], run) != referenceGroups(s5, u9c[k])) {
                    throw new IllegalStateException("R5 differs on " + r5[k] + " or " + r9c[k]);
                }
            }
            if (engineCount(e6, r6, run, false) != referenceCount(s6, u6)) throw new IllegalStateException("R6 differs");
            if (e7.matches(r7, run) || s7.containsMatch(u7)) throw new IllegalStateException("R7's subject matches");
            int matches = engineCount(e8, r8, run, false);
            if (matches != referenceCount(s4, u8) || matches != engineCount(e8g, r8, run, true) || matches == 0) {
                throw new IllegalStateException("R8 differs");
            }
        }

        private void same(String[] subjects, UnicodeString[] wrapped, Regex e, RegularExpression s) {
            boolean xsd = e.xsd;
            int yes = 0;
            for (int k = 0; k < N; k++) {
                boolean a = e.matches(subjects[k], run);
                boolean b = xsd ? s.matches(wrapped[k]) : s.containsMatch(wrapped[k]);
                if (a != b) throw new IllegalStateException("the processors differ on " + subjects[k]);
                if (a) yes++;
            }
            if (yes == 0 && subjects != r9a) throw new IllegalStateException("no subject matches " + subjects[0]);
        }

        int next() { return i++ & (N - 1); }
    }

    static final String[] WORDS = {"user", "login", "request", "completed", "in", "ms", "order", "id", "the", "status",
        "ok", "sent", "queue", "retry", "after", "of", "to", "node", "flow", "message"};
    static final String[] WIDE = {"Grüße", "naïve", "café", "Straße", "über", "Ärger", "user", "login", "the", "ok",
        "status", "Æsir", "smörgåsbord", "日本", "Ελλάδα", "order", "id", "of", "to", "flow"};
    static final String[] SEPARATORS = {",", ", ", ",   "};

    static String[] fill(java.util.function.Supplier<String> one) {
        String[] out = new String[Data.N];
        for (int k = 0; k < out.length; k++) out[k] = one.get();
        return out;
    }

    static UnicodeString[] wrap(String[] s) {
        UnicodeString[] out = new UnicodeString[s.length];
        for (int k = 0; k < s.length; k++) out[k] = StringView.of(s[k]);
        return out;
    }

    /** 22 characters that match R1's pattern. */
    static String code(Random rnd) {
        StringBuilder b = new StringBuilder();
        for (int k = 0; k < 2; k++) b.append((char) ('A' + rnd.nextInt(26)));
        for (int k = 0; k < 2; k++) b.append((char) ('0' + rnd.nextInt(10)));
        String alnum = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        for (int k = 0; k < 18; k++) b.append(alnum.charAt(rnd.nextInt(alnum.length())));
        return b.toString();
    }

    static String email(Random rnd) {
        return WORDS[rnd.nextInt(WORDS.length)] + "." + WORDS[rnd.nextInt(WORDS.length)] + "@"
                + WORDS[rnd.nextInt(WORDS.length)] + ".example." + new String[] {"com", "org", "de"}[rnd.nextInt(3)];
    }

    static String mixCase(Random rnd, String s) {
        StringBuilder b = new StringBuilder(s);
        for (int k = 0; k < b.length(); k++) {
            if (rnd.nextBoolean()) b.setCharAt(k, Character.toUpperCase(b.charAt(k)));
            else b.setCharAt(k, Character.toLowerCase(b.charAt(k)));
        }
        return b.toString();
    }

    /** A line of words of the given length, with {@code insert} inside it when it is not null. */
    static String line(Random rnd, int length, String insert, String[] words) {
        StringBuilder b = new StringBuilder();
        int at = insert == null ? -1 : rnd.nextInt(Math.max(1, length - insert.length() - 1));
        while (b.length() < length) {
            if (at >= 0 && b.length() >= at) {
                b.append(insert).append(' ');
                at = -1;
            } else {
                b.append(words[rnd.nextInt(words.length)]).append(' ');
            }
        }
        if (at >= 0) b.append(insert);
        String s = b.toString();
        int end = insert == null ? length : Math.max(length, s.indexOf(insert) + insert.length());
        return s.substring(end - length, end);
    }

    /** A row of 40 characters with codes such as {@code AB-12} among words. */
    static String row(Random rnd, String[] words) {
        StringBuilder b = new StringBuilder();
        while (b.length() < 40) {
            if (rnd.nextInt(3) == 0) {
                b.append(words[rnd.nextInt(words.length)]);
            } else {
                int letters = 1 + rnd.nextInt(4);
                for (int k = 0; k < letters; k++) b.append((char) ('A' + rnd.nextInt(26)));
                b.append('-').append(rnd.nextInt(10_000));
            }
            b.append(' ');
        }
        return b.substring(0, 40);
    }

    static int engineGroups(Regex r, String s, RegexRun run) {
        Scan scan = r.scan(s, true, run);
        int h = 0;
        while (scan.next()) h += scan.end(1) - scan.start(1) + scan.end(2) - scan.start(2);
        return h;
    }

    static int referenceGroups(RegularExpression r, UnicodeString s) {
        RegexIterator it = r.analyze(s);
        int h = 0;
        while (it.next() != null) {
            if (it.isMatching()) h += (int) (it.getRegexGroup(1).length() + it.getRegexGroup(2).length());
        }
        return h;
    }

    static int engineCount(Regex r, String s, RegexRun run, boolean groups) {
        Scan scan = r.scan(s, groups, run);
        int n = 0;
        while (scan.next()) n++;
        return n;
    }

    static int referenceCount(RegularExpression r, UnicodeString s) {
        RegexIterator it = r.analyze(s);
        int n = 0;
        while (it.next() != null) if (it.isMatching()) n++;
        return n;
    }

    // ---------------------------------------------------------------- R1, R2: whole match of a short subject, prepared

    @Benchmark
    public boolean r01Engine(Data d) { return d.e1.matches(d.r1[d.next()], d.run); }

    @Benchmark
    public boolean r01Reference(Data d) { return d.s1.matches(d.u1[d.next()]); }

    @Benchmark
    public boolean r02Engine(Data d) { return d.e2.matches(d.r2[d.next()], d.run); }

    @Benchmark
    public boolean r02Reference(Data d) { return d.s2.matches(d.u2[d.next()]); }

    // ---------------------------------------------------------------- R3, R4: fn:matches on lines

    @Benchmark
    public boolean r03Engine(Data d) { return d.e3.matches(d.r3[d.next()], d.run); }

    @Benchmark
    public boolean r03Reference(Data d) { return d.s3.containsMatch(d.u3[d.next()]); }

    @Benchmark
    public boolean r04Engine(Data d) { return d.e4.matches(d.r4[d.next()], d.run); }

    @Benchmark
    public boolean r04Reference(Data d) { return d.s4.containsMatch(d.u4[d.next()]); }

    // ---------------------------------------------------------------- R5: every match and both groups in a row

    @Benchmark
    public int r05Engine(Data d) { return engineGroups(d.e5, d.r5[d.next()], d.run); }

    @Benchmark
    public int r05Reference(Data d) { return referenceGroups(d.s5, d.u5[d.next()]); }

    // ---------------------------------------------------------------- R6, R7: 1 MB

    @Benchmark
    public int r06Engine(Data d) { return engineCount(d.e6, d.r6, d.run, false); }

    @Benchmark
    public int r06Reference(Data d) { return referenceCount(d.s6, d.u6); }

    @Benchmark
    public boolean r07Engine(Data d) { return d.e7.matches(d.r7, d.run); }

    @Benchmark
    public boolean r07Reference(Data d) { return d.s7.containsMatch(d.u7); }

    // ---------------------------------------------------------------- R8: every match in 80 KB, without and with groups

    @Benchmark
    public int r08Engine(Data d) { return engineCount(d.e8, d.r8, d.run, false); }

    @Benchmark
    public int r08Reference(Data d) { return referenceCount(d.s4, d.u8); }

    @Benchmark
    public int r08EngineGroups(Data d) {
        Scan scan = d.e8g.scan(d.r8, true, d.run);
        int h = 0;
        while (scan.next()) h += scan.end(1) - scan.start(1) + scan.end(2) - scan.start(2) + scan.end(3) - scan.start(3);
        return h;
    }

    @Benchmark
    public int r08ReferenceGroups(Data d) {
        RegexIterator it = d.s8g.analyze(d.u8);
        int h = 0;
        while (it.next() != null) {
            if (it.isMatching()) {
                h += (int) (it.getRegexGroup(1).length() + it.getRegexGroup(2).length() + it.getRegexGroup(3).length());
            }
        }
        return h;
    }

    // ---------------------------------------------------------------- R9: R1, R4, R5 on subjects that are not ASCII

    @Benchmark
    public boolean r09EngineR1(Data d) { return d.e1.matches(d.r9a[d.next()], d.run); }

    @Benchmark
    public boolean r09ReferenceR1(Data d) { return d.s1.matches(d.u9a[d.next()]); }

    @Benchmark
    public boolean r09EngineR4(Data d) { return d.e4.matches(d.r9b[d.next()], d.run); }

    @Benchmark
    public boolean r09ReferenceR4(Data d) { return d.s4.containsMatch(d.u9b[d.next()]); }

    @Benchmark
    public int r09EngineR5(Data d) { return engineGroups(d.e5, d.r9c[d.next()], d.run); }

    @Benchmark
    public int r09ReferenceR5(Data d) { return referenceGroups(d.s5, d.u9c[d.next()]); }

    // ---------------------------------------------------------------- R10, R13: compiling

    /** One pattern of the rows above, by row. */
    @State(Scope.Thread)
    public static class Cold {
        @Param({"R1", "R2", "R3", "R4", "R5", "R6", "R7", "R8", "R15"})
        public String row;

        final Configuration config = new Configuration();
        String[] pattern;

        @Setup(Level.Trial)
        public void setUp() { pattern = PATTERNS.get(row); }
    }

    /** {@code Regexes.computed} of a pattern the cache has not seen: a fresh compiler each time. */
    @Benchmark
    public Regex r10Engine(Cold c) { return engine(new Regexes(LIMITS), c.pattern[0], c.pattern[1], c.pattern[2], false); }

    @Benchmark
    public RegularExpression r10Reference(Cold c) { return saxon(c.config, c.pattern[0], c.pattern[1], c.pattern[2]); }

    /** {@code Regexes.literal}: the pattern with its automata. */
    @Benchmark
    public Regex r13Engine(Cold c) { return engine(new Regexes(LIMITS), c.pattern[0], c.pattern[1], c.pattern[2], true); }

    // ---------------------------------------------------------------- R11: R1, R4, R5 on the VM alone

    @Benchmark
    public boolean r11EngineR1(Data d) { return d.e1.matches(d.r1[d.next()], d.vm); }

    @Benchmark
    public boolean r11EngineR4(Data d) { return d.e4.matches(d.r4[d.next()], d.vm); }

    @Benchmark
    public int r11EngineR5(Data d) { return engineGroups(d.e5, d.r5[d.next()], d.vm); }

    // ---------------------------------------------------------------- R12: the linear-time cases at 1 MB

    /** The two patterns of the linear-time test, each on 1 MB of a character it never completes a match on. */
    @State(Scope.Thread)
    public static class Linear {
        @Param({"((a*)*)*c", "([A-Z]+)-([0-9]+)"})
        public String pattern;

        final RegexRun run = new RegexRun(LIMITS, FREE);
        String subject;
        Regex prepared;

        @Setup(Level.Trial)
        public void setUp() {
            subject = String.valueOf(pattern.startsWith("((") ? 'a' : 'A').repeat(1_000_000);
            prepared = engine(new Regexes(LIMITS), pattern, "", "XPATH", true);
        }
    }

    static boolean linear(Regex r, Linear l) { return r.matches(l.subject, l.run) | r.scan(l.subject, true, l.run).next(); }

    @Benchmark
    public boolean r12EnginePrepared(Linear l) { return linear(l.prepared, l); }

    @Benchmark
    public boolean r12EngineCold(Linear l) { return linear(engine(new Regexes(LIMITS), l.pattern, "", "XPATH", false), l); }

    // ---------------------------------------------------------------- R14: R1 and R4 under the flag i, which only XPATH has:
    // R1 runs there anchored at both ends

    @Benchmark
    public boolean r14EngineR1(Data d) { return d.e14a.matches(d.r14a[d.next()], d.run); }

    @Benchmark
    public boolean r14ReferenceR1(Data d) { return d.s14a.containsMatch(d.u14a[d.next()]); }

    @Benchmark
    public boolean r14EngineR4(Data d) { return d.e14b.matches(d.r14b[d.next()], d.run); }

    @Benchmark
    public boolean r14ReferenceR4(Data d) { return d.s14b.containsMatch(d.u14b[d.next()]); }

    // ---------------------------------------------------------------- R15: a back-reference

    @Benchmark
    public boolean r15Engine(Data d) { return d.e15.matches(d.r15[d.next()], d.run); }

    @Benchmark
    public boolean r15Reference(Data d) { return d.s15.containsMatch(d.u15[d.next()]); }

    // ---------------------------------------------------------------- R4, R5 and a pattern that is not plain, computed:
    // before the automata exist

    /** A compiler replaced every 64 calls: its computed patterns never reach the uses at which automata are built. */
    @State(Scope.Thread)
    public static class Fresh {
        Regexes regexes;
        int calls;

        /** {@code Regexes.computed} of {@code pattern}, on a fresh compiler at every 64th call. */
        Regex computed(String pattern) {
            if ((calls++ & (Data.N - 1)) == 0) regexes = new Regexes(LIMITS);
            return engine(regexes, pattern, "", "XPATH", false);
        }
    }

    @Benchmark
    public boolean r04EngineFresh(Data d, Fresh f) { return f.computed(P4).matches(d.r4[d.next()], d.run); }

    @Benchmark
    public int r05EngineFresh(Data d, Fresh f) { return engineGroups(f.computed(P5), d.r5[d.next()], d.run); }

    /** A linear pattern that is not plain, on R4's lines: the mean of 64 calls on a compiler, the first included. */
    @Benchmark
    public boolean nonPlainEngineFresh(Data d, Fresh f) { return f.computed(PNP).matches(d.r4[d.next()], d.run); }

    /** The same pattern's first call on a compiler, every time. */
    @Benchmark
    public boolean nonPlainEngineFirst(Data d) {
        return engine(new Regexes(LIMITS), PNP, "", "XPATH", false).matches(d.r4[d.next()], d.run);
    }

    // ---------------------------------------------------------------- a hit on a computed pattern

    /** A compiler that holds one computed pattern of the given length, and that pattern's text as a {@code char[]}. */
    @State(Scope.Thread)
    public static class Hit {
        @Param({"17", "34"})
        int units;
        Regexes regexes;
        char[] text;

        @Setup
        public void setup() {
            text = (units == 17 ? "[a-z]+@[a-z]+\\.co" : "[a-z]+@[a-z]+\\.(com|org|net)[0-9]*").toCharArray();
            if (text.length != units) throw new IllegalStateException("the pattern is " + text.length + " units");
            regexes = new Regexes(LIMITS);
            engine(regexes, new String(text), "", "XPATH", false);
        }
    }

    /** {@code Regexes.computed} on an equal {@code String} made for the call: what a run pays that computes its pattern. */
    @Benchmark
    public Regex hitEngine(Hit h) { return engine(h.regexes, new String(h.text), "", "XPATH", false); }

    // ---------------------------------------------------------------- R16: the whole call as an XPath expression

    /** R4 as fn:matches, R5 as fn:replace with $1 and R6 as fn:tokenize, compiled in each processor, $s bound per call. */
    @State(Scope.Thread)
    public static class Calls {
        static final String MATCHES = "matches($s, '" + P4 + "')";
        static final String REPLACE = "replace($s, '" + P5 + "', '$1')";
        static final String TOKENIZE = "tokenize($s, '" + P6 + "')";
        static final QName S = new QName("s");

        OneCall eMatches, eReplace, eTokenize;
        XPathSelector sMatches, sReplace, sTokenize;

        @Setup(Level.Trial)
        public void setUp(Data d) throws SaxonApiException {
            eMatches = new OneCall(MATCHES);
            eReplace = new OneCall(REPLACE);
            eTokenize = new OneCall(TOKENIZE);
            XPathCompiler xpath = new Processor(false).newXPathCompiler();
            xpath.declareVariable(S);
            sMatches = xpath.compile(MATCHES).load();
            sReplace = xpath.compile(REPLACE).load();
            sTokenize = xpath.compile(TOKENIZE).load();
            for (int k = 0; k < Data.N; k++) {
                same(eMatches, sMatches, d.r4[k]);
                same(eReplace, sReplace, d.r5[k]);
            }
            same(eTokenize, sTokenize, d.r6);
        }

        /** Both processors give the same strings for {@code s}. */
        private static void same(OneCall e, XPathSelector s, String subject) throws SaxonApiException {
            List<String> theirs = new ArrayList<>();
            for (XdmItem item : reference(s, subject)) theirs.add(item.getStringValue());
            if (!OneCall.strings(e.call(subject)).equals(theirs)) throw new IllegalStateException("R16 differs on " + subject);
        }
    }

    static XdmValue reference(XPathSelector s, String subject) throws SaxonApiException {
        s.setVariable(Calls.S, new XdmAtomicValue(subject));
        return s.evaluate();
    }

    @Benchmark
    public Object r16EngineMatches(Data d, Calls c) { return c.eMatches.call(d.r4[d.next()]); }

    @Benchmark
    public Object r16ReferenceMatches(Data d, Calls c) throws SaxonApiException { return reference(c.sMatches, d.r4[d.next()]); }

    @Benchmark
    public Object r16EngineReplace(Data d, Calls c) { return c.eReplace.call(d.r5[d.next()]); }

    @Benchmark
    public Object r16ReferenceReplace(Data d, Calls c) throws SaxonApiException { return reference(c.sReplace, d.r5[d.next()]); }

    @Benchmark
    public Object r16EngineTokenize(Data d, Calls c) { return c.eTokenize.call(d.r6); }

    @Benchmark
    public Object r16ReferenceTokenize(Data d, Calls c) throws SaxonApiException { return reference(c.sTokenize, d.r6); }

    // ---------------------------------------------------------------- R17: the slowest of the first 10 000 calls

    /** The slowest single call of the operation, in nanoseconds. */
    @State(Scope.Thread)
    @AuxCounters(AuxCounters.Type.EVENTS)
    public static class Slowest {
        public long slowestNanos;

        @Setup(Level.Iteration)
        public void clear() { slowestNanos = 0; }
    }

    /**
     * The first 10 000 calls of R4 as a computed pattern on a fresh compiler, each call the compile and the match: the
     * call that builds the automata is among them.
     */
    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @Warmup(iterations = 5)
    @Measurement(iterations = 20)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public int r17Engine(Data d, Slowest slowest) {
        Regexes regexes = new Regexes(LIMITS);
        int yes = 0;
        long worst = 0;
        for (int k = 0; k < 10_000; k++) {
            long t = System.nanoTime();
            if (engine(regexes, P4, "", "XPATH", false).matches(d.r4[k & (Data.N - 1)], d.run)) yes++;
            worst = Math.max(worst, System.nanoTime() - t);
        }
        slowest.slowestNanos = Math.max(slowest.slowestNanos, worst);
        return yes;
    }

    // ---------------------------------------------------------------- the gate

    /**
     * A row: the engine's benchmark, the reference's (null for a bound in time or a measurement only), the target (a ratio,
     * else a bound in time, else none), and the bytes allowed.
     */
    record Row(String id, String work, String engine, String reference, double ratio, double boundNanos, double bytes) { }

    static final List<Row> ROWS = List.of(
            new Row("R1", "whole match, 22 characters, prepared", "r01Engine", "r01Reference", 5, 0, 0),
            new Row("R2", "whole match, 10 characters, prepared", "r02Engine", "r02Reference", 5, 0, 0),
            new Row("R3", "matches ERROR|WARN|FATAL, 120-character lines", "r03Engine", "r03Reference", 10, 0, 0),
            new Row("R4", "matches the e-mail pattern, 80-character lines", "r04Engine", "r04Reference", 5, 0, 0),
            new Row("R5", "every match and both groups, 40-character rows", "r05Engine", "r05Reference", 7, 0, -1),
            new Row("R4", "the same, computed, on a compiler replaced every 64 calls", "r04EngineFresh", "r04Reference", 1, 0, -1),
            new Row("R5", "the same, computed, on a compiler replaced every 64 calls", "r05EngineFresh", "r05Reference", 1, 0, -1),
            new Row("R6", "every match of ,\\s* in 1 MB", "r06Engine", "r06Reference", 3, 0, -1),
            new Row("R7", "matches without a match in 1 MB", "r07Engine", "r07Reference", 20, 0, -1),
            new Row("R8", "every match of the e-mail pattern in 80 KB", "r08Engine", "r08Reference", 8, 0, -1),
            new Row("R8", "the same with three groups", "r08EngineGroups", "r08ReferenceGroups", 6, 0, -1),
            new Row("R9", "R1 on subjects not ASCII", "r09EngineR1", "r09ReferenceR1", 2, 0, -1),
            new Row("R9", "R4 on subjects not ASCII", "r09EngineR4", "r09ReferenceR4", 2, 0, -1),
            new Row("R9", "R5 on subjects not ASCII", "r09EngineR5", "r09ReferenceR5", 2, 0, -1),
            new Row("R10", "Regexes.computed, cold", "r10Engine", "r10Reference", 1, 0, -1),
            new Row("R11", "R1 on the VM alone", "r11EngineR1", "r01Reference", 2, 0, -1),
            new Row("R11", "R4 on the VM alone", "r11EngineR4", "r04Reference", 2, 0, -1),
            new Row("R11", "R5 on the VM alone", "r11EngineR5", "r05Reference", 2, 0, -1),
            new Row("R12", "test 4 at 1 MB, prepared", "r12EnginePrepared", null, 0, 100e6, -1),
            new Row("R12", "test 4 at 1 MB, cold", "r12EngineCold", null, 0, 100e6, -1),
            new Row("R13", "Regexes.literal, automata included", "r13Engine", "r10Reference", 0, 200e3, -1),
            new Row("R14", "R1 under the flag i", "r14EngineR1", "r14ReferenceR1", 3, 0, -1),
            new Row("R14", "R4 under the flag i", "r14EngineR4", "r14ReferenceR4", 3, 0, -1),
            new Row("R15", "matches (\\w+) \\1, 80-character lines", "r15Engine", "r15Reference", 2, 0, -1),
            new Row("R16", "R4 as fn:matches, the whole call", "r16EngineMatches", "r16ReferenceMatches", 3, 0, -1),
            new Row("R16", "R5 as fn:replace with $1, the whole call", "r16EngineReplace", "r16ReferenceReplace", 3, 0, -1),
            new Row("R16", "R6 as fn:tokenize, the whole call", "r16EngineTokenize", "r16ReferenceTokenize", 3, 0, -1),
            new Row("R17", "the first 10 000 calls of R4 computed from cold: the slowest call of 20 single shots (the bound is judged on the median of 60 shots interleaved with the previous code)", "r17Engine", null, 0, 1e6, -1),
            new Row("", "a linear pattern not plain, (\\s*[a-z]*)*@ on R4's lines, computed: its first call", "nonPlainEngineFirst", null, 0, 0, -1),
            new Row("", "the same: the mean of 64 calls on a compiler", "nonPlainEngineFresh", null, 0, 0, -1),
            new Row("", "Regexes.computed on an equal String made for the call, the pattern held: a hit", "hitEngine", null, 0, 0, -1));

    /** A measured benchmark: time in nanoseconds per operation, its error, bytes allocated per operation. */
    record Measured(double nanos, double error, double bytes) { }

    public static void main(String[] args) throws RunnerException, IOException {
        Path out = Path.of(args.length > 0 ? args[0] : ".");
        Map<String, Measured> m = new HashMap<>();
        for (RunResult r : new Runner(new OptionsBuilder()
                .include(RegexBench.class.getName() + "\\.")
                .addProfiler(GCProfiler.class)
                .build()).run()) {
            String name = r.getParams().getBenchmark();
            name = name.substring(name.lastIndexOf('.') + 1);
            String param = String.join(",", r.getParams().getParamsKeys().stream().map(r.getParams()::getParam).toList());
            Result<?> p = r.getPrimaryResult();
            double scale = toNanos(p.getScoreUnit());
            Result<?> alloc = r.getSecondaryResults().get("gc.alloc.rate.norm");
            double bytes = alloc == null ? Double.NaN : alloc.getScore();
            double nanos = p.getScore() * scale;
            double error = p.getScoreError() * scale;
            if (name.equals("r17Engine")) {
                // the slowest call of any measured single shot; JMH itself would add the iterations' counters up
                nanos = 0;
                error = 0;
                for (var fork : r.getBenchmarkResults()) {
                    for (var it : fork.getIterationResults()) {
                        nanos = Math.max(nanos, it.getSecondaryResults().get("slowestNanos").getScore());
                    }
                }
            }
            m.put(name + "|" + param, new Measured(nanos, error, bytes));
        }

        StringBuilder tsv = new StringBuilder("row\twork\tparams\tengine_ns\tengine_error_ns\tengine_bytes_per_op\treference_ns"
                + "\tratio\ttarget\tverdict\n");
        StringBuilder md = new StringBuilder("""
                # The regex package against Saxon

                Written by `dev.rail8.xslt.regex.RegexBench` from one run, one thread, JMH average time per operation
                (R17: the slowest single call of all its single shots). Ratio is the reference's time over the engine's.
                A row slower than the reference fails the run; a row that beats the reference but misses its target is a miss.

                - JDK: %s %s
                - Processors: %d

                | Row | Work | Params | Engine | Bytes per op | Saxon %s | Ratio | Target | Verdict |
                | --- | --- | --- | --- | --- | --- | --- | --- | --- |
                """.formatted(System.getProperty("java.vm.name"), System.getProperty("java.vm.version"),
                Runtime.getRuntime().availableProcessors(), net.sf.saxon.Version.getProductVersion()));
        boolean below = false;
        for (Row row : ROWS) {
            for (Map.Entry<String, Measured> e : m.entrySet().stream().filter(x -> x.getKey().startsWith(row.engine + "|"))
                    .sorted(Map.Entry.comparingByKey()).toList()) {
                String param = e.getKey().substring(row.engine.length() + 1);
                Measured eng = e.getValue();
                Measured ref = row.reference == null ? null : m.get(row.reference + "|" + param);
                String target;
                String verdict;
                double ratio = Double.NaN;
                if (ref != null) ratio = ref.nanos / eng.nanos;
                if (row.ratio > 0) {
                    target = row.ratio + " ×" + (row.bytes == 0 ? "; 0 B" : "");
                    boolean met = ratio >= row.ratio && (row.bytes != 0 || eng.bytes < 1);
                    verdict = ratio < 1 ? "BELOW THE REFERENCE" : met ? "met" : "miss";
                    below |= ratio < 1;
                } else if (row.boundNanos == 0) {
                    target = "";
                    verdict = "measured";
                } else {
                    target = "under " + human(row.boundNanos);
                    verdict = eng.nanos < row.boundNanos ? "met" : "miss";
                }
                tsv.append(String.join("\t", row.id, row.work, param, fmt(eng.nanos), fmt(eng.error), fmt(eng.bytes),
                        ref == null ? "" : fmt(ref.nanos), Double.isNaN(ratio) ? "" : fmt(ratio), target, verdict)).append('\n');
                md.append("| ").append(String.join(" | ", row.id, row.work.replace("|", "\\|"), param.replace("|", "\\|"),
                        human(eng.nanos) + " ± " + human(eng.error), Double.isNaN(eng.bytes) ? "" : fmt(eng.bytes),
                        ref == null ? "" : human(ref.nanos), Double.isNaN(ratio) ? "" : String.format(Locale.ROOT, "%.1f", ratio),
                        target, verdict)).append(" |\n");
            }
        }
        Files.createDirectories(out);
        Files.writeString(out.resolve("regex.tsv"), tsv.toString(), StandardCharsets.UTF_8);
        Files.writeString(out.resolve("REGEX.md"), md.toString(), StandardCharsets.UTF_8);
        System.out.print(md);
        if (below) {
            System.err.println("a row is slower than the reference");
            System.exit(1);
        }
    }

    static double toNanos(String unit) {
        return switch (unit) {
            case "ns/op" -> 1;
            case "us/op" -> 1e3;
            case "ms/op" -> 1e6;
            case "s/op" -> 1e9;
            default -> throw new IllegalStateException("unit " + unit);
        };
    }

    static String fmt(double v) { return String.format(Locale.ROOT, "%.3f", v); }

    static String human(double nanos) {
        if (nanos < 1e3) return String.format(Locale.ROOT, "%.1f ns", nanos);
        if (nanos < 1e6) return String.format(Locale.ROOT, "%.2f µs", nanos / 1e3);
        return String.format(Locale.ROOT, "%.2f ms", nanos / 1e6);
    }
}
