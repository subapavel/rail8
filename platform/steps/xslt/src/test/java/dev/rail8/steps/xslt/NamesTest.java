package dev.rail8.steps.xslt;

import dev.rail8.api.Stage;
import dev.rail8.api.StepResources;
import dev.rail8.testkit.FakeRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * For the processor a module is named by its spelling in its holder: {@code rail8:///<path>} in the flow's package,
 * {@code rail8://<dependency>/<path>} in a dependency. Every answer that names a module names it so, the compile
 * cache is keyed by spelling and bytes, and a reference reaches the file of its package or dependency. A refused
 * relative reference is named as its module writes it; an absolute one by its kind.
 */
class NamesTest {

    static final String XSLT = Flow.XSLT;
    static final String ERR = "xmlns:err='http://www.w3.org/2005/xqt-errors'";

    /** A named template {@code name} writing the four answers that name a module, each followed by {@code |}. */
    static String answers(String name) {
        return "<xsl:template name='" + name + "'><xsl:variable name='t'><r/></xsl:variable>"
                + "<xsl:value-of select='static-base-uri()'/>|<xsl:value-of select='base-uri($t/*)'/>|<xsl:value-of select=\"resolve-uri('x')\"/>|"
                + "<xsl:try><xsl:sequence select=\"error(QName('urn:e', 'e:own'), 'own')\"/><xsl:catch " + ERR + "><xsl:value-of select='$err:module'/>"
                + "</xsl:catch></xsl:try>|</xsl:template>";
    }

    static String module(String body) { return "<xsl:stylesheet xmlns:xsl='" + XSLT + "' version='3.0'>" + body + "</xsl:stylesheet>"; }

    static void write(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content);
        } catch (IOException x) {
            throw new java.io.UncheckedIOException(x);
        }
    }

    final FakeRuntime rt = FakeRuntime.create();
    final XsltStepFactory xslt = (XsltStepFactory) new SaxonXml().steps().get(0);

    StepResources resources(Path pkg, Map<String, Path> dependencies, Set<Path> reads) {
        return new StepResources(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), 65536, pkg, reads::add, dependencies);
    }

    String run(Stage stage) {
        return stage.apply(rt.ingress("f", dev.rail8.api.Headers.empty(), io.vertx.core.buffer.Buffer.buffer(Flow.INVOICE)), e -> e).body().whole().toString();
    }

    /** A package at {@code <root>/pkg} with a dependency {@code common} at {@code <root>/common}. */
    static Path pkg(Path root) {
        Path pkg = root.resolve("pkg");
        write(pkg.resolve("flows/main.xsl"), module("<xsl:include href='lib/inc.xsl'/><xsl:output method='text'/>" + answers("main")
                + "<xsl:template match='/'><xsl:call-template name='main'/><xsl:call-template name='inc'/></xsl:template>"));
        write(pkg.resolve("flows/lib/inc.xsl"), module(answers("inc")));
        Path common = root.resolve("common");
        write(common.resolve("xslt/lib.xsl"), module("<xsl:include href='neighbour.xsl'/><xsl:output method='text'/>" + answers("lib")
                + "<xsl:template match='/'><xsl:call-template name='lib'/><xsl:call-template name='neighbour'/></xsl:template>"));
        write(common.resolve("xslt/neighbour.xsl"), module(answers("neighbour")));
        return pkg;
    }

    static String expected(String... spellings) {
        StringBuilder out = new StringBuilder();
        for (String s : spellings) {
            String folder = s.substring(0, s.lastIndexOf('/') + 1);
            out.append(s).append('|').append(s).append('|').append(folder).append("x|").append(s).append('|');
        }
        return out.toString();
    }

    @Test
    void everyAnswerThatNamesAModuleNamesItsSpellingInThePackageAndInADependency(@TempDir Path root) {
        Path pkg = pkg(root);
        Map<String, Path> deps = Map.of("common", root.resolve("common"));
        assertEquals(expected("rail8:///flows/main.xsl", "rail8:///flows/lib/inc.xsl"),
                run(xslt.create(Flow.step("flows/main.xsl"), resources(pkg, deps, new HashSet<>()))));
        assertEquals(expected("rail8://common/xslt/lib.xsl", "rail8://common/xslt/neighbour.xsl"),
                run(xslt.create(Flow.step("common:xslt/lib.xsl"), resources(pkg, deps, new HashSet<>()))));
    }

    @Test
    void twoFilesOfEqualBytesUnderDifferentSpellingsEachAnswerTheirOwnOnAColdAndOnAWarmCache(@TempDir Path root) {
        Path pkg = root.resolve("pkg");
        String same = module("<xsl:output method='text'/><xsl:template match='/'><xsl:value-of select='static-base-uri()'/></xsl:template>");
        write(pkg.resolve("a.xsl"), same);
        write(pkg.resolve("b.xsl"), same);
        for (int round = 0; round < 2; round++) {
            assertEquals("rail8:///a.xsl", run(xslt.create(Flow.step("a.xsl"), resources(pkg, Map.of(), new HashSet<>()))), "round " + round);
            assertEquals("rail8:///b.xsl", run(xslt.create(Flow.step("b.xsl"), resources(pkg, Map.of(), new HashSet<>()))), "round " + round);
        }
        assertEquals(2, xslt.compiledStylesheets(), "two spellings compile separately, and each once");
    }

    @Test
    void theSamePackageInASecondFolderIsAHitAndAnswersAsAColdBuild(@TempDir Path first, @TempDir Path second) {
        List<String> results = new ArrayList<>();
        List<Set<Path>> reads = new ArrayList<>();
        for (Path root : List.of(first, second)) {
            Path pkg = pkg(root);
            write(pkg.resolve("flows/fails.xsl"), module("<xsl:include href='lib/inc.xsl'/><xsl:output method='text'/>"
                    + "<xsl:template match='/'><xsl:value-of select='1 div (count(/*) - 1)'/></xsl:template>"));
            Map<String, Path> deps = Map.of("common", root.resolve("common"));
            Set<Path> read = new HashSet<>();
            results.add(run(xslt.create(Flow.step("flows/main.xsl"), resources(pkg, deps, read))));
            results.add(run(xslt.create(Flow.step("common:xslt/lib.xsl"), resources(pkg, deps, read))));
            Stage fails = xslt.create(Flow.step("flows/fails.xsl"), resources(pkg, deps, read));
            try {
                results.add("passed: " + run(fails));
            } catch (XmlException failed) {
                String place = failed.getCause() instanceof net.sf.saxon.s9api.SaxonApiException x ? x.getSystemId() + ":" + x.getLineNumber() : "none";
                results.add(failed.getMessage().replaceAll("\\(message [^)]*\\)", "") + " at " + place);
            }
            Set<Path> relative = new TreeSet<>();
            for (Path p : read) relative.add(root.relativize(p));
            reads.add(relative);
        }
        assertEquals(3, xslt.compiledStylesheets(), "the second folder is a hit for each stylesheet");
        assertEquals(results.subList(0, 3), results.subList(3, 6), "results and the places errors name");
        assertTrue(results.get(2).endsWith(" at rail8:///flows/fails.xsl:1"), "the place an error names is the spelling: " + results.get(2));
        assertEquals(reads.get(0), reads.get(1), "the reads reported");
        assertEquals(Set.of(Path.of("pkg/flows/main.xsl"), Path.of("pkg/flows/lib/inc.xsl"), Path.of("pkg/flows/fails.xsl"),
                        Path.of("common/xslt/lib.xsl"), Path.of("common/xslt/neighbour.xsl")),
                reads.get(0));
    }

    @Test
    void aReferenceReachesTheFileOfItsPackageOrDependency(@TempDir Path root) {
        Path pkg = root.resolve("pkg");
        write(pkg.resolve("a/b/c.xsl"), module("<xsl:template name='c'>c</xsl:template>"));
        write(pkg.resolve("a/b.xsl"), module("<xsl:include href='b/c.xsl'/><xsl:template name='b'>b</xsl:template>"));
        write(pkg.resolve("lib/part.ent"), "part");
        write(pkg.resolve("lib/ent.xsl"), "<!DOCTYPE xsl:stylesheet [<!ENTITY part SYSTEM 'part.ent'>]>"
                + module("<xsl:template name='ent'>&part;</xsl:template>"));
        write(pkg.resolve("lib/shadow.xsl"), module("<xsl:template name='shadow'>shadow</xsl:template>"));
        write(pkg.resolve("lib/abs.xsl"), module("<xsl:template name='abs'>abs</xsl:template>"));
        write(pkg.resolve("main.xsl"), module("<xsl:include href='a/b.xsl'/><xsl:include href='lib/ent.xsl'/>"
                + "<xsl:include _href=\"{'lib/' || 'shadow.xsl'}\"/><xsl:include href='" + pkg.resolve("lib/abs.xsl").toUri() + "'/>"
                + "<xsl:output method='text'/><xsl:template match='/'><xsl:call-template name='b'/><xsl:call-template name='c'/>"
                + "<xsl:call-template name='ent'/><xsl:call-template name='shadow'/><xsl:call-template name='abs'/></xsl:template>"));
        Set<Path> read = new HashSet<>();
        assertEquals("bcpartshadowabs", run(xslt.create(Flow.step("main.xsl"), resources(pkg, Map.of(), read))));
        Set<Path> expected = new HashSet<>();
        for (String p : List.of("main.xsl", "a/b.xsl", "a/b/c.xsl", "lib/ent.xsl", "lib/part.ent", "lib/shadow.xsl", "lib/abs.xsl")) {
            expected.add(pkg.resolve(p).toAbsolutePath().normalize());
        }
        assertEquals(expected, read);
    }

    @Test
    void aReferenceInRail8sOwnSchemeAndOneUnderABaseThatXmlBaseChangedAreRefused(@TempDir Path root) {
        Path pkg = root.resolve("pkg");
        write(pkg.resolve("lib/inc.xsl"), module("<xsl:template name='inc'>inc</xsl:template>"));
        write(root.resolve("outside.xsl"), module("<xsl:template name='inc'>outside</xsl:template>"));
        String call = "<xsl:output method='text'/><xsl:template match='/'><xsl:call-template name='inc'/></xsl:template>";
        Map<String, String> modules = Map.of(
                "scheme.xsl", module("<xsl:include href='rail8:///lib/inc.xsl'/>" + call),
                "scheme-dep.xsl", module("<xsl:include href='rail8://common/lib/inc.xsl'/>" + call),
                "base-inside.xsl", module("<xsl:include xml:base='lib/' href='inc.xsl'/>" + call),
                "base-outside.xsl", module("<xsl:include xml:base='" + root.toUri() + "' href='outside.xsl'/>" + call),
                "base-top.xsl", "<xsl:stylesheet xmlns:xsl='" + XSLT + "' version='3.0' xml:base='lib/'><xsl:include href='inc.xsl'/>" + call
                        + "</xsl:stylesheet>");
        List<String> wrong = new ArrayList<>();
        for (Map.Entry<String, String> m : new java.util.TreeMap<>(modules).entrySet()) {
            write(pkg.resolve(m.getKey()), m.getValue());
            Set<Path> read = new HashSet<>();
            try {
                Stage built = xslt.create(Flow.step(m.getKey()), resources(pkg, Map.of("common", pkg), read));
                wrong.add(m.getKey() + " -> built, gives " + run(built));
                continue;
            } catch (IllegalArgumentException refused) {
                String text = refused.getMessage();
                String said = m.getKey().startsWith("scheme") ? Flow.ABSOLUTE_REFUSED
                        : Flow.referenceRefused(m.getKey().equals("base-outside.xsl") ? "outside.xsl" : "inc.xsl", "its base is not a module this build read");
                if (!text.contains("rail8:///" + m.getKey() + " " + said)) wrong.add(m.getKey() + " -> " + text);
                if (text.contains(root.toString())) wrong.add(m.getKey() + " -> names a folder: " + text);
            }
            if (!read.equals(Set.of(pkg.resolve(m.getKey()).toAbsolutePath().normalize()))) wrong.add(m.getKey() + " -> read " + read);
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        assertFalse(wrong.stream().anyMatch(w -> w.contains("outside")), "the outside module was not reached");
        assertThrows(IllegalArgumentException.class, () -> xslt.create(Flow.step("scheme.xsl"), resources(pkg, Map.of(), new HashSet<>())),
                "a refused stylesheet stays refused");
    }

    /**
     * A build refused for a reference names the module and the reference as written, with why, when the reference is
     * relative: cut at 200 characters, control characters as {@code ?}. An absolute reference is named by its kind only.
     */
    @Test
    void aRefusedRelativeReferenceIsNamedAsWrittenAndAnAbsoluteOneByItsKind(@TempDir Path root) {
        Path pkg = root.resolve("pkg");
        Path common = root.resolve("common");
        write(root.resolve("escape.xsl"), module("<xsl:template name='inc'>outside</xsl:template>"));
        write(pkg.resolve("lib/inc.xsl"), module("<xsl:template name='inc'>inc</xsl:template>"));
        String call = "<xsl:output method='text'/><xsl:template match='/'><xsl:call-template name='inc'/></xsl:template>";
        String longer = "a/".repeat(150) + "x.xsl";
        write(common.resolve("xslt/dep.xsl"), module("<xsl:include href='../../escape.xsl'/>" + call));
        Map<String, String> expected = new java.util.TreeMap<>(Map.of(
                "up.xsl", "rail8:///up.xsl the reference '../escape.xsl' was refused: it leaves the package",
                "entity.xsl", "rail8:///entity.xsl the reference '../escape.ent' was refused: it leaves the package",
                "shadow.xsl", "rail8:///shadow.xsl the reference '../escape.xsl' was refused: it leaves the package",
                "control.xsl", "rail8:///control.xsl the reference '../es?cape.xsl' was refused: it is not a URI",
                "long.xsl", "rail8:///long.xsl the reference '" + longer.substring(0, 200) + "…' was refused: it is not a URI",
                "base.xsl", "rail8:///base.xsl the reference 'inc.xsl' was refused: its base is not a module this build read",
                "common:xslt/dep.xsl", "rail8://common/xslt/dep.xsl the reference '../../escape.xsl' was refused: it leaves the dependency common"));
        write(pkg.resolve("up.xsl"), module("<xsl:include href='../escape.xsl'/>" + call));
        write(pkg.resolve("entity.xsl"), "<!DOCTYPE xsl:stylesheet [<!ENTITY e SYSTEM '../escape.ent'>]>"
                + module("<xsl:template name='inc'>&e;</xsl:template>" + call));
        write(pkg.resolve("shadow.xsl"), module("<xsl:include _href=\"{'..' || '/escape.xsl'}\"/>" + call));
        write(pkg.resolve("control.xsl"), module("<xsl:include href='../es&#127;cape.xsl'/>" + call));
        write(pkg.resolve("long.xsl"), module("<xsl:include href='" + longer.replace("x.xsl", "x y.xsl") + "'/>" + call));
        write(pkg.resolve("base.xsl"), module("<xsl:include xml:base='lib/' href='inc.xsl'/>" + call));
        String[] absolute = {root.resolve("escape.xsl").toString(), root.resolve("escape.xsl").toUri().toString(), "C:\\escape.xsl", "\\\\host\\escape.xsl",
                "rail8:///lib/inc.xsl", "http://example.com/escape.xsl"};
        for (int i = 0; i < absolute.length; i++) {
            write(pkg.resolve("abs" + i + ".xsl"), module("<xsl:include href='" + absolute[i] + "'/>" + call));
            expected.put("abs" + i + ".xsl", "rail8:///abs" + i + ".xsl an absolute reference was refused");
        }
        List<String> wrong = new ArrayList<>();
        for (Map.Entry<String, String> m : expected.entrySet()) {
            try {
                wrong.add(m.getKey() + " -> built, gives " + run(xslt.create(Flow.step(m.getKey()), resources(pkg, Map.of("common", common), new HashSet<>()))));
            } catch (IllegalArgumentException refused) {
                String text = refused.getMessage();
                if (!text.contains(m.getValue())) wrong.add(m.getKey() + " -> " + text);
                if (text.contains(root.toString()) || text.contains("example.com")) wrong.add(m.getKey() + " -> names more than the module wrote: " + text);
            }
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
    }
}
