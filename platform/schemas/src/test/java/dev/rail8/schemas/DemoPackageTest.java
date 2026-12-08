package dev.rail8.schemas;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P0-12 acceptance: the schemas validate the demo package (examples/demo), file by file and across files. */
class DemoPackageTest {

    static final Path DEMO = Path.of("..", "..", "examples", "demo");

    @Test
    void everyDocumentOfTheDemoPackageIsValidAgainstTheSchemaOfItsKind() throws IOException {
        List<Path> files;
        try (Stream<Path> s = Files.walk(DEMO)) {
            files = s.filter(p -> p.toString().endsWith(".yaml") || p.toString().endsWith(".yml") || p.toString().endsWith(".json")).filter(p -> !isData(DEMO.relativize(p))).sorted().toList();
        }
        assertTrue(files.size() >= 22, "package.yaml, nine endpoints, six flows and their tests: " + files);
        for (Path f : files) {
            JsonObject doc = Documents.read(f);
            Schemas schema = Schemas.forKind(doc.getString("kind"));
            Schemas.Report r = schema.validate(doc);
            assertTrue(r.valid(), f + ": " + r);
        }
    }

    /**
     * Whether a file is data a document names, with no kind of its own: a fixture, a mapping or a schema the mapping
     * reads, in a folder of that name at any depth of the package.
     */
    private static boolean isData(Path inPackage) {
        for (Path name : inPackage) {
            if (name.toString().equals("fixtures") || name.toString().equals("mappings") || name.toString().equals("structures")) return true;
        }
        return false;
    }

    @Test
    void theFlowReferencesOnlyEndpointsThatExistAndTheTestOnlyFixturesThatExist() throws IOException {
        Package pkg = Package.load(DEMO);
        assertEquals("demo", pkg.name());
        assertEquals(Set.of("http-in", "http-in-async", "http-in-greet", "http-in-order", "order-partner-call", "order-partner-in", "sftp-inbox", "partner-domestic", "partner-foreign"), pkg.endpointIds());
        assertEquals(Set.of("invoice-sync", "invoice-async", "sftp-invoice", "order-jq", "order-partner", "greet"), Set.copyOf(pkg.flowIds()));
        List<String> problems = pkg.crossCheck();
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    @Test
    void crossCheckNamesADanglingEndpointAndAMissingFixture(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("flows"));
        Files.writeString(dir.resolve("package.yaml"), "schemaVersion: 1\nkind: package\ntitle: P\nname: p\nversion: 1.0.0\n");
        Files.writeString(dir.resolve("flows/f.yaml"), """
                schemaVersion: 1
                kind: flow
                title: F
                id: f
                version: 1.0.0
                from: { endpoint: nowhere }
                delivery: { mode: sync }
                limits: { maxBodyBytes: 10 }
                steps: [ { type: xsd, id: a00001, name: v, schema: lost.xsd }, { type: xslt, id: a00002, name: map, stylesheet: lost.xsl }, { type: to, id: a00003, name: out, endpoint: also-nowhere } ]
                """);
        Files.writeString(dir.resolve("flows/f.test.yaml"), """
                schemaVersion: 1
                kind: test
                flow: g
                mocks: { ghost: { reply: fixtures/no-ack.xml } }
                cases: [ { name: c, send: fixtures/missing.xml, expect: { steps: 1 } } ]
                """);
        Package pkg = Package.load(dir);
        assertEquals("package p at " + dir, pkg.toString());
        List<String> problems = pkg.crossCheck();
        assertTrue(problems.stream().anyMatch(p -> p.contains("nowhere")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.contains("also-nowhere")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.contains("missing.xml")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.contains("flow 'g'")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.contains("mock for endpoint 'ghost'")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.contains("no-ack.xml")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.contains("lost.xsl")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.contains("step 'v' schema") && p.contains("lost.xsd")), problems.toString());
        assertEquals(8, problems.size(), problems.toString());
    }
}
