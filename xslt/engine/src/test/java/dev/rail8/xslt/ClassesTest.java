package dev.rail8.xslt;

import org.junit.jupiter.api.Test;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** The classes the engine initializes as it loads, so that none first initializes deep in a run. */
class ClassesTest {

    private static Path location(Class<?> c) throws Exception {
        return Paths.get(c.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    @Test
    void everyEngineClassWithAStaticInitializerIsInitializedAsTheEngineLoads() throws Exception {
        Path classes = location(Engine.class);
        Set<String> found = new TreeSet<>();
        try (Stream<Path> files = java.nio.file.Files.walk(classes)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".class"))::iterator) {
                ClassModel m = ClassFile.of().parse(f);
                if (m.methods().stream().anyMatch(x -> x.methodName().equalsString("<clinit>"))) {
                    found.add(m.thisClass().asInternalName().replace('/', '.'));
                }
            }
        }
        // the engine initializes these two itself as it loads
        found.remove(Engine.class.getName());
        found.remove(Classes.class.getName());
        assertThat(new TreeSet<>(List.of(Classes.WITH_INITIALIZERS))).isEqualTo(found);
    }

    @Test
    void noClassWithAStaticInitializerOfTheEngineOrOfTheJdkFacilitiesItUsesIsFirstInitializedInARun() throws Exception {
        Path log = java.nio.file.Files.createTempFile("class-init", ".log");
        try {
            String launcher = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
            String path = location(Engine.class) + java.io.File.pathSeparator + location(ClassInitProbe.class);
            Process p = new ProcessBuilder(launcher, "-Xss16m", "-Xlog:class+init=info:file=" + log, "-cp", path,
                    ClassInitProbe.class.getName()).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor()).as(out).isZero();
            assertThat(out).as(out).contains("[2, 3, b,b, y, c, pi]");
            List<String> lines = java.nio.file.Files.readAllLines(log);
            String marker = "Initializing '" + ClassInitProbe.Marker.class.getName().replace('.', '/') + "'";
            int start = 0;
            while (start < lines.size() && !lines.get(start).contains(marker)) start++;
            assertThat(start).as("the log marks where the runs start").isLessThan(lines.size());
            List<String> inRuns = new ArrayList<>();
            for (String l : lines.subList(start + 1, lines.size())) {
                int at = l.indexOf("Initializing '");
                if (at < 0) continue;
                String name = l.substring(at + 14, l.indexOf('\'', at + 14));
                if (name.equals(NAMES)) inRuns.add(name);
                if (l.contains("(no method)")) continue;
                for (String prefix : WARMED) if (name.startsWith(prefix)) inRuns.add(name);
            }
            assertThat(inRuns).isEmpty();
        } finally {
            java.nio.file.Files.deleteIfExists(log);
        }
    }

    @Test
    void aRunWhoseFirstFormatOfDateNamesMeetsTheEndOfTheStackStillWritesTheLanguagesNames() throws Exception {
        // the depth of the end of the stack, from code that is only interpreted, as a JVM's first run's mostly is
        String edge = output(start("edge", "-Xint"));
        assertThat(edge).startsWith("edge ");
        int depth = Integer.parseInt(edge.substring(5).strip());
        List<String> results = new ArrayList<>();
        for (int from = depth - 48; from <= depth; from += 8) {
            List<Process> batch = new ArrayList<>();
            for (int d = from; d < from + 8 && d <= depth; d++) batch.add(start(Integer.toString(d)));
            for (Process p : batch) results.add(output(p));
        }
        assertThat(results).contains("deep end of the stack").contains("deep [Dezember Dienstag N. CHR. AM MEZ 1 000]");
        assertThat(results).allMatch(r -> r.equals("deep end of the stack") || r.equals("deep [Dezember Dienstag N. CHR. AM MEZ 1 000]"));
    }

    @Test
    void aRunWhoseFirstCountByUnicodeNamesMeetsTheEndOfTheStackStillCounts() throws Exception {
        String edge = output(start("edge", "-Xint"));
        assertThat(edge).startsWith("edge ");
        int depth = Integer.parseInt(edge.substring(5).strip());
        List<String> results = new ArrayList<>();
        for (int from = depth - 48; from <= depth; from += 8) {
            List<Process> batch = new ArrayList<>();
            for (int d = from; d < from + 8 && d <= depth; d++) batch.add(start(List.of(Integer.toString(d), "count")));
            for (Process p : batch) results.add(output(p));
        }
        // COPTIC EPACT DIGIT THREE is U+102E3; each run after the deep one still counts
        assertThat(results).contains("deep end of the stack then [66275]").contains("deep [66275] then [66275]");
        assertThat(results).allMatch(r -> r.equals("deep end of the stack then [66275]") || r.equals("deep [66275] then [66275]"));
    }

    @Test
    void aStylesheetWhosePicturesCountNothingByNameNeverReadsTheUnicodeNames() throws Exception {
        Path log = java.nio.file.Files.createTempFile("class-init", ".log");
        try {
            String out = output(start("plain", "-Xlog:class+init=info:file=" + log));
            assertThat(out).startsWith("plain [1").contains("Onei").contains("Threeiii");
            assertThat(java.nio.file.Files.readString(log)).doesNotContain(NAMES);
        } finally {
            java.nio.file.Files.deleteIfExists(log);
        }
    }

    @Test
    void xslNumberWithAFormatThatMayCountByNameReadsTheUnicodeNamesAsItCompiles() throws Exception {
        // a fixed format of ROMAN NUMERAL ONE, and one computed as the stylesheet runs
        for (String format : List.of("&#x2160;", "{if (current-date() lt xs:date('2000-01-01')) then '1' else '&#x2160;'}")) {
            Path log = java.nio.file.Files.createTempFile("class-init", ".log");
            try {
                String out = output(start(List.of("number", format), "-Xlog:class+init=info:file=" + log));
                // ROMAN NUMERAL THREE is U+2162
                assertThat(out).as(format).isEqualTo("number [8546]");
                String text = java.nio.file.Files.readString(log);
                int names = text.indexOf("Initializing '" + NAMES + "'");
                int marker = text.indexOf("Initializing '" + NamesProbe.Marker.class.getName().replace('.', '/') + "'");
                assertThat(marker).as(format).isPositive();
                assertThat(names).as(format).isBetween(0, marker);
            } finally {
                java.nio.file.Files.deleteIfExists(log);
            }
        }
    }

    /** A picture computed as the expression runs: ROMAN NUMERAL ONE. */
    private static final String COMPUTED = "(if (current-date() lt xs:date('2000-01-01')) then '1' else codepoints-to-string(8544))";

    @Test
    void formatIntegerWithAPictureComputedAsItRunsReadsTheUnicodeNamesAsItCompiles() throws Exception {
        assertReadAsItCompiles("string-to-codepoints(format-integer(3, " + COMPUTED + "))");
    }

    @Test
    void formatIntegerAsAFunctionItemReadsTheUnicodeNamesAsItCompiles() throws Exception {
        assertReadAsItCompiles("string-to-codepoints(format-integer#2(3, " + COMPUTED + "))");
    }

    @Test
    void formatIntegerInAnArrowWithAComputedPictureReadsTheUnicodeNamesAsItCompiles() throws Exception {
        assertReadAsItCompiles("string-to-codepoints(3 => format-integer(" + COMPUTED + "))");
    }

    @Test
    void functionLookupReadsTheUnicodeNamesAsItCompiles() throws Exception {
        assertReadAsItCompiles("string-to-codepoints(function-lookup(xs:QName('fn:format-integer'), 2)(3, " + COMPUTED + "))");
    }

    @Test
    void formatIntegerInAnArrowWithAFixedPlainPictureNeverReadsTheUnicodeNames() throws Exception {
        assertThat(namesRead("string-to-codepoints(3 => format-integer('1'))", "route [51]")).isEqualTo(-1);
    }

    /**
     * Asserts that {@code expression}, writing ROMAN NUMERAL THREE (U+2162), reads the Unicode names as it compiles,
     * before its run starts.
     */
    private static void assertReadAsItCompiles(String expression) throws Exception {
        assertThat(namesRead(expression, "route [8546]")).isNotNegative();
    }

    /**
     * Where, in a fresh JVM's log of the classes it initializes, it first reads the Unicode names as it compiles and runs
     * {@code expression}, which must write {@code expected}: below zero when it never reads them. The names read in the
     * run fail the assertion.
     */
    private static int namesRead(String expression, String expected) throws Exception {
        Path log = java.nio.file.Files.createTempFile("class-init", ".log");
        try {
            String out = output(start(List.of("route", expression), "-Xlog:class+init=info:file=" + log));
            assertThat(out).as(expression).isEqualTo(expected);
            String text = java.nio.file.Files.readString(log);
            int names = text.indexOf("Initializing '" + NAMES + "'");
            int marker = text.indexOf("Initializing '" + NamesProbe.Marker.class.getName().replace('.', '/') + "'");
            assertThat(marker).as(expression).isPositive();
            assertThat(names).as("the names read in the run of " + expression).isLessThan(marker);
            return names;
        } finally {
            java.nio.file.Files.deleteIfExists(log);
        }
    }

    /** The lines a probe prints for the test, after anything the JVM prints. */
    private static final java.util.regex.Pattern PROBE_LINE =
            java.util.regex.Pattern.compile("(deep|edge|plain|number|route) ");

    /** A JVM with a small stack and the {@code options} that runs {@link NamesProbe} with {@code arg}. */
    private static Process start(String arg, String... options) throws Exception {
        return start(List.of(arg), options);
    }

    /** A JVM with a small stack and the {@code options} that runs {@link NamesProbe} with {@code args}. */
    private static Process start(List<String> args, String... options) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(options));
        command.addAll(List.of("-Xss512k", "-cp", location(Engine.class) + java.io.File.pathSeparator + location(NamesProbe.class),
                NamesProbe.class.getName()));
        command.addAll(args);
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }

    /** The line a probe printed, or all it printed when that is not there; the probe must end well. */
    private static String output(Process p) throws Exception {
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.lines().filter(l -> PROBE_LINE.matcher(l).lookingAt()).findFirst().orElse(out);
    }

    /** The packages whose classes the engine initializes before any run: its own, and those of the JDK it calls. */
    private static final String[] WARMED = {
        "dev/rail8/xslt/", "java/text/", "jdk/internal/icu/", "java/time/", "jdk/internal/math/", "java/math/", "java/net/",
        "sun/nio/cs/",
    };

    /** The class that reads the JDK's Unicode names, a large table, as it is first used: no run uses it. */
    private static final String NAMES = "java/lang/CharacterName";
}
