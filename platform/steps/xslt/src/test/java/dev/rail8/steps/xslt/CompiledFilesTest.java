package dev.rail8.steps.xslt;

import dev.rail8.api.Hash;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepResources;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static dev.rail8.steps.xslt.XsltCompileCacheTest.XSL;
import static dev.rail8.steps.xslt.XsltCompileCacheTest.module;
import static dev.rail8.steps.xslt.XsltCompileCacheTest.step;
import static dev.rail8.steps.xslt.XsltCompileCacheTest.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX-17, beyond the packet's cases: where a read lies for the next flow when it was reached through an absolute
 * reference, and a file that cannot be read.
 */
class CompiledFilesTest {

    final XsltCompileCacheTest cache = new XsltCompileCacheTest();
    final XsltStepFactory factory = cache.factory;

    /** A main stylesheet that includes {@code href} and outputs what its template {@code x} writes. */
    static String including(String href) {
        return XSL + "<xsl:include href=\"" + href + "\"/><xsl:output method=\"text\"/>"
                + "<xsl:template match=\"/\"><xsl:call-template name=\"x\"/></xsl:template></xsl:stylesheet>";
    }

    @Test
    void anAbsolutePathIncludeIsRefusedForTheNextFlow(@TempDir Path a, @TempDir Path b) throws IOException {
        Path first = a.resolve("flow");
        String reference = first.toAbsolutePath().normalize().resolve("sub/x.xsl").toString();   // a path, not a file: URI
        write(first.resolve("main.xsl"), including(reference));
        write(first.resolve("sub/x.xsl"), module("include A"));
        Path second = b.resolve("flow");
        write(second.resolve("main.xsl"), including(reference));
        write(second.resolve("sub/x.xsl"), module("include A"));
        assertEquals("include A", cache.transform(factory.create(step("main.xsl"), cache.resources(first))),
                "fixture: the absolute path lies inside the first flow's directory");
        StepConfig step = step("main.xsl");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> factory.create(step, cache.resources(second)),
                "an include written as an absolute path stays where it is: the next flow's build reads it there and is refused");
        assertTrue(e.getMessage().contains("rail8:///main.xsl " + Flow.ABSOLUTE_REFUSED), e.getMessage());
        assertFalse(e.getMessage().contains(a.toString()) || e.getMessage().contains(b.toString()), "no folder: " + e.getMessage());
        assertEquals(1, factory.compiledStylesheets());
    }

    @Test
    void aModuleReachedThroughAnAbsoluteIncludeReadsItsOwnIncludesWhereItLies(@TempDir Path root) throws IOException {
        Path inner = root.resolve("inner");   // the first flow's directory, inside the second flow's
        String absolute = inner.toAbsolutePath().normalize().resolve("sub/x.xsl").toUri().toString();
        write(inner.resolve("main.xsl"), including(absolute));
        write(inner.resolve("sub/x.xsl"), XSL + "<xsl:include href=\"y.xsl\"/></xsl:stylesheet>");
        write(inner.resolve("sub/y.xsl"), module("inner y"));
        write(root.resolve("main.xsl"), including(absolute));
        write(root.resolve("sub/y.xsl"), module("outer y"));   // where y.xsl would lie had it moved with the main file: never read
        assertEquals("inner y", cache.transform(factory.create(step("main.xsl"), cache.resources(inner))), "fixture");
        Set<Path> fresh = new HashSet<>();
        new SaxonXml().steps().get(0).create(step("main.xsl"), cache.resources(root, fresh));

        Set<Path> hit = new HashSet<>();
        String out = cache.transform(factory.create(step("main.xsl"), cache.resources(root, hit)));

        assertEquals("inner y", out);
        assertEquals(2, factory.compiledStylesheets(),
                "the second flow reads the same files, inner/sub/x.xsl and the y.xsl next to it, under other spellings: compiled on its own");
        assertEquals(fresh, hit, "it reads inner/sub/y.xsl, as the first does, not sub/y.xsl");
    }

    @Test
    void aModuleThatCannotBeReadDoesNotBuildAndIsNotKept(@TempDir Path dir) throws IOException {
        Path flow = unreadable(dir);
        for (int build = 0; build < 2; build++) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> factory.create(step("main.xsl"), cache.resources(flow)));
            assertTrue(e.getMessage().contains(": stylesheet rail8:///main.xsl does not compile: "), e.getMessage());
            assertFalse(e.getMessage().contains(dir.toString()), "no folder: " + e.getMessage());
        }
        assertEquals(0, factory.compiledStylesheets(), "a build that fails keeps nothing");
    }

    @Test
    void aReadFromAModuleThatWasNotReadIsNeverTheSame(@TempDir Path a, @TempDir Path b) throws IOException {
        Path first = a.resolve("flow").toAbsolutePath().normalize();
        Path second = b.resolve("flow").toAbsolutePath().normalize();
        write(first.resolve("data/x.xsl"), "x");
        write(second.resolve("data/x.xsl"), "x");
        Hash x = cache.rt.hasher().hashOf(Buffer.buffer("x"));
        CompiledFiles.Recorder fromMain = new CompiledFiles.Recorder("rail8:///main.xsl", x);
        fromMain.read("rail8:///main.xsl", "data/x.xsl", "rail8:///data/x.xsl", x);
        CompiledFiles.Recorder fromNone = new CompiledFiles.Recorder("rail8:///main.xsl", x);
        fromNone.read("rail8:///none.xsl", "data/x.xsl", "rail8:///data/x.xsl", x);
        Set<Path> reported = new HashSet<>();

        assertFalse(fromNone.files().sameIn("rail8:///main.xsl", second.resolve("main.xsl"), cache.resources(second, reported)),
                "a read is replayed only from a module the build read: from any other it is not the same");
        assertEquals(Set.of(), reported, "nothing reported on a miss");
        assertTrue(fromMain.files().sameIn("rail8:///main.xsl", second.resolve("main.xsl"), cache.resources(second, reported)),
                "fixture: the same reference from the same module reaches a file of the same spelling and bytes");
        assertEquals(Set.of(second.resolve("data/x.xsl")), reported);
        write(first.resolve("data/x.xsl"), "y");
        assertFalse(fromMain.files().sameIn("rail8:///main.xsl", first.resolve("main.xsl"), cache.resources(first, new HashSet<>())),
                "other bytes under the same spelling: not the same");
    }

    /** {@code pkg}'s resources with {@code common} its one dependency (P2-02b), every read reported to {@code reads}. */
    StepResources withCommon(Path pkg, Path common, Set<Path> reads) {
        return new StepResources(cache.rt.clock(), cache.rt.timer(), cache.rt.ids(), cache.rt.blobs(), cache.rt.hasher(), 65536, pkg, reads::add,
                Map.of("common", common));
    }

    /**
     * P2-02b (D-087): a stylesheet two packages name as {@code common:xslt/to-ubl.xsl} lies in the one directory of common's pinned
     * version; its include resolves there, not in either package (which has a file of that name too). The second package's compile
     * is served from the cache — the same files, where they lie — and reports what the compile read, so the cached files' check keeps
     * the dependencies of the resources it was given.
     */
    @Test
    void aDependencyStylesheetIsServedFromTheCacheForTheNextPackage(@TempDir Path root) throws IOException {
        Path common = root.resolve("packages/common/" + "c".repeat(64)).toAbsolutePath().normalize();
        write(common.resolve("xslt/to-ubl.xsl"), including("lib.xsl"));
        write(common.resolve("xslt/lib.xsl"), module("common's lib"));
        Path invoice = root.resolve("packages/invoice/" + "1".repeat(64)).toAbsolutePath().normalize();
        Path billing = root.resolve("packages/billing/" + "2".repeat(64)).toAbsolutePath().normalize();
        write(invoice.resolve("xslt/lib.xsl"), module("invoice's lib"));   // the include's name at the package root: never read
        write(billing.resolve("xslt/lib.xsl"), module("billing's lib"));
        Set<Path> compiled = new HashSet<>();
        assertEquals("common's lib", cache.transform(factory.create(step("common:xslt/to-ubl.xsl"), withCommon(invoice, common, compiled))),
                "fixture: the include resolves next to the including file, in common");
        assertEquals(Set.of(common.resolve("xslt/to-ubl.xsl"), common.resolve("xslt/lib.xsl")), compiled, "fixture: the compile read common's two files");

        Set<Path> hit = new HashSet<>();
        String out = cache.transform(factory.create(step("common:xslt/to-ubl.xsl"), withCommon(billing, common, hit)));

        assertEquals("common's lib", out);
        assertEquals(1, factory.compiledStylesheets(), "the second package's compile reads the same files in common: served from the cache");
        assertEquals(compiled, hit, "the hit reports common's files, as the compile did");
    }

    /** {@code <dir>/flow/main.xsl} including {@code data/x.xsl}, a link to {@code /proc/self/mem}, a file whose read fails. */
    static Path unreadable(Path dir) throws IOException {
        Path flow = dir.resolve("flow");
        write(flow.resolve("main.xsl"), including("data/x.xsl"));
        Files.createDirectories(flow.resolve("data"));
        Files.createSymbolicLink(flow.resolve("data/x.xsl"), Path.of("/proc/self/mem"));
        return flow;
    }
}
