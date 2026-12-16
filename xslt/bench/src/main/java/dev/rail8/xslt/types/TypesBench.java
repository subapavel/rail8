package dev.rail8.xslt.types;

import dev.rail8.xslt.regex.Meter;
import dev.rail8.xslt.regex.RegexLimits;
import dev.rail8.xslt.regex.RegexRun;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.schema.XsdVersion;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.XdmError;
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
import java.util.function.IntFunction;
import net.sf.saxon.Configuration;
import net.sf.saxon.lib.ConversionRules;
import net.sf.saxon.str.StringView;
import net.sf.saxon.str.UnicodeString;
import net.sf.saxon.trans.XPathException;
import net.sf.saxon.type.BuiltInAtomicType;
import net.sf.saxon.type.BuiltInListType;
import net.sf.saxon.type.ConversionResult;
import net.sf.saxon.type.Converter;
import net.sf.saxon.type.StringConverter;
import net.sf.saxon.type.ValidationFailure;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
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

/**
 * The check of a value against a simple type, the work a typed value costs on every message, against Saxon-HE's
 * conversions on the same values in the same run, one thread. Rows T1 to T13 cast to a built-in derived type, from a
 * literal or from a value of the same primitive: {@code tNNEngine} runs {@link SimpleTypes#cast}, {@code tNNReference}
 * Saxon's converter of the same type; a row's ratio is the reference's time over the engine's. Rows U1 to U5 check
 * literals against user types with facets; Saxon-HE has no schema processor, so they are reported without a
 * reference.
 *
 * <p>Usage: {@code java -cp benchmarks.jar dev.rail8.xslt.types.TypesBench <out-dir>} runs every row with the allocation
 * profiler, writes {@code types.tsv} and {@code TYPES.md} into the directory, and exits with status 1 when a row with a
 * reference is slower than it: the reference is the floor.
 */
@Fork(value = 1, jvmArgsAppend = {"-Xms2g", "-Xmx2g"})
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class TypesBench {

    static final Meter FREE = units -> { };
    static final int N = 64;

    /** The literals and values of each row and both processors' types and converters; one per thread. */
    @State(Scope.Thread)
    public static class Data {
        final Configuration config = new Configuration();
        final ConversionRules rules = config.getConversionRules();
        final RegexRun run = new RegexRun(RegexLimits.defaults(), FREE);
        int i;

        String[] ints, bytes, shorts, tokens, ncnames, languages, stamps, durations, nmtokens, bad, prices, codes, enums, unions, triples;
        UnicodeString[] uInts, uBytes, uShorts, uTokens, uNcnames, uLanguages, uStamps, uDurations, uNmtokens, uBad;
        AtomicValue[] eIntegers, eDecimals, eDateTimes;
        net.sf.saxon.value.AtomicValue[] sIntegers, sDecimals, sDateTimes;

        SimpleType tInt, tByte, tShort, tToken, tNcname, tLanguage, tStamp, tDuration, tNmtokens;
        SimpleType price, code, enumerated, union, triple;
        StringConverter cInt, cByte, cShort, cToken, cNcname, cLanguage, cStamp, cDuration;
        Converter cIntegerToByte, cDecimalToInt, cDateTimeToStamp;

        @Setup(Level.Trial)
        public void setUp() throws TypeProblem {
            Random rnd = new Random(20261216);
            ints = fill(k -> Integer.toString(rnd.nextInt()));
            bytes = fill(k -> Integer.toString(rnd.nextInt(256) - 128));
            shorts = fill(k -> Integer.toString(rnd.nextInt(65536)));
            tokens = fill(k -> " " + word(rnd) + "  " + word(rnd) + " " + word(rnd) + " ");
            ncnames = fill(k -> word(rnd) + "-" + word(rnd) + "." + rnd.nextInt(1000));
            languages = fill(k -> new String[] {"en", "en-GB", "de-CH-1996", "zh-Hant-TW", "cs"}[rnd.nextInt(5)]);
            stamps = fill(k -> String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02d.%03dZ", 1990 + rnd.nextInt(40), 1 + rnd.nextInt(12),
                    1 + rnd.nextInt(28), rnd.nextInt(24), rnd.nextInt(60), rnd.nextInt(60), rnd.nextInt(1000)));
            durations = fill(k -> "P" + rnd.nextInt(400) + "DT" + rnd.nextInt(24) + "H" + rnd.nextInt(60) + "M" + rnd.nextInt(60) + "S");
            nmtokens = fill(k -> word(rnd) + " " + word(rnd) + " " + word(rnd) + " " + word(rnd));
            bad = fill(k -> "x" + rnd.nextInt(1000));
            prices = fill(k -> rnd.nextInt(100_000) + "." + String.format(Locale.ROOT, "%02d", rnd.nextInt(100)));
            codes = fill(k -> "" + (char) ('A' + rnd.nextInt(26)) + (char) ('A' + rnd.nextInt(26)) + String.format(Locale.ROOT, "%06d", rnd.nextInt(1_000_000)));
            enums = fill(k -> "C" + rnd.nextInt(50));
            unions = fill(k -> rnd.nextBoolean() ? Integer.toString(rnd.nextInt(1000)) : "2024-0" + (1 + rnd.nextInt(9)) + "-1" + rnd.nextInt(10));
            triples = fill(k -> rnd.nextInt(100) + " " + rnd.nextInt(100) + " " + rnd.nextInt(100));
            uInts = wrap(ints);
            uBytes = wrap(bytes);
            uShorts = wrap(shorts);
            uTokens = wrap(tokens);
            uNcnames = wrap(ncnames);
            uLanguages = wrap(languages);
            uStamps = wrap(stamps);
            uDurations = wrap(durations);
            uNmtokens = wrap(nmtokens);
            uBad = wrap(bad);

            tInt = SimpleTypes.builtIn(BuiltInType.INT);
            tByte = SimpleTypes.builtIn(BuiltInType.BYTE);
            tShort = SimpleTypes.builtIn(BuiltInType.UNSIGNED_SHORT);
            tToken = SimpleTypes.builtIn(BuiltInType.TOKEN);
            tNcname = SimpleTypes.builtIn(BuiltInType.NCNAME);
            tLanguage = SimpleTypes.builtIn(BuiltInType.LANGUAGE);
            tStamp = SimpleTypes.builtIn(BuiltInType.DATE_TIME_STAMP);
            tDuration = SimpleTypes.builtIn(BuiltInType.DAY_TIME_DURATION);
            tNmtokens = SimpleTypes.builtIn(BuiltInType.NMTOKENS);
            cInt = BuiltInAtomicType.INT.getStringConverter(rules);
            cByte = BuiltInAtomicType.BYTE.getStringConverter(rules);
            cShort = BuiltInAtomicType.UNSIGNED_SHORT.getStringConverter(rules);
            cToken = BuiltInAtomicType.TOKEN.getStringConverter(rules);
            cNcname = BuiltInAtomicType.NCNAME.getStringConverter(rules);
            cLanguage = BuiltInAtomicType.LANGUAGE.getStringConverter(rules);
            cStamp = BuiltInAtomicType.DATE_TIME_STAMP.getStringConverter(rules);
            cDuration = BuiltInAtomicType.DAY_TIME_DURATION.getStringConverter(rules);
            cIntegerToByte = rules.getConverter(BuiltInAtomicType.INTEGER, BuiltInAtomicType.BYTE);
            cDecimalToInt = rules.getConverter(BuiltInAtomicType.DECIMAL, BuiltInAtomicType.INT);
            cDateTimeToStamp = rules.getConverter(BuiltInAtomicType.DATE_TIME, BuiltInAtomicType.DATE_TIME_STAMP);

            eIntegers = new AtomicValue[N];
            eDecimals = new AtomicValue[N];
            eDateTimes = new AtomicValue[N];
            sIntegers = new net.sf.saxon.value.AtomicValue[N];
            sDecimals = new net.sf.saxon.value.AtomicValue[N];
            sDateTimes = new net.sf.saxon.value.AtomicValue[N];
            StringConverter sInteger = BuiltInAtomicType.INTEGER.getStringConverter(rules);
            StringConverter sDecimal = BuiltInAtomicType.DECIMAL.getStringConverter(rules);
            StringConverter sDateTime = BuiltInAtomicType.DATE_TIME.getStringConverter(rules);
            for (int k = 0; k < N; k++) {
                String integer = bytes[k];
                String decimal = rnd.nextInt(1_000_000) + "." + rnd.nextInt(100);
                eIntegers[k] = (AtomicValue) SimpleTypes.value(SimpleTypes.builtIn(BuiltInType.INTEGER), integer, null, run);
                eDecimals[k] = (AtomicValue) SimpleTypes.value(SimpleTypes.builtIn(BuiltInType.DECIMAL), decimal, null, run);
                eDateTimes[k] = (AtomicValue) SimpleTypes.value(SimpleTypes.builtIn(BuiltInType.DATE_TIME), stamps[k], null, run);
                sIntegers[k] = atomic(sInteger.convertString(StringView.of(integer)));
                sDecimals[k] = atomic(sDecimal.convertString(StringView.of(decimal)));
                sDateTimes[k] = atomic(sDateTime.convertString(StringView.of(stamps[k])));
            }

            Regexes regexes = new Regexes(RegexLimits.defaults());
            XsdVersion v = XsdVersion.V1_1;
            price = SimpleTypes.restrict(SimpleTypes.builtIn(BuiltInType.DECIMAL), List.of(facet("totalDigits", "10"),
                    facet("fractionDigits", "2"), facet("minInclusive", "0")), v, regexes, FREE);
            code = SimpleTypes.restrict(SimpleTypes.builtIn(BuiltInType.STRING), List.of(facet("pattern", "[A-Z]{2}[0-9]{6}"),
                    facet("maxLength", "8")), v, regexes, FREE);
            List<Facet> fifty = new ArrayList<>();
            for (int k = 0; k < 50; k++) fifty.add(facet("enumeration", "C" + k));
            enumerated = SimpleTypes.restrict(SimpleTypes.builtIn(BuiltInType.TOKEN), fifty, v, regexes, FREE);
            union = SimpleTypes.union(List.of(SimpleTypes.builtIn(BuiltInType.INT), SimpleTypes.builtIn(BuiltInType.DATE)), v);
            triple = SimpleTypes.restrict(SimpleTypes.list(SimpleTypes.builtIn(BuiltInType.INT), v), List.of(facet("length", "3")), v,
                    regexes, FREE);
            check();
        }

        /** Both processors accept every valid input and refuse every invalid one, so each row times the same work. */
        private void check() {
            for (int k = 0; k < N; k++) {
                same(tInt, ints[k], cInt);
                same(tByte, bytes[k], cByte);
                same(tShort, shorts[k], cShort);
                same(tToken, tokens[k], cToken);
                same(tNcname, ncnames[k], cNcname);
                same(tLanguage, languages[k], cLanguage);
                same(tStamp, stamps[k], cStamp);
                same(tDuration, durations[k], cDuration);
                same(tInt, bad[k], cInt);
                for (SimpleType t : List.of(price, code, enumerated, union, triple)) {
                    String[] in = t == price ? prices : t == code ? codes : t == enumerated ? enums : t == union ? unions : triples;
                    try {
                        SimpleTypes.value(t, in[k], null, run);
                    } catch (TypeProblem p) {
                        throw new IllegalStateException(in[k] + " is not of its user type", p);
                    }
                }
            }
        }

        private void same(SimpleType t, String s, StringConverter c) {
            boolean engine;
            try {
                SimpleTypes.cast(t, s, null, run);
                engine = true;
            } catch (XdmError e) {
                engine = false;
            }
            boolean saxon = !(c.convertString(StringView.of(s)) instanceof ValidationFailure);
            if (engine != saxon) throw new IllegalStateException(t + " and Saxon disagree on '" + s + "'");
        }

        int next() { return i = i + 1 & N - 1; }
    }

    static Facet facet(String kind, String value) {
        return new Facet(new QName(Namespaces.XS, kind, "xs"), value, false, null, null, 0);
    }

    static net.sf.saxon.value.AtomicValue atomic(ConversionResult r) {
        try {
            return r.asAtomic();
        } catch (XPathException e) {
            throw new IllegalStateException(e);
        }
    }

    static String[] fill(IntFunction<String> f) {
        String[] a = new String[N];
        for (int k = 0; k < N; k++) a[k] = f.apply(k);
        return a;
    }

    static UnicodeString[] wrap(String[] a) {
        UnicodeString[] u = new UnicodeString[a.length];
        for (int k = 0; k < a.length; k++) u[k] = StringView.of(a[k]);
        return u;
    }

    static final String LETTERS = "abcdefghijklmnopqrstuvwxyz";

    static String word(Random rnd) {
        StringBuilder b = new StringBuilder();
        int n = 3 + rnd.nextInt(6);
        for (int k = 0; k < n; k++) b.append(LETTERS.charAt(rnd.nextInt(26)));
        return b.toString();
    }

    // ------------------------------------------------------------------ built-in derived types, from a literal

    @Benchmark public Object t01Engine(Data d) { return SimpleTypes.cast(d.tInt, d.ints[d.next()], null, d.run); }

    @Benchmark public Object t01Reference(Data d) { return d.cInt.convertString(d.uInts[d.next()]); }

    @Benchmark public Object t02Engine(Data d) { return SimpleTypes.cast(d.tByte, d.bytes[d.next()], null, d.run); }

    @Benchmark public Object t02Reference(Data d) { return d.cByte.convertString(d.uBytes[d.next()]); }

    @Benchmark public Object t03Engine(Data d) { return SimpleTypes.cast(d.tShort, d.shorts[d.next()], null, d.run); }

    @Benchmark public Object t03Reference(Data d) { return d.cShort.convertString(d.uShorts[d.next()]); }

    @Benchmark public Object t04Engine(Data d) { return SimpleTypes.cast(d.tToken, d.tokens[d.next()], null, d.run); }

    @Benchmark public Object t04Reference(Data d) { return d.cToken.convertString(d.uTokens[d.next()]); }

    @Benchmark public Object t05Engine(Data d) { return SimpleTypes.cast(d.tNcname, d.ncnames[d.next()], null, d.run); }

    @Benchmark public Object t05Reference(Data d) { return d.cNcname.convertString(d.uNcnames[d.next()]); }

    @Benchmark public Object t06Engine(Data d) { return SimpleTypes.cast(d.tLanguage, d.languages[d.next()], null, d.run); }

    @Benchmark public Object t06Reference(Data d) { return d.cLanguage.convertString(d.uLanguages[d.next()]); }

    @Benchmark public Object t07Engine(Data d) { return SimpleTypes.cast(d.tStamp, d.stamps[d.next()], null, d.run); }

    @Benchmark public Object t07Reference(Data d) { return d.cStamp.convertString(d.uStamps[d.next()]); }

    @Benchmark public Object t08Engine(Data d) { return SimpleTypes.cast(d.tDuration, d.durations[d.next()], null, d.run); }

    @Benchmark public Object t08Reference(Data d) { return d.cDuration.convertString(d.uDurations[d.next()]); }

    @Benchmark public Object t09Engine(Data d) { return SimpleTypes.cast(d.tNmtokens, d.nmtokens[d.next()], null, d.run); }

    @Benchmark
    public Object t09Reference(Data d) throws XPathException {
        return BuiltInListType.NMTOKENS.getTypedValue(d.uNmtokens[d.next()], null, d.rules);
    }

    @Benchmark
    public Object t10Engine(Data d) {
        try {
            return SimpleTypes.cast(d.tInt, d.bad[d.next()], null, d.run);
        } catch (XdmError e) {
            return e;
        }
    }

    @Benchmark public Object t10Reference(Data d) { return d.cInt.convertString(d.uBad[d.next()]); }

    // ------------------------------------------------------------------ built-in derived types, from a value

    @Benchmark public Object t11Engine(Data d) { return SimpleTypes.cast(d.tByte, d.eIntegers[d.next()], null, d.run); }

    @Benchmark public Object t11Reference(Data d) { return d.cIntegerToByte.convert(d.sIntegers[d.next()]); }

    @Benchmark public Object t12Engine(Data d) { return SimpleTypes.cast(d.tInt, d.eDecimals[d.next()], null, d.run); }

    @Benchmark public Object t12Reference(Data d) { return d.cDecimalToInt.convert(d.sDecimals[d.next()]); }

    @Benchmark public Object t13Engine(Data d) { return SimpleTypes.cast(d.tStamp, d.eDateTimes[d.next()], null, d.run); }

    @Benchmark public Object t13Reference(Data d) { return d.cDateTimeToStamp.convert(d.sDateTimes[d.next()]); }

    // ------------------------------------------------------------------ user types with facets, no reference

    @Benchmark public Object u01Engine(Data d) throws TypeProblem { return SimpleTypes.value(d.price, d.prices[d.next()], null, d.run); }

    @Benchmark public Object u02Engine(Data d) throws TypeProblem { return SimpleTypes.value(d.code, d.codes[d.next()], null, d.run); }

    @Benchmark public Object u03Engine(Data d) throws TypeProblem { return SimpleTypes.value(d.enumerated, d.enums[d.next()], null, d.run); }

    @Benchmark public Object u04Engine(Data d) throws TypeProblem { return SimpleTypes.value(d.union, d.unions[d.next()], null, d.run); }

    @Benchmark public Object u05Engine(Data d) throws TypeProblem { return SimpleTypes.value(d.triple, d.triples[d.next()], null, d.run); }

    // ------------------------------------------------------------------ the report

    record Row(String id, String work, String engine, String reference) { }

    static final List<Row> ROWS = List.of(
            new Row("T1", "xs:int from a literal", "t01Engine", "t01Reference"),
            new Row("T2", "xs:byte from a literal", "t02Engine", "t02Reference"),
            new Row("T3", "xs:unsignedShort from a literal", "t03Engine", "t03Reference"),
            new Row("T4", "xs:token from a literal with spaces to collapse", "t04Engine", "t04Reference"),
            new Row("T5", "xs:NCName from a literal", "t05Engine", "t05Reference"),
            new Row("T6", "xs:language from a literal", "t06Engine", "t06Reference"),
            new Row("T7", "xs:dateTimeStamp from a literal", "t07Engine", "t07Reference"),
            new Row("T8", "xs:dayTimeDuration from a literal", "t08Engine", "t08Reference"),
            new Row("T9", "xs:NMTOKENS from a literal of four tokens", "t09Engine", "t09Reference"),
            new Row("T10", "xs:int from an invalid literal", "t10Engine", "t10Reference"),
            new Row("T11", "xs:integer value to xs:byte", "t11Engine", "t11Reference"),
            new Row("T12", "xs:decimal value to xs:int", "t12Engine", "t12Reference"),
            new Row("T13", "xs:dateTime value to xs:dateTimeStamp", "t13Engine", "t13Reference"),
            new Row("U1", "price: decimal, totalDigits 10, fractionDigits 2, minInclusive 0", "u01Engine", null),
            new Row("U2", "code: string, pattern [A-Z]{2}[0-9]{6}, maxLength 8", "u02Engine", null),
            new Row("U3", "token, enumeration of 50 values", "u03Engine", null),
            new Row("U4", "union of xs:int and xs:date", "u04Engine", null),
            new Row("U5", "list of xs:int, length 3", "u05Engine", null));

    record Measured(double nanos, double error, double bytes) { }

    public static void main(String[] args) throws RunnerException, IOException {
        Path out = Path.of(args.length > 0 ? args[0] : ".");
        Map<String, Measured> m = new HashMap<>();
        for (RunResult r : new Runner(new OptionsBuilder()
                .include(TypesBench.class.getName() + "\\.")
                .addProfiler(GCProfiler.class)
                .build()).run()) {
            String name = r.getParams().getBenchmark();
            name = name.substring(name.lastIndexOf('.') + 1);
            Result<?> p = r.getPrimaryResult();
            Result<?> alloc = r.getSecondaryResults().get("gc.alloc.rate.norm");
            m.put(name, new Measured(p.getScore(), p.getScoreError(), alloc == null ? Double.NaN : alloc.getScore()));
        }
        StringBuilder tsv = new StringBuilder("row\twork\tengine_ns\tengine_error_ns\tengine_bytes_per_op\treference_ns\treference_bytes_per_op"
                + "\tratio\tverdict\n");
        StringBuilder md = new StringBuilder("""
                # Simple types against Saxon

                Written by `dev.rail8.xslt.types.TypesBench` from one run, one thread, JMH average time per operation.
                Ratio is the reference's time over the engine's. A row slower than the reference fails the run.

                - JDK: %s %s
                - Processors: %d

                | Row | Work | Engine | Bytes per op | Saxon %s | Its bytes per op | Ratio | Verdict |
                | --- | --- | --- | --- | --- | --- | --- | --- |
                """.formatted(System.getProperty("java.vm.name"), System.getProperty("java.vm.version"),
                Runtime.getRuntime().availableProcessors(), net.sf.saxon.Version.getProductVersion()));
        boolean below = false;
        for (Row row : ROWS) {
            Measured eng = m.get(row.engine);
            if (eng == null) continue;
            Measured ref = row.reference == null ? null : m.get(row.reference);
            double ratio = ref == null ? Double.NaN : ref.nanos / eng.nanos;
            String verdict = ref == null ? "reported" : ratio < 1 ? "BELOW THE REFERENCE" : "met";
            below |= ref != null && ratio < 1;
            tsv.append(String.join("\t", row.id, row.work, fmt(eng.nanos), fmt(eng.error), fmt(eng.bytes),
                    ref == null ? "" : fmt(ref.nanos), ref == null ? "" : fmt(ref.bytes), ref == null ? "" : fmt(ratio), verdict)).append('\n');
            md.append("| ").append(String.join(" | ", row.id, row.work.replace("|", "\\|"),
                    String.format(Locale.ROOT, "%.1f ± %.1f ns", eng.nanos, eng.error), fmt(eng.bytes),
                    ref == null ? "" : String.format(Locale.ROOT, "%.1f ns", ref.nanos), ref == null ? "" : fmt(ref.bytes),
                    ref == null ? "" : String.format(Locale.ROOT, "%.2f", ratio), verdict)).append(" |\n");
        }
        Files.createDirectories(out);
        Files.writeString(out.resolve("types.tsv"), tsv.toString(), StandardCharsets.UTF_8);
        Files.writeString(out.resolve("TYPES.md"), md.toString(), StandardCharsets.UTF_8);
        System.out.print(md);
        if (below) {
            System.err.println("a row is slower than the reference");
            System.exit(1);
        }
    }

    static String fmt(double v) { return String.format(Locale.ROOT, "%.1f", v); }
}
