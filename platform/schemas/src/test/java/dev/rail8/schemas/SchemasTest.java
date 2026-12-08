package dev.rail8.schemas;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Set;

import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The four published schemas (flow, package, endpoint, test): shape, version stamp, and the validator's verdicts. */
class SchemasTest {

    @ParameterizedTest
    @EnumSource(Schemas.class)
    void everySchemaIsDraft202012CarriesAnIdAndRequiresItsSchemaVersions(Schemas schema) {
        JsonObject json = schema.json();
        assertEquals("https://json-schema.org/draft/2020-12/schema", json.getString("$schema"));
        assertEquals("urn:rail8:schema:" + schema.kind() + ":1", json.getString("$id"));
        assertTrue(json.getJsonArray("required").contains("schemaVersion"), "schemaVersion is required");
        assertTrue(json.getJsonArray("required").contains("kind"), "kind is required");
        JsonObject version = json.getJsonObject("properties").getJsonObject("schemaVersion");
        if (schema == Schemas.FLOW || schema == Schemas.TEST || schema == Schemas.ENVIRONMENT_CONNECTION || schema == Schemas.ENVIRONMENT_SYSTEM) {
            assertEquals(List.of(1, 2), version.getJsonArray("enum").getList());
        } else {
            assertEquals(1, version.getInteger("const"));
        }
        assertEquals(schema.kind(), json.getJsonObject("properties").getJsonObject("kind").getString("const"));
        assertEquals(false, json.getBoolean("additionalProperties"), "unknown top-level keys are mistakes, not extensions");
        assertTrue(json.getString("title").toLowerCase().contains("draft"), "stamped draft — review at hand-over");
    }

    @Test
    void forKindResolvesTheFourKindsAndRejectsOthers() {
        assertEquals(Schemas.FLOW, Schemas.forKind("flow"));
        assertEquals(Schemas.PACKAGE, Schemas.forKind("package"));
        assertEquals(Schemas.ENDPOINT, Schemas.forKind("endpoint"));
        assertEquals(Schemas.TEST, Schemas.forKind("test"));
        assertThrows(IllegalArgumentException.class, () -> Schemas.forKind("partner"));
        assertThrows(IllegalArgumentException.class, () -> Schemas.forKind("system"), "a system is set in the environment, never in a package file");
    }

    @Test
    void aMinimalValidFlowPassesAndTheReportSaysSo() {
        Schemas.Report r = Schemas.FLOW.validate(Documents.yaml("""
                schemaVersion: 1
                kind: flow
                title: Ping
                id: ping
                version: 1.0.0
                from: { endpoint: http-in }
                delivery: { mode: sync }
                limits: { maxBodyBytes: 1024 }
                steps:
                  - { type: to, id: a00001, name: out, endpoint: echo }
                """));
        assertTrue(r.valid(), r.toString());
        assertTrue(r.problems().isEmpty());
    }

    /**
     * A title counts characters, not UTF-16 units: 100 characters outside the BMP pass in a flow and in a package.yaml, and 101
     * are refused at {@code /title}.
     */
    @Test
    void aTitleHoldsAHundredCharactersCountedAsCodePoints() {
        String hundred = "\uD83D\uDCE6".repeat(100);
        String flow = """
                schemaVersion: 2
                kind: flow
                title: "%s"
                id: ping
                version: 1.0.0
                from: { adapter: http, settings: { address: /in } }
                delivery: { mode: sync }
                limits: { maxBodyBytes: 1024 }
                steps:
                  - { type: to, id: a00002, name: out, adapter: http, connection: eshop/rest }
                """;
        String pkg = "schemaVersion: 1\nkind: package\ntitle: \"%s\"\nname: p\nversion: 1.0.0\n";

        assertTrue(Schemas.FLOW.validate(Documents.yaml(flow.formatted(hundred))).valid());
        assertTrue(Schemas.PACKAGE.validate(Documents.yaml(pkg.formatted(hundred))).valid());
        assertEquals(Set.of("/title"), Schemas.FLOW.validate(Documents.yaml(flow.formatted(hundred + "x"))).problems().stream().map(Schemas.Problem::path).collect(toSet()));
        assertEquals(Set.of("/title"), Schemas.PACKAGE.validate(Documents.yaml(pkg.formatted(hundred + "x"))).problems().stream().map(Schemas.Problem::path).collect(toSet()));
    }

    /**
     * A keyed flow states nothing about failures: it always stops behind a message that failed for good. A flow that still sets
     * {@code onFailure}, to any value, is refused at the key's own path.
     */
    @Test
    void aFlowThatSetsOnFailureIsRefusedAtTheKey() {
        String flow = """
                schemaVersion: 1
                kind: flow
                title: Orders
                id: orders
                version: 1.0.0
                from: { endpoint: http-in }
                delivery: { mode: at-least-once }
                limits: { maxBodyBytes: 1024 }
                partitionBy: orderId
                %s
                steps:
                  - { type: extractKey, id: a00003, name: key, language: header, key: orderId, xpath: x-order }
                  - { type: to, id: a00004, name: out, endpoint: echo }
                """;
        Schemas.Report keyed = Schemas.FLOW.validate(Documents.yaml(flow.formatted("")));
        assertTrue(keyed.valid(), "a keyed flow without onFailure: " + keyed);
        for (String value : List.of("park", "block", "stop")) {
            Schemas.Report r = Schemas.FLOW.validate(Documents.yaml(flow.formatted("onFailure: " + value)));
            assertFalse(r.valid(), value + ": onFailure is gone");
            assertTrue(r.problems().stream().anyMatch(p -> p.path().equals("/onFailure")), value + ": refused at /onFailure: " + r);
        }
    }

    /** D-100: {@code delivery.timeout}, the time each run of a message has, is an optional duration in every delivery mode. */
    @Test
    void aFlowMayGiveItsMessagesADeliveryTimeout() {
        for (String mode : List.of("sync", "at-least-once", "at-most-once")) {
            Schemas.Report r = Schemas.FLOW.validate(Documents.yaml("""
                    schemaVersion: 1
                    kind: flow
                    title: Ping
                    id: ping
                    version: 1.0.0
                    from: { endpoint: http-in }
                    delivery: { mode: %s, timeout: 30s }
                    limits: { maxBodyBytes: 1024 }
                    steps:
                      - { type: to, id: a00005, name: out, endpoint: echo }
                    """.formatted(mode)));
            assertTrue(r.valid(), mode + ": " + r);
        }
    }

    @Test
    void aFlowMayTurnRecordingOffWithTheWordTheDocumentUses() {
        Schemas.Report r = Schemas.FLOW.validate(Documents.yaml("""
                schemaVersion: 1
                kind: flow
                title: Ping
                id: ping
                version: 1.0.0
                from: { endpoint: http-in }
                delivery: { mode: at-most-once }
                recording: { level: off, payload: metadata-only }
                limits: { maxBodyBytes: 1024 }
                steps:
                  - { type: to, id: a00006, name: out, endpoint: echo }
                """));
        assertTrue(r.valid(), r.toString());
    }

    @Test
    void aFlowWithoutALimitIsRefusedWithThePathOfTheMissingKey() {
        Schemas.Report r = Schemas.FLOW.validate(Documents.yaml("""
                schemaVersion: 1
                kind: flow
                title: Ping
                id: ping
                version: 1.0.0
                from: { endpoint: http-in }
                delivery: { mode: sync }
                steps:
                  - { type: to, id: a00007, name: out, endpoint: echo }
                """));
        assertFalse(r.valid());
        assertTrue(r.problems().stream().anyMatch(p -> p.path().equals("") && p.message().contains("limits")), r.toString());
    }

    @Test
    void aWrongSchemaVersionIsRefusedAtItsOwnPath() {
        Schemas.Report r = Schemas.PACKAGE.validate(new JsonObject().put("schemaVersion", 2).put("kind", "package").put("name", "x").put("version", "1.0.0"));
        assertFalse(r.valid());
        assertTrue(r.problems().stream().anyMatch(p -> p.path().equals("/schemaVersion")), r.toString());
    }

    @Test
    void problemsCarryTheInstancePathDeepInsideTheDocument() {
        Schemas.Report r = Schemas.FLOW.validate(Documents.yaml("""
                schemaVersion: 1
                kind: flow
                title: Ping
                id: ping
                version: 1.0.0
                from: { endpoint: http-in }
                delivery: { mode: sync }
                limits: { maxBodyBytes: 1024 }
                steps:
                  - { type: to, id: a00008, name: out, endpoint: echo }
                  - { type: xslt, id: a00009, name: map }
                """));
        assertFalse(r.valid());
        assertTrue(r.problems().stream().anyMatch(p -> p.path().startsWith("/steps/1")), r.toString());
    }

    /**
     * P1-09d1a (D-059): a component's {@code configSchema()} is a JSON Schema string without {@code $schema} or {@code $id} (the
     * http component's shape); {@code check} validates an endpoint's config against it and reports like {@link Schemas#validate}.
     */
    @Test
    void checkValidatesAgainstAComponentSchemaString() {
        String component = """
                {"type":"object","required":["url"],"properties":{"url":{"type":"string"},
                 "port":{"type":"integer","minimum":0,"maximum":65535},"maxBodyBytes":{"type":"integer","minimum":1}}}""";

        Schemas.Report ok = Schemas.check(component, new JsonObject().put("url", "http://localhost:8090/echo").put("maxBodyBytes", 1_048_576));
        assertTrue(ok.valid(), "a config none of the four file schemas would accept is valid against the component's: " + ok);
        assertEquals(List.of(), ok.problems());

        Schemas.Report tooSmall = Schemas.check(component, new JsonObject().put("url", "http://localhost:8090/echo").put("maxBodyBytes", 0));
        assertFalse(tooSmall.valid());
        assertTrue(tooSmall.problems().stream().anyMatch(p -> p.path().equals("/maxBodyBytes")), "the problem's pointer: " + tooSmall);

        Schemas.Report wrongType = Schemas.check(component, new JsonObject().put("url", "http://localhost:8090/echo").put("port", "eighty"));
        assertFalse(wrongType.valid());
        assertTrue(wrongType.problems().stream().anyMatch(p -> p.path().equals("/port")), "the problem's pointer: " + wrongType);

        Schemas.Report missing = Schemas.check(component, new JsonObject().put("maxBodyBytes", 5));
        assertFalse(missing.valid());
        assertTrue(missing.problems().stream().anyMatch(p -> p.path().equals("") && p.message().contains("url")), "the missing key at the root: " + missing);

        assertTrue(Schemas.check("{\"type\":\"object\"}", new JsonObject().put("maxBodyBytes", 5)).valid(),
                "each call validates against the schema it is given, not one it saw before");
    }
}
