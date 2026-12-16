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
                if (at < 0 || l.contains("(no method)")) continue;
                String name = l.substring(at + 14, l.indexOf('\'', at + 14));
                for (String prefix : WARMED) if (name.startsWith(prefix)) inRuns.add(name);
            }
            assertThat(inRuns).isEmpty();
        } finally {
            java.nio.file.Files.deleteIfExists(log);
        }
    }

    /** The packages whose classes the engine initializes before any run: its own, and those of the JDK it calls. */
    private static final String[] WARMED = {
        "dev/rail8/xslt/", "java/text/", "jdk/internal/icu/", "java/time/", "jdk/internal/math/", "java/math/", "java/net/",
        "sun/nio/cs/",
    };
}
