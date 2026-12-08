package dev.rail8.schemas;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1-09d1a (D-059): {@link Package#problems()} is everything a deploy refuses a package for before any component is asked:
 * each document against its kind's schema ({@code <file> at '<pointer>': <message>}), then the endpoint and flow ids that
 * two files declare (load keeps only one of them), then {@link Package#crossCheck()}.
 */
class PackageTest {

    static final String PACKAGE = "schemaVersion: 1\nkind: package\ntitle: Shop\nname: shop\nversion: 1.0.0\n";
    static final String IN = "schemaVersion: 1\nkind: endpoint\nid: in\nscheme: http\ndirection: in\nconfig: { port: 8080 }\n";
    static final String PARTNER = "schemaVersion: 1\nkind: endpoint\nid: partner\nscheme: http\ndirection: out\nconfig: { url: http://localhost:8090/echo }\n";

    static String flow(String id, long maxBodyBytes, String toEndpoint) {
        return titled(id, "Flow " + id, maxBodyBytes, toEndpoint);
    }

    static String titled(String id, String title, long maxBodyBytes, String toEndpoint) {
        return """
                schemaVersion: 1
                kind: flow
                title: "%s"
                id: %s
                version: 1.0.0
                from: { endpoint: in }
                delivery: { mode: sync }
                limits: { maxBodyBytes: %d }
                steps: [ { type: to, id: a00001, name: send, endpoint: %s } ]
                """.formatted(title, id, maxBodyBytes, toEndpoint);
    }

    static Path write(Path dir, String relative, String text) throws IOException {
        Path file = dir.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        return file;
    }

    /** What the validator says about {@code file}, in the form problems() reports it: {@code <file name> at '<pointer>': <message>}. */
    static List<String> schemaLines(Path file) {
        Schemas.Report r = Schemas.forKind(Documents.read(file).getString("kind")).validate(Documents.read(file));
        assertFalse(r.valid(), "fixture: " + file.getFileName() + " violates its schema");
        List<String> lines = new ArrayList<>();
        for (Schemas.Problem p : r.problems()) lines.add(file.getFileName() + " at '" + p.path() + "': " + p.message());
        return lines;
    }

    /**
     * One file per kind breaks its schema, each at its own pointer (the flow's two levels deep), an endpoint id is declared twice
     * and a second, schema-valid flow sends to an endpoint that is not there (crossCheck() skips documents their schema refuses):
     * the schema problems come first, each naming its file and pointer, then the duplicate, then exactly what crossCheck() says.
     */
    @Test
    void problemsNameFileAndPointerOfASchemaViolation(@TempDir Path dir) throws IOException {
        List<Path> broken = List.of(
                write(dir, "package.yaml", "schemaVersion: 1\nkind: package\ntitle: Shop\nname: shop\nversion: one\n"),
                write(dir, "endpoints/partner.yaml", PARTNER.replace("direction: out", "direction: sideways")),
                write(dir, "flows/orders.yaml", flow("orders", 0, "partner")),
                write(dir, "flows/orders.test.yaml", """
                        schemaVersion: 1
                        kind: test
                        flow: orders
                        cases: [ { name: c, send: fixtures/in.xml, expect: { steps: many } } ]
                        """));
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner-copy.yaml", PARTNER);
        write(dir, "fixtures/in.xml", "<in/>");
        write(dir, "flows/audit.yaml", flow("audit", 1024, "nowhere"));   // schema-valid: crossCheck() looks at it

        List<String> expected = new ArrayList<>();
        for (Path f : broken) expected.addAll(schemaLines(f));
        assertTrue(expected.contains("orders.yaml at '/limits/maxBodyBytes': 0 is less than 1"), "fixture: the flow's violation is two levels deep: " + expected);
        assertTrue(expected.stream().anyMatch(l -> l.startsWith("package.yaml at '/version'")), "fixture: " + expected);
        assertTrue(expected.stream().anyMatch(l -> l.startsWith("partner.yaml at '/direction'")), "fixture: " + expected);
        assertTrue(expected.stream().anyMatch(l -> l.startsWith("orders.test.yaml at '/cases/0/expect/steps'")), "fixture: " + expected);

        Package pkg = Package.load(dir);
        List<String> crossCheck = pkg.crossCheck();
        assertTrue(crossCheck.stream().anyMatch(p -> p.contains("nowhere")), "fixture: the dangling endpoint is a cross-check problem: " + crossCheck);

        List<String> problems = pkg.problems();
        String all = String.join("\n", problems);
        assertEquals(expected.size() + 1 + crossCheck.size(), problems.size(), "every schema problem, one duplicate, the cross-check:\n" + all);
        List<String> unmatched = new ArrayList<>(expected);
        for (String p : problems.subList(0, expected.size())) {
            String suffix = unmatched.stream().filter(p::endsWith).findFirst().orElse(null);
            assertTrue(suffix != null, "a schema problem '<file> at '<pointer>': <message>' first, was '" + p + "'; expected one of " + unmatched + "\n" + all);
            unmatched.remove(suffix);
        }
        assertEquals(List.of(), unmatched, "every schema problem of every document is reported:\n" + all);
        assertDuplicate(problems.get(expected.size()), "partner", "partner.yaml", "partner-copy.yaml");
        assertEquals(crossCheck, problems.subList(expected.size() + 1, problems.size()), "crossCheck() comes last, as it is");
    }

    /** A flow that still sets {@code onFailure} is told, at the key, that an ordered flow always stops: one line, nothing else. */
    @Test
    void aFlowThatSetsOnFailureIsToldAnOrderedFlowAlwaysStops(@TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        write(dir, "flows/orders.yaml", flow("orders", 1024, "partner").replace("delivery: { mode: sync }", "delivery: { mode: sync }\nonFailure: park"));
        List<String> problems = Package.load(dir).problems();
        assertEquals(List.of("flows/orders.yaml at '/onFailure': " + Package.ON_FAILURE_GONE), problems);
        assertTrue(Package.ON_FAILURE_GONE.contains("always stops"), Package.ON_FAILURE_GONE);
    }

    @Test
    void aDuplicateFlowIdIsAProblem(@TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        write(dir, "flows/a.yaml", flow("orders", 1024, "partner"));
        write(dir, "flows/b.yaml", flow("orders", 2048, "partner"));
        Package pkg = Package.load(dir);
        assertEquals(List.of(), pkg.crossCheck(), "fixture: every file is valid and consistent but for the duplicate");
        List<String> problems = pkg.problems();
        assertEquals(1, problems.size(), "the duplicate and nothing else: " + problems);
        assertDuplicate(problems.get(0), "orders", "a.yaml", "b.yaml");
    }

    @Test
    void aDuplicateEndpointIdIsAProblem(@TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/a.yaml", PARTNER);
        write(dir, "endpoints/b.yaml", PARTNER.replace("/echo", "/echo-foreign"));
        write(dir, "flows/orders.yaml", flow("orders", 1024, "partner"));
        Package pkg = Package.load(dir);
        assertEquals(List.of(), pkg.crossCheck(), "fixture: every file is valid and consistent but for the duplicate");
        List<String> problems = pkg.problems();
        assertEquals(1, problems.size(), "the duplicate and nothing else: " + problems);
        assertDuplicate(problems.get(0), "partner", "a.yaml", "b.yaml");
    }

    /**
     * Round 2 (decided by the architect): crossCheck() runs only over documents that passed their schema. A flow whose {@code from}
     * is no object is a schema problem naming its file — never a ClassCastException — and its steps are not cross-checked: the
     * step's endpoint that is not in the package (the witness that the skip happened) adds nothing.
     */
    @Test
    void aFlowTheSchemaRefusesGivesProblemsNotAnException(@TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        Path refused = write(dir, "flows/orders.yaml", flow("orders", 1024, "nowhere").replace("from: { endpoint: in }", "from: x"));
        List<String> expected = schemaLines(refused);
        assertTrue(expected.stream().anyMatch(l -> l.startsWith("orders.yaml at '/from'")), "fixture: the schema refuses 'from: x': " + expected);
        Package pkg = Package.load(dir);

        List<String> problems = assertDoesNotThrow(pkg::problems, "a document the schema refuses is a problem, not an exception");

        String all = String.join("\n", problems);
        assertEquals(expected.size(), problems.size(), "the flow's schema problems and nothing else, no cross-check of the refused flow:\n" + all);
        List<String> unmatched = new ArrayList<>(expected);
        for (String p : problems) {
            String suffix = unmatched.stream().filter(p::endsWith).findFirst().orElse(null);
            assertTrue(suffix != null, "a schema problem '<file> at '<pointer>': <message>', was '" + p + "'; expected one of " + unmatched + "\n" + all);
            unmatched.remove(suffix);
        }
    }

    /** A schema-valid flow {@code orders} from {@code in} with this one step (YAML flow mapping). */
    static String flowWithStep(String step) {
        return """
                schemaVersion: 1
                kind: flow
                title: Orders
                id: orders
                version: 1.0.0
                from: { endpoint: in }
                delivery: { mode: sync }
                limits: { maxBodyBytes: 1024 }
                steps: [ %s ]
                """.formatted(step);
    }

    /** Every field crossCheck() reads from a step that the flow schema leaves untyped, with a value of the wrong type. */
    static Stream<Arguments> mistypedStepFields() {
        return Stream.of(
                Arguments.of("endpoints", "{ type: to, id: a00002, name: send, endpoint: partner, endpoints: x }"),
                Arguments.of("endpoints", "{ type: to, id: a00007, name: send, endpoint: partner, endpoints: { domestic: 42 } }"),
                Arguments.of("endpoint", "{ type: to, id: a00008, name: send, byProp: PARTNER, endpoints: { domestic: partner }, endpoint: 42 }"),
                Arguments.of("stylesheet", "{ type: to, id: a00003, name: send, endpoint: partner, stylesheet: 42 }"),
                Arguments.of("schema", "{ type: to, id: a00004, name: send, endpoint: partner, schema: 42 }"));
    }

    /**
     * Round 3 (d1a review round 1): a step's fields beyond its type's requirements are untyped in the flow schema
     * ({@code additionalProperties: true}; a {@code to} step needs only one of {@code endpoint} and {@code byProp} + {@code endpoints}).
     * Each field crossCheck() reads, given a value of the wrong type, is a problem line naming the file by its package-relative path
     * and the field: never an exception (a non-object {@code endpoints} threw ClassCastException), never a line that does not say
     * where (vert.x {@code getString} turns 42 into "42" without a word).
     */
    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("mistypedStepFields")
    void aMistypedStepFieldIsAProblemNotAnException(String field, String step, @TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        String flow = flowWithStep(step);
        assertTrue(Schemas.FLOW.validate(Documents.yaml(flow)).valid(), "fixture: the schema accepts " + step + ": " + Schemas.FLOW.validate(Documents.yaml(flow)));
        write(dir, "flows/orders.yaml", flow);
        Package pkg = Package.load(dir);

        List<String> problems = assertDoesNotThrow(pkg::problems, "a mistyped " + field + " is a problem, not an exception");

        assertTrue(problems.stream().anyMatch(l -> l.contains("flows/orders.yaml") && l.contains(field)),
                "a line names flows/orders.yaml and the field '" + field + "': " + problems);
    }

    /**
     * Round 3 (d1a review round 1): every problem line names its file by the path relative to the package directory, never by an
     * absolute path: a schema problem, and the files that do not exist (a flow's stylesheet, a test's fixture and mock reply).
     */
    @Test
    void problemLinesNameThePackageRelativePath(@TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        write(dir, "flows/bad.yaml", flow("bad", 0, "partner"));
        write(dir, "flows/orders.yaml", flowWithStep("{ type: xslt, id: a00005, name: map, stylesheet: missing.xsl }"));
        write(dir, "flows/orders.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: orders
                mocks: { partner: { reply: fixtures/gone.xml } }
                cases: [ { name: c, send: fixtures/missing.xml, expect: { steps: 1 } } ]
                """);

        List<String> problems = Package.load(dir).problems();

        String all = String.join("\n", problems);
        assertTrue(problems.stream().anyMatch(l -> l.startsWith("flows/bad.yaml at '/limits/maxBodyBytes'")), "the schema problem, package-relative:\n" + all);
        assertTrue(problems.stream().anyMatch(l -> l.contains("flows/orders.yaml") && l.contains("missing.xsl")), "the missing stylesheet:\n" + all);
        assertTrue(problems.stream().anyMatch(l -> l.contains("flows/orders.test.yaml") && l.contains("missing.xml")), "the missing fixture:\n" + all);
        assertTrue(problems.stream().anyMatch(l -> l.contains("flows/orders.test.yaml") && l.contains("gone.xml")), "the missing mock reply:\n" + all);
        for (String absolute : List.of(dir.toAbsolutePath().toString(), dir.toRealPath().toString())) {
            for (String l : problems) assertFalse(l.contains(absolute), "no absolute path (" + absolute + ") in '" + l + "'");
        }
    }

    @Test
    void theDemoPackageHasNoProblems() throws IOException {
        Package demo = Package.load(DemoPackageTest.DEMO);
        assertEquals("demo", demo.name(), "fixture: the demo package was read");
        assertEquals(List.of(), demo.problems());
    }

    // --- P1-09d1b (F1): the documents by id, as the deploy reads them

    /**
     * {@code manifest()} is package.yaml as a JSON object; {@code endpoints()} and {@code flows()} map each id to its document;
     * {@code flowFile(id)} is the file a flow was read from, by its id, whatever the file is called.
     */
    @org.junit.jupiter.api.Test
    void manifestEndpointsAndFlowsAreTheDocumentsById(@TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        write(dir, "flows/orders.yaml", flow("orders", 1024, "partner"));
        Path renamed = write(dir, "flows/refund-flow.yaml", flow("refunds", 2048, "partner"));   // flows/ itself: sub-folders come with P2-02a (D-060 d)
        Package pkg = Package.load(dir);

        io.vertx.core.json.JsonObject manifest = pkg.manifest();
        assertEquals("shop", manifest.getString("name"));
        assertEquals("1.0.0", manifest.getString("version"));
        assertEquals("package", manifest.getString("kind"));

        assertEquals(java.util.Set.of("in", "partner"), pkg.endpoints().keySet());
        assertEquals("in", pkg.endpoints().get("in").getString("direction"));
        assertEquals(8080, pkg.endpoints().get("in").getJsonObject("config").getInteger("port"));
        assertEquals("http://localhost:8090/echo", pkg.endpoints().get("partner").getJsonObject("config").getString("url"));

        assertEquals(java.util.Set.of("orders", "refunds"), pkg.flows().keySet());
        assertEquals(1024L, pkg.flows().get("orders").getJsonObject("limits").getLong("maxBodyBytes"));
        assertEquals(2048L, pkg.flows().get("refunds").getJsonObject("limits").getLong("maxBodyBytes"));
        assertEquals("partner", pkg.flows().get("refunds").getJsonArray("steps").getJsonObject(0).getString("endpoint"));

        assertTrue(Files.isSameFile(dir.resolve("flows/orders.yaml"), pkg.flowFile("orders")), "orders was read from flows/orders.yaml: " + pkg.flowFile("orders"));
        assertTrue(Files.isSameFile(renamed, pkg.flowFile("refunds")), "refunds was read from a file named otherwise: " + pkg.flowFile("refunds"));
    }

    /** What the accessors return is the caller's own copy: changing it changes neither the next answer nor what problems() judges. */
    @org.junit.jupiter.api.Test
    void theAccessorsReturnDeepCopies(@TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        write(dir, "flows/orders.yaml", flow("orders", 1024, "partner"));
        Package pkg = Package.load(dir);
        assertEquals(List.of(), pkg.problems(), "fixture: a valid package");

        pkg.manifest().put("name", "Not A Name").put("dependencies", "x");
        pkg.endpoints().get("in").put("direction", "sideways").getJsonObject("config").put("port", "x");
        pkg.flows().get("orders").getJsonObject("limits").put("maxBodyBytes", -1);
        pkg.flows().get("orders").getJsonArray("steps").getJsonObject(0).put("endpoint", "nowhere");

        assertEquals("shop", pkg.manifest().getString("name"));
        assertFalse(pkg.manifest().containsKey("dependencies"));
        assertEquals("in", pkg.endpoints().get("in").getString("direction"));
        assertEquals(8080, pkg.endpoints().get("in").getJsonObject("config").getInteger("port"));
        assertEquals(java.util.Set.of("in", "partner"), pkg.endpoints().keySet());
        assertEquals(java.util.Set.of("orders"), pkg.flows().keySet());
        assertEquals(1024L, pkg.flows().get("orders").getJsonObject("limits").getLong("maxBodyBytes"));
        assertEquals("partner", pkg.flows().get("orders").getJsonArray("steps").getJsonObject(0).getString("endpoint"));
        assertEquals(List.of(), pkg.problems(), "problems() judges the documents as loaded");
    }

    /** Carried into d1b: a {@code stylesheet} or {@code schema} that is not a string is a line saying so, naming the file, flow and step. */
    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"stylesheet", "schema"})
    void aNonStringStylesheetOrSchemaSaysItMustBeAString(String field, @TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        write(dir, "flows/orders.yaml", flowWithStep("{ type: to, id: a00006, name: send, endpoint: partner, " + field + ": 42 }"));

        List<String> problems = Package.load(dir).problems();

        assertTrue(problems.contains("flows/orders.yaml: flow 'orders' step 'send' " + field + " must be a string, was 42"), "the line: " + problems);
    }

    // --- P1-09d1b (implementer): what the deploy's 422 says when the load itself stops

    /** A file that does not parse stops the load; the refusal starts with that file's package-relative path and says why. */
    @org.junit.jupiter.api.Test
    void aFileThatDoesNotParseStopsTheLoadNamingItsRelativePath(@TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "flows/broken.yaml", "id: [unclosed\n");

        IllegalArgumentException refused = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> Package.load(dir));

        assertTrue(refused.getMessage().startsWith("flows/broken.yaml: not valid YAML: "), "the file, relative, then the parser's reason: " + refused.getMessage());
        assertFalse(refused.getMessage().contains(dir.toString()), "no absolute path: " + refused.getMessage());
    }

    /** A package without package.yaml stops the load naming the file and the kind of failure, never the absolute path the JDK names. */
    @org.junit.jupiter.api.Test
    void aMissingManifestStopsTheLoadNamingPackageYaml(@TempDir Path dir) throws IOException {
        write(dir, "endpoints/in.yaml", IN);

        IllegalArgumentException refused = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> Package.load(dir));

        assertEquals("package.yaml: cannot be read (NoSuchFileException)", refused.getMessage());
    }

    @org.junit.jupiter.api.Test
    void flowFileOfAnUnknownIdIsRefusedNamingIt(@TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        write(dir, "flows/orders.yaml", flow("orders", 1024, "partner"));

        IllegalArgumentException refused = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> Package.load(dir).flowFile("refunds"));

        assertTrue(refused.getMessage().contains("'refunds'"), refused.getMessage());
    }

    /**
     * Two flows whose titles fold to the same text, differing only in case, width and spaces, are one problem naming the title
     * key and both files; a third flow with its own title adds none.
     */
    @Test
    void twoFlowsWithOneTitleByTheFoldAreOneProblem(@TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        write(dir, "flows/orders.yaml", titled("orders", "Orders  in", 1024, "partner"));
        write(dir, "flows/refunds.yaml", titled("refunds", "ＯＲＤＥＲＳ in", 1024, "partner"));
        write(dir, "flows/returns.yaml", titled("returns", "Returns", 1024, "partner"));

        List<String> problems = Package.load(dir).problems();

        assertEquals(1, problems.size(), "the one shared title and nothing else: " + problems);
        assertTrue(problems.get(0).contains("title"), problems.get(0));
        assertDuplicate(problems.get(0), "flow", "flows/orders.yaml", "flows/refunds.yaml");
    }

    /** A flow and a package.yaml without a title each fail their schema, naming {@code title}. */
    @Test
    void aFlowOrAManifestWithoutATitleIsAProblemNamingTitle(@TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE.replace("title: Shop\n", ""));
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        write(dir, "flows/orders.yaml", flow("orders", 1024, "partner").replace("title: \"Flow orders\"\n", ""));

        List<String> problems = Package.load(dir).problems();

        assertEquals(2, problems.size(), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.startsWith("package.yaml") && p.contains("title")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.startsWith("flows/orders.yaml") && p.contains("title")), problems.toString());
    }

    /** A duplicate names the id and both files that declare it. */
    static void assertDuplicate(String problem, String id, String firstFile, String secondFile) {
        assertTrue(problem.contains(id), "names the id '" + id + "': " + problem);
        assertTrue(problem.contains(firstFile), "names " + firstFile + ": " + problem);
        assertTrue(problem.contains(secondFile), "names " + secondFile + ": " + problem);
    }

    /**
     * A test case whose {@code expect.sent} names an endpoint the package does not have is exactly one problem naming the test
     * document, the case and the key; the same case sending to an endpoint of the package is none.
     */
    @Test
    void aSentKeyNamingNoEndpointOfThePackageIsOneProblem(@TempDir Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        write(dir, "flows/orders.yaml", flow("orders", 1024, "partner"));
        write(dir, "fixtures/in.xml", "<in/>");
        String test = """
                schemaVersion: 1
                kind: test
                flow: orders
                cases: [ { name: ghost, send: fixtures/in.xml, expect: { sent: { %s: { count: 1 } } } } ]
                """;
        write(dir, "flows/orders.test.yaml", test.formatted("partner"));
        assertEquals(List.of(), Package.load(dir).problems(), "control: partner is an endpoint of the package");

        write(dir, "flows/orders.test.yaml", test.formatted("nowhere"));

        assertEquals(List.of("flows/orders.test.yaml: case 'ghost' expects sends to endpoint 'nowhere' which is not in this package"),
                Package.load(dir).problems());
    }

    // --- P2-03b2 (D-080): a case sends, or its flow's from endpoint is fed

    /** {@code orders} (from {@code in}) with the fixtures a feed case names: {@code fixtures/in.xml} and a folder {@code inbox}. */
    static Path feedPackage(Path dir) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "endpoints/in.yaml", IN);
        write(dir, "endpoints/partner.yaml", PARTNER);
        write(dir, "flows/orders.yaml", flow("orders", 1024, "partner"));
        write(dir, "fixtures/in.xml", "<in/>");
        write(dir, "inbox/order-1.xml", "<Order/>");
        return dir;
    }

    /** {@code flows/orders.test.yaml} with the document's {@code mocks} (a flow-style map, or none) and one case {@code c}. */
    static String feedTest(String documentMocks, String c) {
        return "schemaVersion: 1\nkind: test\nflow: orders\n" + (documentMocks.isEmpty() ? "" : "mocks: " + documentMocks + "\n")
                + "cases: [ " + c + " ]\n";
    }

    static final String SENDS_NOTHING = "flows/orders.test.yaml: case 'c' sends nothing: no send and no files/messages feed on 'in'";

    /**
     * {@code send} is optional: a case without one is valid when its flow's from endpoint is fed — {@code files} or
     * {@code messages}, in the document's mocks or the case's — else it sends nothing, one problem naming the document, the case
     * and the from endpoint. The effective entry counts: a feed on another endpoint does not, and a case's entry for the from
     * endpoint replaces the document's whole (its feed with it).
     */
    @Test
    void aCaseSendsOrItsFromEndpointIsFed(@TempDir Path dir) throws IOException {
        record Variant(String name, String documentMocks, String c, List<String> problems) {}
        List<Variant> variants = List.of(
                new Variant("send, no feed", "", "{ name: c, send: fixtures/in.xml, expect: { steps: 1 } }", List.of()),
                new Variant("document files", "{ in: { files: inbox/*.xml } }", "{ name: c, expect: { steps: 1 } }", List.of()),
                new Variant("document messages", "{ in: { messages: inbox/*.xml } }", "{ name: c, expect: { steps: 1 } }", List.of()),
                new Variant("case files", "", "{ name: c, mocks: { in: { files: inbox/*.xml } }, expect: { steps: 1 } }", List.of()),
                new Variant("case files over a document entry without", "{ in: { delay: 1s } }",
                        "{ name: c, mocks: { in: { files: inbox/*.xml } }, expect: { steps: 1 } }", List.of()),
                new Variant("no send, no feed", "", "{ name: c, expect: { steps: 1 } }", List.of(SENDS_NOTHING)),
                new Variant("a feed on another endpoint", "{ partner: { files: inbox/*.xml } }", "{ name: c, expect: { steps: 1 } }",
                        List.of(SENDS_NOTHING)),
                new Variant("the case's entry replaces the document's feed", "{ in: { files: inbox/*.xml } }",
                        "{ name: c, mocks: { in: { delay: 1s } }, expect: { steps: 1 } }", List.of(SENDS_NOTHING)));
        feedPackage(dir);
        List<String> wrong = new ArrayList<>();
        for (Variant v : variants) {
            write(dir, "flows/orders.test.yaml", feedTest(v.documentMocks(), v.c()));
            List<String> problems = Package.load(dir).problems();
            if (!problems.equals(v.problems())) wrong.add(v.name() + ": expected " + v.problems() + ", was " + problems);
        }
        assertEquals(List.of(), wrong, "each variant: exactly its problems");
    }

    /**
     * {@code expect.status} is the answer to a send: on a case fed and not sent to it is one problem naming the document and the
     * case; the same case with a send is none.
     */
    @Test
    void statusWithoutSendIsAProblem(@TempDir Path dir) throws IOException {
        feedPackage(dir);
        write(dir, "flows/orders.test.yaml", feedTest("{ in: { files: inbox/*.xml } }", "{ name: c, send: fixtures/in.xml, expect: { status: 200 } }"));
        assertEquals(List.of(), Package.load(dir).problems(), "control: status with a send");

        write(dir, "flows/orders.test.yaml", feedTest("{ in: { files: inbox/*.xml } }", "{ name: c, expect: { status: 200 } }"));

        assertEquals(List.of("flows/orders.test.yaml: case 'c' expects a status but sends nothing"), Package.load(dir).problems());
    }

    /**
     * A feed glob whose folder is not in the package is one problem naming the document and the glob — {@code files} or
     * {@code messages}, the document's mocks or a case's; a glob over a folder that exists is none, whether or not a file
     * matches it.
     */
    @Test
    void aFeedGlobWhoseFolderIsMissingIsAProblem(@TempDir Path dir) throws IOException {
        record Variant(String name, String documentMocks, String c, String glob) {}
        List<Variant> variants = List.of(
                new Variant("document files", "{ in: { files: missing/*.xml } }", "{ name: c, expect: { steps: 1 } }", "missing/*.xml"),
                new Variant("document messages", "{ in: { messages: inbox/deeper/*.xml } }", "{ name: c, expect: { steps: 1 } }", "inbox/deeper/*.xml"),
                new Variant("case messages", "{ in: { files: inbox/*.xml } }",
                        "{ name: c, mocks: { in: { messages: absent/*.xml } }, expect: { steps: 1 } }", "absent/*.xml"),
                new Variant("case files on another endpoint", "{ in: { files: inbox/*.xml } }",
                        "{ name: c, mocks: { partner: { files: gone/*.xml } }, expect: { steps: 1 } }", "gone/*.xml"));
        feedPackage(dir);
        write(dir, "order-0.xml", "<Order/>");
        for (String control : List.of("inbox/*.xml", "inbox/*.json", "inbox/order-1.xml", "*.xml")) {   // *.xml: no '/', the package root
            write(dir, "flows/orders.test.yaml", feedTest("{ in: { files: \"" + control + "\" } }", "{ name: c, expect: { steps: 1 } }"));
            assertEquals(List.of(), Package.load(dir).problems(), "control: the folder of " + control + " exists");
        }
        List<String> wrong = new ArrayList<>();
        for (Variant v : variants) {
            write(dir, "flows/orders.test.yaml", feedTest(v.documentMocks(), v.c()));
            List<String> problems = Package.load(dir).problems();
            boolean named = problems.size() == 1 && problems.getFirst().startsWith("flows/orders.test.yaml: ") && problems.getFirst().contains(v.glob());
            if (!named) wrong.add(v.name() + ": " + problems);
        }
        assertEquals(List.of(), wrong, "each variant: one problem naming the document and its glob");
    }

    /**
     * (P2-03b2, adopted from the implementer's scratch, D-078) A feed glob whose folder lies outside the package is one problem
     * naming the document and the glob — though the folder exists and holds a file the glob matches.
     */
    @Test
    void aFeedGlobWhoseFolderLeavesThePackageIsAProblem(@TempDir Path dir) throws IOException {
        Path pkg = feedPackage(dir.resolve("pkg"));
        write(dir, "outside/order.xml", "<Order/>");
        write(pkg, "flows/orders.test.yaml", feedTest("{ in: { files: ../outside/*.xml } }", "{ name: c, expect: { steps: 1 } }"));

        List<String> problems = Package.load(pkg).problems();

        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.getFirst().startsWith("flows/orders.test.yaml: ") && problems.getFirst().contains("../outside/*.xml"), problems.toString());
    }

    /**
     * (P2-03b2 [A]) The feed's folder is the glob's literal parent, read as a plain path as the mock lists it — not the part
     * before the first metacharacter: {@code inbo*}/x.xml, with {@code inbox} there but no folder named {@code inbo*}, is one
     * problem naming the glob; once a folder literally named {@code inbo*} exists, none.
     */
    @Test
    void aFeedFolderIsTheGlobsLiteralParent(@TempDir Path dir) throws IOException {
        feedPackage(dir);
        assertTrue(Files.isDirectory(dir.resolve("inbox")) && Files.notExists(dir.resolve("inbo*")), "fixture: inbox, no folder named inbo*");
        write(dir, "flows/orders.test.yaml", feedTest("{ in: { files: inbo*/x.xml } }", "{ name: c, expect: { steps: 1 } }"));

        List<String> problems = Package.load(dir).problems();

        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.getFirst().startsWith("flows/orders.test.yaml: ") && problems.getFirst().contains("inbo*/x.xml"), problems.toString());

        write(dir, "inbo*/x.xml", "<Order/>");
        List<String> control = Package.load(dir).problems();
        assertEquals(List.of("inbo*: folder name 'inbo*' is not a slug"), control,
                "control: a folder literally named inbo* is the feed's folder — only the layout rule (D-078) speaks of it, no line names the glob");
        assertTrue(control.stream().noneMatch(l -> l.contains("inbo*/x.xml")), "no glob problem: " + control);
    }

    /**
     * {@code files} and {@code messages} on one mock are refused by the test schema — a package problem naming the place, in
     * the document's mocks and in a case's alike, never a throw mid-run.
     */
    @Test
    void filesAndMessagesOnOneMockIsASchemaProblem(@TempDir Path dir) throws IOException {
        feedPackage(dir);
        String both = "{ files: inbox/*.xml, messages: inbox/*.xml }";
        write(dir, "flows/orders.test.yaml", feedTest("{ in: " + both + " }", "{ name: c, expect: { steps: 1 } }"));
        List<String> document = Package.load(dir).problems();
        assertTrue(document.contains("flows/orders.test.yaml at '/mocks/in': Instance matched \"not\" schema"), "in the document's mocks: " + document);
        assertTrue(document.stream().allMatch(l -> l.startsWith("flows/orders.test.yaml at '/mocks")), "schema lines only: " + document);

        write(dir, "flows/orders.test.yaml", feedTest("", "{ name: c, mocks: { in: " + both + " }, expect: { steps: 1 } }"));
        List<String> inCase = Package.load(dir).problems();
        assertTrue(inCase.contains("flows/orders.test.yaml at '/cases/0/mocks/in': Instance matched \"not\" schema"), "in a case's mocks: " + inCase);
        assertTrue(inCase.stream().allMatch(l -> l.startsWith("flows/orders.test.yaml at '/cases")), "schema lines only: " + inCase);
    }
}
