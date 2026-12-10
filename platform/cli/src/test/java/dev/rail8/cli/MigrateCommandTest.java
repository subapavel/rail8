package dev.rail8.cli;

import dev.rail8.cli.CliRuns.Ran;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import static dev.rail8.cli.CliRuns.FIXTURES;
import static dev.rail8.cli.CliRuns.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code rail8 migrate <dir> --config <dir> [--systems <file>]} on the demo package as it was before it had systems
 * ({@code packages/before-systems}). The flows it can move are rewritten in place at {@code schemaVersion: 2}, each comment and
 * every other line kept, and so are their tests; a flow whose send step chooses its receiver by a prop stays as it is. The
 * package then holds no file of {@code kind: system}, its endpoint files are untouched, and it validates and passes its tests.
 * Outside the package, a folder of the configuration's import files for the base values and one for each environment an
 * override names, each a system and a connection per endpoint a flow sends through or polls, each with a name for people, its
 * instance name left to enter. A map of systems names a system's key and name. A problem writes nothing. A step of any flow
 * of the package that has no id gets a new one, unique in its file; an id it has is kept. A flow it keeps that is called through
 * {@code direct} by a flow it moves, or that calls one it moves, is named with the other flow and what to do, on a
 * {@code warning: } line.
 */
class MigrateCommandTest {

    static final Path BEFORE = FIXTURES.resolve("before-systems");

    @TempDir Path work;

    Path pkg() throws IOException {
        return CliRuns.copy(BEFORE, work.resolve("demo"));
    }

    static Map<String, Object> yaml(Path file) throws IOException {
        return new Yaml().load(Files.readString(file));
    }

    /** Every regular file under {@code dir}, by its path from {@code dir}, with its text. */
    static Map<String, String> files(Path dir) throws IOException {
        Map<String, String> all = new TreeMap<>();
        if (!Files.exists(dir)) return all;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) all.put(dir.relativize(p).toString().replace('\\', '/'), Files.readString(p));
        }
        return all;
    }

    @Test
    void theDemoBeforeSystemsMovesItsFlowsAndWritesNoSystemFile() throws IOException {
        Path pkg = pkg();
        Path config = work.resolve("config");
        Map<String, String> endpointsBefore = files(pkg.resolve("endpoints"));

        Ran ran = run("migrate", pkg.toString(), "--config", config.toString());

        assertEquals(0, ran.exit(), ran.toString());
        for (String text : files(pkg).values()) {
            assertFalse(text.lines().anyMatch(l -> l.matches("kind:\\s*system\\s*")), "no file of kind system in the package: " + text);
        }
        assertEquals(endpointsBefore, files(pkg.resolve("endpoints")), "the endpoint files are kept as they were");

        Map<String, Object> sftp = yaml(pkg.resolve("flows/sftp-invoice.yaml"));
        assertEquals(2, sftp.get("schemaVersion"));
        assertEquals(Map.of("adapter", "sftp", "connection", "sftp-inbox/sftp", "settings", Map.of("dir", "/inbox", "afterSuccess", "delete"),
                "schedule", Map.of("every", "10s")), sftp.get("from"));
        Map<?, ?> send = (Map<?, ?>) ((List<?>) sftp.get("steps")).getLast();
        assertEquals(Map.of("type", "to", "id", "a00004", "name", "partner", "retryable", true, "adapter", "http", "connection", "partner-domestic/http",
                "maxReplyBytes", 1048576), send);
        assertTrue(Files.readString(pkg.resolve("flows/sftp-invoice.yaml")).startsWith("# A file dropped in the SFTP inbox"), "comments kept");

        Map<String, Object> jq = yaml(pkg.resolve("flows/order-jq.yaml"));
        assertEquals(Map.of("adapter", "http", "settings", Map.of("address", "/order")), jq.get("from"));
        assertEquals(Map.of("type", "to", "id", "a00002", "name", "partner", "adapter", "direct", "settings", Map.of("address", "/orders/partner")),
                ((List<?>) jq.get("steps")).getLast());
        assertEquals(Map.of("adapter", "direct", "settings", Map.of("address", "/orders/partner")), yaml(pkg.resolve("flows/order-partner.yaml")).get("from"));
        assertEquals(2, yaml(pkg.resolve("greeting/greet.yaml")).get("schemaVersion"));

        Map<String, Object> sftpTest = yaml(pkg.resolve("flows/sftp-invoice.test.yaml"));
        assertEquals(2, sftpTest.get("schemaVersion"));
        assertEquals(List.of("sftp-inbox/sftp", "partner-domestic/http"), List.copyOf(((Map<?, ?>) sftpTest.get("mocks")).keySet()));
        Map<?, ?> partnerDown = (Map<?, ?>) ((List<?>) sftpTest.get("cases")).getLast();
        assertEquals(Map.of("partner-domestic/http", Map.of("fail", 503)), partnerDown.get("mocks"));

        for (String flow : List.of("invoice-sync", "invoice-async")) {
            assertEquals(Files.readString(BEFORE.resolve("flows/" + flow + ".yaml")), Files.readString(pkg.resolve("flows/" + flow + ".yaml")),
                    "a flow whose receiver is chosen by a prop stays as it was");
            assertEquals(Files.readString(BEFORE.resolve("flows/" + flow + ".test.yaml")), Files.readString(pkg.resolve("flows/" + flow + ".test.yaml")));
            assertTrue(ran.out().contains("flows/" + flow + ".yaml"), "the output names the flow it kept: " + ran);
        }

        assertFalse(ran.out().contains("warning: "), "no flow it keeps is called through direct: " + ran);

        assertEquals(List.of("connection/partner-domestic/http.yaml", "connection/partner-foreign/http.yaml", "connection/sftp-inbox/sftp.yaml",
                "system/partner-domestic.yaml", "system/partner-foreign.yaml", "system/sftp-inbox.yaml"), List.copyOf(files(config.resolve("base")).keySet()));
        assertEquals(files(config.resolve("base")).keySet(), files(config.resolve("prod")).keySet(), "each environment's folder is complete");
        assertEquals(List.of("base", "prod"), Stream.of(config.toFile().list()).sorted().toList());

        Map<String, Object> system = yaml(config.resolve("base/system/partner-domestic.yaml"));
        assertEquals(Map.of("schemaVersion", 2, "kind", "environment.system", "key", "partner-domestic", "name", "partner-domestic"), system,
                "the instance name is left to enter");
        assertTrue(Files.readString(config.resolve("base/system/partner-domestic.yaml")).contains("instanceName"), "a line says to enter it");
        assertEquals(Map.of("schemaVersion", 2, "kind", "environment.connection", "key", "partner-domestic/http", "name", "partner-domestic",
                "adapter", "http", "values", Map.of("url", "http://localhost:8090/echo")), yaml(config.resolve("base/connection/partner-domestic/http.yaml")));
        assertEquals(Map.of("url", "https://partner.example/invoices"), yaml(config.resolve("prod/connection/partner-domestic/http.yaml")).get("values"),
                "the base values with the environment's override");
        assertEquals(Map.of("url", "http://localhost:8090/echo-foreign"), yaml(config.resolve("prod/connection/partner-foreign/http.yaml")).get("values"));
        assertEquals(Map.of("host", "sftp", "port", 22, "user", "demo", "password", "secret://sftp-password", "hostKey", "secret://sftp-host-key"),
                yaml(config.resolve("base/connection/sftp-inbox/sftp.yaml")).get("values"), "secrets stay references");

        Ran validated = run("validate", pkg.toString());
        assertEquals(0, validated.exit(), validated.toString());
        Ran tested = run("test", pkg.toString());
        assertEquals(0, tested.exit(), tested.toString());
        assertFalse(tested.out().contains("FAIL"), tested.toString());
    }

    /**
     * A copy of the package {@code calls} whose flow {@code check}, fed by {@code direct} at {@code /check} and called by
     * {@code order}, chooses its receiver by a prop, so that migrate keeps it; its test counts the route's row.
     */
    Path callsWithAKeptCallee() throws IOException {
        Path pkg = CliRuns.copy(FIXTURES.resolve("calls"), work.resolve("calls"));
        Path check = pkg.resolve("flows/check.yaml");
        Files.writeString(check, Files.readString(check).replace("  - { type: to, id: a00001, name: partner, endpoint: partner }\n", """
                  - { type: route, id: a00002, prop: PARTNER, routes: [{ when: "/Order/Id", set: main }] }
                  - { type: to, id: a00001, name: partner, byProp: PARTNER, endpoints: { main: partner } }
                """));
        Path test = pkg.resolve("flows/check.test.yaml");
        Files.writeString(test, Files.readString(test).replace("steps: 2", "steps: 3"));
        return pkg;
    }

    @Test
    void aKeptFlowCalledThroughDirectByAMovedFlowIsNamedWithItsCaller() throws IOException {
        Path pkg = callsWithAKeptCallee();
        Path check = pkg.resolve("flows/check.yaml");

        Ran ran = run("migrate", pkg.toString(), "--config", work.resolve("config").toString());

        assertEquals(0, ran.exit(), ran.toString());
        assertEquals(1, yaml(check).get("schemaVersion"), "check is kept");
        assertEquals(2, yaml(pkg.resolve("flows/order.yaml")).get("schemaVersion"), "order, which calls check and archive, moves");
        assertEquals(2, yaml(pkg.resolve("flows/archive.yaml")).get("schemaVersion"), "archive moves");
        assertEquals(List.of("warning: flows/order.yaml, now at schemaVersion 2, calls flows/check.yaml through direct at /check, and flows/check.yaml"
                        + " stays at schemaVersion 1: rail8 test fails until both are at schemaVersion 2. Move flows/check.yaml by hand: make its send"
                        + " that chooses the receiver by a prop a router with one branch per receiver, each branch with its own send."),
                ran.out().lines().filter(l -> l.startsWith("warning: ")).toList(), "one line for the pair, none for archive, which moved: " + ran);
        Ran tested = run("test", pkg.toString());
        assertEquals(1, tested.exit(), "what the warning says: " + tested);
    }

    @Test
    void theMoveTheWarningNamesLetsThePackagePassItsTests() throws IOException {
        Path pkg = callsWithAKeptCallee();
        assertEquals(0, run("migrate", pkg.toString(), "--config", work.resolve("config").toString()).exit());

        Files.writeString(pkg.resolve("flows/check.yaml"), """
                schemaVersion: 2
                kind: flow
                title: Check
                id: check
                version: 0.1.0
                from: { adapter: direct, settings: { address: /check } }
                delivery: { mode: sync }
                recording: { level: all, payload: keep }
                limits: { maxBodyBytes: 1048576 }
                steps:
                  - type: route
                    id: a00002
                    routes:
                      - id: w00001
                        when: "/Order/Id"
                        steps: [{ type: to, id: a00001, name: partner, adapter: http, connection: partner/http, maxReplyBytes: 1048576 }]
                """);
        Path test = pkg.resolve("flows/check.test.yaml");
        Files.writeString(test, Files.readString(test).replace("schemaVersion: 1", "schemaVersion: 2").replace("partner:", "partner/http:"));

        Ran tested = run("test", pkg.toString());
        assertEquals(0, tested.exit(), "check moved by hand, a route with one way per receiver: " + tested);
        assertFalse(tested.out().contains("FAIL"), tested.toString());
    }

    /**
     * A copy of the package {@code calls} whose flow {@code order}, which calls {@code check} and {@code archive} through
     * {@code direct}, chooses the receiver of its send to {@code archive} by a prop, so that migrate keeps it; its test counts the
     * route's row.
     */
    Path callsWithAKeptCaller() throws IOException {
        Path pkg = CliRuns.copy(FIXTURES.resolve("calls"), work.resolve("calls"));
        Path order = pkg.resolve("flows/order.yaml");
        Files.writeString(order, Files.readString(order).replace("  - { type: to, id: a00003, name: archive, endpoint: call-archive }\n", """
                  - { type: route, id: a00004, prop: ARCHIVE, routes: [{ when: "/Ack", set: main }] }
                  - { type: to, id: a00003, name: archive, byProp: ARCHIVE, endpoints: { main: call-archive } }
                """));
        Path test = pkg.resolve("flows/order.test.yaml");
        Files.writeString(test, Files.readString(test).replace("steps: 4", "steps: 5"));
        return pkg;
    }

    @Test
    void aKeptFlowThatCallsAMovedFlowThroughDirectIsNamedWithWhatItCalls() throws IOException {
        Path pkg = callsWithAKeptCaller();

        Ran ran = run("migrate", pkg.toString(), "--config", work.resolve("config").toString());

        assertEquals(0, ran.exit(), ran.toString());
        assertEquals(1, yaml(pkg.resolve("flows/order.yaml")).get("schemaVersion"), "order is kept");
        assertEquals(2, yaml(pkg.resolve("flows/check.yaml")).get("schemaVersion"), "check, which order calls, moves");
        assertEquals(2, yaml(pkg.resolve("flows/archive.yaml")).get("schemaVersion"), "archive, which order calls by a prop, moves");
        assertEquals(List.of(
                        "warning: flows/order.yaml, which stays at schemaVersion 1, calls flows/check.yaml through direct at /check, and flows/check.yaml"
                                + " is now at schemaVersion 2: rail8 test fails until both are at schemaVersion 2. Move flows/order.yaml by hand: make its send"
                                + " that chooses the receiver by a prop a router with one branch per receiver, each branch with its own send.",
                        "warning: flows/order.yaml, which stays at schemaVersion 1, calls flows/archive.yaml through direct at /archive, and flows/archive.yaml"
                                + " is now at schemaVersion 2: rail8 test fails until both are at schemaVersion 2. Move flows/order.yaml by hand: make its send"
                                + " that chooses the receiver by a prop a router with one branch per receiver, each branch with its own send."),
                ran.out().lines().filter(l -> l.startsWith("warning: ")).toList(), "one line for each flow order calls, by a prop or not: " + ran);
        Ran tested = run("test", pkg.toString());
        assertEquals(1, tested.exit(), "what the warning says: " + tested);
        assertFalse(tested.out().contains("deploy refused"), "every case deploys; order's test mocks the sends of check and archive by their endpoints: " + tested);
    }

    @Test
    void theMoveTheWarningNamesForAKeptCallerLetsThePackagePassItsTests() throws IOException {
        Path pkg = callsWithAKeptCaller();
        assertEquals(0, run("migrate", pkg.toString(), "--config", work.resolve("config").toString()).exit());

        Files.writeString(pkg.resolve("flows/order.yaml"), """
                schemaVersion: 2
                kind: flow
                title: Order
                id: order
                version: 0.1.0
                from: { adapter: http, settings: { address: /order } }
                delivery: { mode: sync }
                recording: { level: all, payload: keep }
                limits: { maxBodyBytes: 1048576 }
                steps:
                  - { type: extractKey, id: a00001, name: orderId, key: orderId, xpath: /Order/Id }
                  - { type: to, id: a00002, name: check, adapter: direct, settings: { address: /check } }
                  - type: route
                    id: a00004
                    routes:
                      - id: w00001
                        when: "/Ack"
                        steps: [{ type: to, id: a00003, name: archive, adapter: direct, settings: { address: /archive } }]
                """);
        Path test = pkg.resolve("flows/order.test.yaml");
        Files.writeString(test, Files.readString(test).replace("schemaVersion: 1", "schemaVersion: 2").replace("call-check:", "direct:/check:")
                .replace("call-archive:", "direct:/archive:").replace(" partner:", " partner/http:").replace(" archive:", " archive/http:"));

        Ran tested = run("test", pkg.toString());
        assertEquals(0, tested.exit(), "order moved by hand, a route with one way per receiver: " + tested);
        assertFalse(tested.out().contains("FAIL"), tested.toString());
    }

    @Test
    void aStepWithoutAnIdGetsANewOneAndAStepWithOneKeepsIt() throws IOException {
        Path pkg = pkg();
        Path flow = pkg.resolve("flows/sftp-invoice.yaml");
        Files.writeString(flow, Files.readString(flow).replace("    id: a00002\n", "").replace("    id: a00004\n", ""));

        Ran ran = run("migrate", pkg.toString(), "--config", work.resolve("config").toString());

        assertEquals(0, ran.exit(), ran.toString());
        List<?> steps = (List<?>) yaml(flow).get("steps");
        List<Object> ids = steps.stream().<Object>map(s -> ((Map<?, ?>) s).get("id")).toList();
        assertEquals("a00001", ids.get(0));
        assertEquals("a00003", ids.get(2));
        assertTrue(ids.stream().allMatch(id -> id instanceof String text && text.matches("[a-z][a-z0-9]{5}")), "every step has an id: " + ids);
        assertEquals(4, Set.copyOf(ids).size(), "each id once: " + ids);
        assertEquals(List.of("type", "id", "key", "xpath"), List.copyOf(((Map<?, ?>) steps.get(1)).keySet()), "the id follows the type");
        assertEquals(0, run("validate", pkg.toString()).exit());
    }

    @Test
    void aFlowItKeepsAtSchemaVersion1GetsAnIdForEachStepWithoutOne() throws IOException {
        Path pkg = pkg();
        Path flow = pkg.resolve("flows/invoice-sync.yaml");
        String before = Files.readString(flow);
        Files.writeString(flow, before.replace("    id: a00002\n", ""));

        Ran ran = run("migrate", pkg.toString(), "--config", work.resolve("config").toString());

        assertEquals(0, ran.exit(), ran.toString());
        assertEquals(1, yaml(flow).get("schemaVersion"), "kept at schemaVersion 1");
        Object given = ((Map<?, ?>) ((List<?>) yaml(flow).get("steps")).get(1)).get("id");
        assertTrue(given instanceof String id && id.matches("[a-z][a-z0-9]{5}") && !before.contains("id: " + id + "\n"), "a new id: " + given);
        assertEquals(before, Files.readString(flow).replace("    id: " + given + "\n", "    id: a00002\n"), "every other line kept");
        assertTrue(ran.out().contains("written flows/invoice-sync.yaml: an id for each step"), ran.toString());
        assertEquals(0, run("validate", pkg.toString()).exit());
    }

    @Test
    void aNewIdIsDrawnAgainWhileTheFileHasIt() {
        String text = "steps:\n  - type: xsd\n    id: aaaaab\n  - type: to\n";
        Iterator<Integer> draws = List.of(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 2).iterator();

        assertEquals("steps:\n  - type: xsd\n    id: aaaaab\n  - type: to\n    id: aaaaac\n", Migrate.withIds(text, bound -> draws.next()));
    }

    @Test
    void aMapOfSystemsNamesASystemsKeyAndName() throws IOException {
        Path pkg = pkg();
        Path config = work.resolve("config");
        Path map = Files.writeString(work.resolve("systems.yaml"), "partner-domestic: { key: acme/erp, name: ACME ERP }\n");

        Ran ran = run("migrate", pkg.toString(), "--config", config.toString(), "--systems", map.toString());

        assertEquals(0, ran.exit(), ran.toString());
        assertEquals("acme/erp/http", ((Map<?, ?>) ((List<?>) yaml(pkg.resolve("flows/order-partner.yaml")).get("steps")).getLast()).get("connection"));
        assertEquals(Map.of("schemaVersion", 2, "kind", "environment.system", "key", "acme/erp", "name", "ACME ERP"), yaml(config.resolve("base/system/acme/erp.yaml")));
        assertEquals("partner-domestic", yaml(config.resolve("base/connection/acme/erp/http.yaml")).get("name"), "a connection is named after its endpoint");
        assertEquals(List.of("acme/erp/http"), List.copyOf(((Map<?, ?>) yaml(pkg.resolve("flows/order-partner.test.yaml")).get("mocks")).keySet()));
    }

    @Test
    void aProblemWritesNothing() throws IOException {
        Path pkg = pkg();
        Path config = work.resolve("config");
        Path map = Files.writeString(work.resolve("systems.yaml"), "partner-domestic: { key: Not/A/System/Key }\n");
        Map<String, String> before = files(pkg);

        Ran ran = run("migrate", pkg.toString(), "--config", config.toString(), "--systems", map.toString());

        assertEquals(1, ran.exit(), ran.toString());
        assertTrue(ran.out().lines().anyMatch(l -> l.startsWith("problem: ") && l.contains("partner-domestic")), ran.toString());
        assertEquals(before, files(pkg), "the package is as it was");
        assertFalse(Files.exists(config), "no folder of import files");
    }

    @Test
    void aConfigFolderThatHoldsFilesIsAUsageError() throws IOException {
        Path pkg = pkg();
        Path config = Files.createDirectories(work.resolve("config"));
        Files.writeString(config.resolve("kept.yaml"), "x: 1\n");

        Ran ran = run("migrate", pkg.toString(), "--config", config.toString());

        assertEquals(2, ran.exit(), ran.toString());
        assertEquals(List.of("kept.yaml"), List.copyOf(files(config).keySet()));
    }

    @Test
    void aConfigFolderInsideThePackageIsAUsageError() throws IOException {
        Path pkg = pkg();
        Map<String, String> before = files(pkg);

        Ran ran = run("migrate", pkg.toString(), "--config", pkg.resolve("config").toString());

        assertEquals(2, ran.exit(), ran.toString());
        assertEquals(before, files(pkg), "the package is as it was");
    }

    @Test
    void aMappedNameTheImportRefusesIsAProblem() throws IOException {
        Path pkg = pkg();
        Path config = work.resolve("config");
        Path map = Files.writeString(work.resolve("systems.yaml"), "partner-domestic: { name: " + "x".repeat(101) + " }\n");

        Ran ran = run("migrate", pkg.toString(), "--config", config.toString(), "--systems", map.toString());

        assertEquals(1, ran.exit(), ran.toString());
        assertTrue(ran.out().lines().anyMatch(l -> l.startsWith("problem: ") && l.contains("partner-domestic") && l.contains("100 characters")), ran.toString());
        assertFalse(Files.exists(config), "no folder of import files");
    }
}
