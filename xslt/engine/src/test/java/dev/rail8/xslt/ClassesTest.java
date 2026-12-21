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
            // the runs are on the main thread; a charset's thread is the only other one that initializes a class
            List<String> inRuns = new ArrayList<>();
            List<String> besideRuns = new ArrayList<>();
            List<String> charsets = new ArrayList<>();
            for (String l : lines.subList(start + 1, lines.size())) {
                int at = l.indexOf("Initializing '");
                if (at < 0 || l.contains("(no method)")) continue;
                String name = l.substring(at + 14, l.indexOf('\'', at + 14));
                if (l.endsWith("by thread \"rail8-xslt-charset\"")) {
                    charsets.add(name);
                    if (!CHARSET.matcher(name).matches()) besideRuns.add(name);
                } else if (l.endsWith("by thread \"main\"")) {
                    for (String prefix : WARMED) if (name.startsWith(prefix)) inRuns.add(name);
                }
            }
            assertThat(inRuns).isEmpty();
            assertThat(besideRuns).as("classes a thread beside the runs initialized").isEmpty();
            // the charsets the last run names first, by its input's declaration and by a computed encoding: on their thread
            assertThat(charsets).contains("sun/nio/cs/MS1257$Holder", "sun/nio/cs/ISO_8859_5$Holder");
            // the encodings a program or a stylesheet spells literally are made ready as it compiles
            assertThat(out).contains("encoding=\"ISO-8859-3\"");
            assertThat(lines.subList(0, start)).anyMatch(l -> l.contains("'sun/nio/cs/ISO_8859_2$Holder'"))
                    .anyMatch(l -> l.contains("'sun/nio/cs/ISO_8859_3$Holder'"))
                    .anyMatch(l -> l.contains("'sun/nio/cs/ISO_8859_4$Holder'"));
            assertThat(charsets).doesNotContain("sun/nio/cs/ISO_8859_2$Holder", "sun/nio/cs/ISO_8859_3$Holder",
                    "sun/nio/cs/ISO_8859_4$Holder");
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

    /** A JVM with a small stack and the {@code options} that runs {@link NamesProbe} with {@code arg}. */
    private static Process start(String arg, String... options) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(options));
        command.addAll(List.of("-Xss512k", "-cp", location(Engine.class) + java.io.File.pathSeparator + location(NamesProbe.class),
                NamesProbe.class.getName(), arg));
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }

    /** The line a probe printed, or all it printed when that is not there; the probe must end well. */
    private static String output(Process p) throws Exception {
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.lines().filter(l -> l.startsWith("deep ") || l.startsWith("edge ")).findFirst().orElse(out);
    }

    /** The classes of a charset of the JDK, its coders' and their tables', which a charset's own thread initializes. */
    private static final java.util.regex.Pattern CHARSET = java.util.regex.Pattern.compile("sun/nio/cs/(ext/)?[A-Za-z0-9_$]+");

    /** The packages whose classes the engine initializes before any run: its own, and those of the JDK it calls. */
    private static final String[] WARMED = {
        "dev/rail8/xslt/", "java/text/", "jdk/internal/icu/", "java/time/", "jdk/internal/math/", "java/math/", "java/net/",
        "sun/nio/cs/",
    };
}
