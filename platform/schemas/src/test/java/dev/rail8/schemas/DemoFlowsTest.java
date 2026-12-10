package dev.rail8.schemas;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-06 (GATE checks 3-5, 8): the demo package holds three flows — {@code invoice-sync}, {@code invoice-async} (the same steps at
 * least once, behind its own http door) and {@code sftp-invoice} (a file in the SFTP inbox, the same transformation at least once) —
 * and every secret of its endpoints is a reference, never a literal.
 */
class DemoFlowsTest {

    static final Path DEMO = Path.of("..", "..", "examples", "demo");
    /** An option whose whole value is a secret reference (D-081). */
    static final Pattern REFERENCE = Pattern.compile("secret://[a-z0-9][a-z0-9._-]*");
    /** The option names that carry a credential or the identity of a server: a literal there is a secret in the repo. */
    static final Set<String> SECRET_OPTIONS = Set.of("password", "privateKey", "hostKey", "token", "secret", "secretKey", "accessKey", "apiKey");

    static Package demo() throws IOException {
        return Package.load(DEMO);
    }

    static JsonObject flow(String id) throws IOException {
        JsonObject flow = demo().flows().get(id);
        assertTrue(flow != null, "the demo has a flow '" + id + "', it has " + demo().flowIds());
        return flow;
    }

    static JsonObject endpoint(String id) throws IOException {
        JsonObject endpoint = demo().endpoints().get(id);
        assertTrue(endpoint != null, "the demo has an endpoint '" + id + "', it has " + demo().endpointIds());
        return endpoint;
    }

    static List<String> stepTypes(JsonObject flow) {
        List<String> types = new ArrayList<>();
        flow.getJsonArray("steps").forEach(s -> types.add(((JsonObject) s).getString("type")));
        return types;
    }

    /** The option names under {@code config} (and under every environment's overlay) whose value is a literal credential. */
    static List<String> literalSecrets(JsonObject endpoint) {
        List<String> literals = new ArrayList<>();
        collect("config", endpoint.getJsonObject("config", new JsonObject()), literals);
        JsonObject environments = endpoint.getJsonObject("environments", new JsonObject());
        for (String env : environments.fieldNames()) {
            collect("environments." + env + ".config", environments.getJsonObject(env).getJsonObject("config", new JsonObject()), literals);
        }
        return literals;
    }

    private static void collect(String where, JsonObject options, List<String> literals) {
        for (String name : options.fieldNames()) {
            Object value = options.getValue(name);
            if (value instanceof JsonObject nested) {
                collect(where + "." + name, nested, literals);
            } else if (SECRET_OPTIONS.contains(name) && !(value instanceof String s && REFERENCE.matcher(s).matches())) {
                literals.add(where + "." + name);
            }
        }
    }

    // ---- the flows ------------------------------------------------------------------------------------------------------

    @Test
    void theFlowsLoadAndTheWholePackageIsValid() throws IOException {
        Package pkg = demo();
        assertEquals(Set.of("invoice-sync", "invoice-async", "sftp-invoice", "order-jq", "order-partner", "greet"), Set.copyOf(pkg.flowIds()));
        assertEquals(Set.of("http-in", "http-in-async", "http-in-greet", "http-in-order", "order-partner-call", "order-partner-in", "sftp-inbox", "partner-domestic", "partner-foreign"), pkg.endpointIds());
        assertEquals(List.of(), pkg.problems(), "every document is valid against its schema and the package is consistent across files");
        for (String id : List.of("invoice-sync", "invoice-async", "sftp-invoice", "order-jq", "order-partner", "greet")) {
            assertTrue(Schemas.forKind("flow").validate(flow(id)).valid(), id + " is valid against the flow schema");
        }
    }

    @Test
    void invoiceAsyncIsInvoiceSyncAtLeastOnceOverItsOwnHttpDoor() throws IOException {
        JsonObject sync = flow("invoice-sync");
        JsonObject async = flow("invoice-async");
        assertEquals("http-in-async", async.getJsonObject("from").getString("endpoint"));
        assertEquals("http-in", sync.getJsonObject("from").getString("endpoint"), "the sync flow keeps its door");
        JsonObject delivery = async.getJsonObject("delivery");
        assertEquals("at-least-once", delivery.getString("mode"));
        assertEquals("postgres", delivery.getString("queue"));
        assertEquals("5s", delivery.getString("saveTimeout"));
        assertEquals(sync.getJsonArray("steps"), async.getJsonArray("steps"), "invoice-async runs invoice-sync's steps");
        assertEquals(sync.getJsonObject("retry"), async.getJsonObject("retry"), "and retries as the sync flow does");
        assertEquals(sync.getJsonObject("limits"), async.getJsonObject("limits"));
        assertEquals("invoiceId", async.getString("partitionBy"), "invoices of one id are delivered in order");
    }

    /** The router with branches: CZK invoices go to the domestic partner, every other one to the foreign, each way mapping and sending. */
    @Test
    void invoiceSyncEndsInARouterWithADomesticAndAForeignWay() throws IOException {
        JsonObject flow = flow("invoice-sync");
        assertEquals(List.of("xsd", "extractKey", "route"), stepTypes(flow), "validate, key, route; the key is read before the router");
        JsonObject router = flow.getJsonArray("steps").getJsonObject(2);
        assertFalse(router.containsKey("prop"), "a router with branches, not a route by prop");
        JsonArray routes = router.getJsonArray("routes");
        assertEquals(1, routes.size());
        JsonObject domestic = routes.getJsonObject(0);
        JsonObject foreign = router.getJsonObject("otherwise");
        assertEquals("Domestic", domestic.getString("name"));
        assertEquals("/Invoice/Currency = 'CZK'", domestic.getString("when"));
        assertEquals("Foreign", foreign.getString("name"));
        assertEquals(List.of("xslt", "to"), stepTypes(domestic));
        assertEquals(List.of("xslt", "to"), stepTypes(foreign));
        assertEquals("partner-domestic", domestic.getJsonArray("steps").getJsonObject(1).getString("endpoint"));
        assertEquals("partner-foreign", foreign.getJsonArray("steps").getJsonObject(1).getString("endpoint"));
        Set<String> names = new HashSet<>();
        for (JsonObject way : List.of(domestic, foreign)) {
            way.getJsonArray("steps").forEach(step -> assertTrue(names.add(((JsonObject) step).getString("name")), "distinct step names: " + step));
        }
    }

    /** The demo's keyed flows, none of which states anything about failures: an ordered flow always stops behind a failed message. */
    @Test
    void theKeyedDemoFlowsStateNoFailureBehaviour() throws IOException {
        List<String> keyed = new ArrayList<>();
        for (String id : demo().flowIds()) {
            JsonObject flow = flow(id);
            if (flow.getString("partitionBy") == null) continue;
            keyed.add(id);
            assertFalse(flow.containsKey("onFailure"), id + " has partitionBy " + flow.getString("partitionBy") + " and no onFailure");
        }
        assertEquals(List.of("invoice-async", "invoice-sync", "sftp-invoice"), keyed.stream().sorted().toList(), "the demo's keyed flows");
    }

    @Test
    void theAsyncHttpDoorIsServedAtItsAddressOnTheNodesHttpPort() throws IOException {
        JsonObject door = endpoint("http-in-async");
        assertEquals("http", door.getString("scheme"));
        assertEquals("in", door.getString("direction"));
        assertEquals(new JsonObject().put("address", "/invoice/async"), door.getJsonObject("config"),
                "only its address: the node's HTTP port has the host and the port, the http adapter the prefix /http");
        // one HTTP port for every door, routed by its path: no two doors at one address
        Map<String, String> addresses = new HashMap<>();
        for (Map.Entry<String, JsonObject> e : demo().endpoints().entrySet()) {
            JsonObject d = e.getValue();
            if (!"http".equals(d.getString("scheme")) || !"in".equals(d.getString("direction"))) continue;
            String clash = addresses.put(d.getJsonObject("config").getString("address"), e.getKey());
            assertEquals(null, clash, "http endpoints '" + clash + "' and '" + e.getKey() + "' are at one address");
        }
        assertEquals(Set.of("/in", "/invoice/async", "/order", "/greet"), addresses.keySet(), "the demo's four doors: " + addresses);
    }

    @Test
    void greetMapsThePersonThenKeysTheMessageByTheGreetedName() throws IOException {
        JsonObject flow = flow("greet");
        assertEquals(List.of("mapping", "extractKey"), stepTypes(flow), "map, key");
        JsonObject key = flow.getJsonArray("steps").getJsonObject(1);
        assertEquals("name", key.getString("key"));
        assertEquals("/Greeting/Name", key.getString("xpath"), "the name in the greeting the mapping made");
    }

    @Test
    void sftpInvoiceReadsTheSftpInboxAtLeastOnceAndSendsTheTransformedInvoiceToThePartner() throws IOException {
        JsonObject flow = flow("sftp-invoice");
        assertEquals(2, flow.getInteger("schemaVersion"), "it names systems' connections");
        assertEquals(new JsonObject().put("adapter", "sftp").put("connection", "billing/sftp")
                .put("settings", new JsonObject().put("dir", "/inbox").put("afterSuccess", "delete"))
                .put("schedule", new JsonObject().put("every", "10s")), flow.getJsonObject("from"),
                "the inbox the compose server creates (atmoz/sftp chroots demo to /home/demo, so the session sees /inbox), read every 10 s; "
                        + "the server is the connection's");
        assertEquals("at-least-once", flow.getJsonObject("delivery").getString("mode"));
        assertEquals("postgres", flow.getJsonObject("delivery").getString("queue"));
        assertEquals(List.of("xsd", "extractKey", "xslt", "to"), stepTypes(flow), "validate, key, map, send");
        JsonArray steps = flow.getJsonArray("steps");
        assertEquals("invoiceId", steps.getJsonObject(1).getString("key"));
        assertEquals("/Invoice/Id", steps.getJsonObject(1).getString("xpath"));
        JsonObject domestic = flow("invoice-sync").getJsonArray("steps").getJsonObject(2).getJsonArray("routes").getJsonObject(0);
        assertEquals(domestic.getJsonArray("steps").getJsonObject(0).getString("stylesheet"),
                steps.getJsonObject(2).getString("stylesheet"), "the same stylesheet as the http flows");
        assertEquals("http", steps.getJsonObject(3).getString("adapter"));
        assertEquals("acme/erp/rest", steps.getJsonObject(3).getString("connection"));
        assertEquals(new JsonObject().put("path", "/invoices"), steps.getJsonObject(3).getJsonObject("settings"));
        assertTrue(steps.getJsonObject(3).getBoolean("retryable", false), "the send is retried");
        assertTrue(flow.getJsonObject("limits").getLong("maxBodyBytes") > 0, "a finite body limit");
    }

    @Test
    void theSftpInboxPollsTheDirectoryTheComposeServerExposesAndKeepsItsSecretsAsReferences() throws IOException {
        JsonObject inbox = endpoint("sftp-inbox");
        assertEquals("sftp", inbox.getString("scheme"));
        assertEquals("in", inbox.getString("direction"));
        JsonObject config = inbox.getJsonObject("config");
        assertEquals("sftp", config.getString("host"), "the compose service's name");
        assertEquals(22, config.getInteger("port"));
        // atmoz/sftp: user demo is chrooted to /home/demo, the command 'demo:<password>:1001:100:inbox' creates /home/demo/inbox,
        // so the session sees /inbox (a relative 'inbox' resolves against the chroot root)
        assertTrue(Set.of("inbox", "/inbox").contains(config.getString("dir")), "dir is the inbox the server creates: " + config.getString("dir"));
        assertEquals("demo", config.getString("user"));
        assertEquals("secret://sftp-password", config.getString("password"));
        assertEquals("secret://sftp-host-key", config.getString("hostKey"));
        assertEquals("delete", config.getString("afterSuccess"));
        // the deploy sets maxBodyBytes on every in endpoint, from the flow's limits: `rail8 validate` refuses the option here
        assertFalse(config.containsKey("maxBodyBytes"), "an in endpoint does not set maxBodyBytes (the flow's limits do)");
    }

    // ---- no secret in the repo ----------------------------------------------------------------------------------------

    @Test
    void theCheckForLiteralSecretsSeesALiteralAndAcceptsAReference() {
        // the witness that the scan below is not vacuous
        JsonObject literal = Documents.yaml("""
                config: { user: demo, password: hunter2, hostKey: "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=" }
                environments:
                  prod: { config: { password: secret://sftp-password, nested: { token: abc } } }
                """);
        assertEquals(List.of("config.password", "config.hostKey", "environments.prod.config.nested.token"), literalSecrets(literal));
        assertEquals(List.of(), literalSecrets(Documents.yaml("config: { password: secret://sftp-password, hostKey: secret://sftp-host-key }")));
    }

    @Test
    void noEndpointOfTheDemoHoldsALiteralPasswordOrHostKey() throws IOException {
        Package pkg = demo();
        for (Map.Entry<String, JsonObject> e : pkg.endpoints().entrySet()) {
            assertEquals(List.of(), literalSecrets(e.getValue()), "endpoint '" + e.getKey() + "' holds a literal where only secret://<name> may stand");
        }
        JsonObject config = endpoint("sftp-inbox").getJsonObject("config");
        assertTrue(config.containsKey("password") && config.containsKey("hostKey"), "the scan has something to scan: the sftp endpoint names both");
        try (Stream<Path> files = Files.walk(DEMO)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String text = Files.readString(file, java.nio.charset.StandardCharsets.ISO_8859_1);
                assertFalse(text.contains("PRIVATE KEY"), DEMO.relativize(file) + " holds a private key");
                assertFalse(Pattern.compile("SHA256:[A-Za-z0-9+/]{43}").matcher(text).find(), DEMO.relativize(file) + " holds a host key fingerprint");
            }
        }
    }

    // ---- the tests of the two new flows ---------------------------------------------------------------------------------

    private static JsonObject testDoc(String name) throws IOException {
        Path file = DEMO.resolve("flows").resolve(name);
        assertTrue(Files.isRegularFile(file), file + " must exist");
        JsonObject doc = Documents.read(file);
        assertTrue(Schemas.forKind("test").validate(doc).valid(), name + " is valid against the test schema");
        return doc;
    }

    private static JsonObject caseWith(JsonObject doc, java.util.function.Predicate<JsonObject> p, String what) {
        for (Object c : doc.getJsonArray("cases")) {
            if (p.test((JsonObject) c)) return (JsonObject) c;
        }
        throw new AssertionError("no case " + what + " in " + doc.encode());
    }

    private static boolean partnerDown(JsonObject c) {
        JsonObject mocks = c.getJsonObject("mocks", new JsonObject());
        return Stream.of("partner-domestic", "acme/erp/rest").anyMatch(k -> mocks.getJsonObject(k, new JsonObject()).getInteger("fail", 0) == 503);
    }

    @Test
    void invoiceAsyncTestsHaveAHappyPathAnd503ThatEndsInTheDlqAfterTheRetries() throws IOException {
        JsonObject doc = testDoc("invoice-async.test.yaml");
        assertEquals("invoice-async", doc.getString("flow"));
        assertEquals(3, doc.getJsonArray("cases").size(), "a happy path for each branch of the router and a partner down");
        for (String[] branch : List.of(new String[] {"fixtures/sample-invoice.xml", "4711", "partner-domestic", "partner-foreign"},
                new String[] {"fixtures/foreign-invoice.xml", "4712", "partner-foreign", "partner-domestic"})) {
            JsonObject happy = caseWith(doc, c -> !partnerDown(c) && branch[0].equals(c.getString("send")), "sending " + branch[0]);
            JsonObject expect = happy.getJsonObject("expect");
            assertEquals(202, expect.getInteger("status"), "accepted after the durable save");
            assertEquals(branch[1], expect.getJsonObject("keys").getString("invoiceId"));
            assertEquals(1, expect.getJsonObject("sent").getJsonObject(branch[2]).getInteger("count"), branch[2] + " is sent it once");
            assertEquals(0, expect.getJsonObject("sent").getJsonObject(branch[3]).getInteger("count"), branch[3] + " is sent nothing");
            assertEquals(0, expect.getInteger("dlq", 0));
        }
        JsonObject down = caseWith(doc, DemoFlowsTest::partnerDown, "with the partner failing 503");
        assertEquals(1, down.getJsonObject("expect").getInteger("dlq"), "parked once");
        assertEquals(retriesPerPolicy("invoice-async"), down.getJsonObject("expect").getInteger("retries"),
                "retries per policy: retry.attempts step retries in each of the delivery.retries.count + 1 runs, plus the count reruns from the ingress (D-135)");
        assertEquals(202, down.getJsonObject("expect").getInteger("status"), "the sender had its 202 before the partner failed");
    }

    @Test
    void sftpInvoiceTestsFeedAFixtureFileAndExpectOneSendAnd503ToTheDlq() throws IOException {
        JsonObject doc = testDoc("sftp-invoice.test.yaml");
        assertEquals("sftp-invoice", doc.getString("flow"));
        assertEquals(2, doc.getJsonArray("cases").size(), "a file and a partner down");
        // fed by the sftp mock: files under fixtures/, no send, no status (an sftp door has no answer)
        assertEquals(2, doc.getInteger("schemaVersion"), "keyed by connection, as its flow names them");
        String files = doc.getJsonObject("mocks").getJsonObject("billing/sftp").getString("files");
        assertTrue(files != null && files.startsWith("fixtures/"), "an SFTP fixture file under fixtures/: " + files);
        java.nio.file.PathMatcher glob = DEMO.getFileSystem().getPathMatcher("glob:" + files);
        try (Stream<Path> all = Files.walk(DEMO.resolve("fixtures"))) {
            assertTrue(all.filter(Files::isRegularFile).anyMatch(f -> glob.matches(DEMO.relativize(f))), "the fixture glob " + files + " matches a file");
        }
        JsonObject happy = caseWith(doc, c -> !partnerDown(c), "with the partner up");
        assertFalse(happy.containsKey("send"), "the file is fed by the mock, not sent");
        JsonObject sent = happy.getJsonObject("expect").getJsonObject("sent").getJsonObject("acme/erp/rest");
        assertEquals(1, sent.getInteger("count"), "sent once");
        assertEquals(new JsonObject().put("path", "/invoices"), sent.getJsonObject("settings"), "at the path the flow's step sets");
        assertEquals("/PartnerInvoice/@number", sent.getString("xpath"), "the transformed body, not the file");
        assertEquals("4711", sent.getString("equals"));
        JsonObject down = caseWith(doc, DemoFlowsTest::partnerDown, "with the partner failing 503");
        assertEquals(1, down.getJsonObject("expect").getInteger("dlq"), "parked once");
        assertEquals(retriesPerPolicy("sftp-invoice"), down.getJsonObject("expect").getInteger("retries"),
                "retries per policy: retry.attempts step retries in each of the delivery.retries.count + 1 runs, plus the count reruns from the ingress (D-135)");
    }

    /**
     * What a partner-down case of at-least-once flow {@code id} counts as retries under D-135: each run (the first and the
     * {@code delivery.retries.count} scheduled reruns from the ingress) retries the step {@code retry.attempts} times, and each
     * rerun counts once. The demo's policy (attempts 3, count 1): 3 + 3 + 1 = 7, the worked example of the test documents.
     */
    private static int retriesPerPolicy(String id) throws IOException {
        JsonObject flow = flow(id);
        int attempts = flow.getJsonObject("retry").getInteger("attempts");
        JsonObject reruns = flow.getJsonObject("delivery").getJsonObject("retries");
        assertTrue(reruns != null && reruns.getInteger("count") != null, id + " names its delivery.retries count: " + flow.getJsonObject("delivery"));
        int count = reruns.getInteger("count");
        return attempts * (count + 1) + count;
    }
}
