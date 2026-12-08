package dev.rail8.schemas;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shapes that name systems' connections: a flow of {@code schemaVersion: 2} with its sender and its send
 * steps, and a test of {@code schemaVersion: 2} keyed by connection key.
 */
class ConnectionsSchemaTest {

    static final String V2 = """
            schemaVersion: 2
            kind: flow
            title: Invoices
            id: invoices
            version: 1.0.0
            from: %s
            delivery: { mode: sync }
            limits: { maxBodyBytes: 1024 }
            steps: [ %s ]
            """;

    static Schemas.Report flow(String from, String step) {
        return Schemas.FLOW.validate(Documents.yaml(V2.formatted(from, step)));
    }

    static Schemas.Report step(String step) {
        return flow("{ adapter: http, settings: { address: /in } }", step);
    }

    @Test
    void aSendStepNamesItsConnectionByKey() {
        assertTrue(step("{ type: to, id: a00024, name: partner, adapter: http, connection: acme/erp/rest, settings: { path: /invoices } }").valid());
        assertTrue(step("{ type: to, id: a00001, adapter: http, connection: eshop/rest, maxReplyBytes: 10 }").valid());
    }

    @Test
    void aSendStepOfAnInternalAdapterNamesNoConnection() {
        assertTrue(step("{ type: to, id: a00025, adapter: direct, settings: { address: /orders/partner } }").valid());
    }

    @Test
    void anAgreementIsReservedAndRefused() {
        assertFalse(step("{ type: to, id: a00002, adapter: http, agreement: x }").valid());
        assertFalse(step("{ type: to, id: a00003, adapter: http, connection: acme/erp/rest, agreement: x }").valid());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{ type: to, id: a00004, adapter: http, connection: acme/erp/rest, endpoint: partner }",
            "{ type: to, id: a00026, adapter: http, byProp: PARTNER, endpoints: { a: partner } }",
            "{ type: to, id: a00005, endpoint: partner }",
            "{ type: to, id: a00006, adapter: http, connection: acme/erp/rest, url: http://x }",
            "{ type: to, id: a00007, connection: acme/erp/rest }",
            "{ type: to, id: a00008, adapter: http, connection: acme }",
            "{ type: to, id: a00009, adapter: http, connection: rail8/erp/rest }",
            "{ type: to, id: a00010, adapter: http, connection: by-agreement/rest }",
            "{ type: to, id: a00011, adapter: http, connection: a/b/c/d }",
            "{ type: to, id: a00027, adapter: http, connection: acme/erp/rest, settings: { path: [ a ] } }",
            "{ type: to, id: a00012, adapter: http, connection: acme/erp/rest, maxReplyBytes: 0 }"
    })
    void aSendStepOfSchemaVersionTwoRefusesWhatItDoesNotTake(String step) {
        assertFalse(step(step).valid(), step);
    }

    @Test
    void theOtherStepTypesDoNotChange() {
        assertTrue(step("{ type: xslt, id: a00013, stylesheet: a.xsl }").valid());
        assertFalse(step("{ type: xslt, id: a00014 }").valid());
    }

    @Test
    void aSenderNamesItsAdapterAndAPollingSenderItsConnection() {
        assertTrue(flow("{ adapter: http, settings: { address: /in } }", "{ type: xslt, id: a00015, stylesheet: a.xsl }").valid());
        assertTrue(flow("{ adapter: sftp, connection: billing/sftp, settings: { dir: /inbox, afterSuccess: delete } }", "{ type: xslt, id: a00016, stylesheet: a.xsl }").valid());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{ endpoint: in }",
            "{ adapter: http, endpoint: in }",
            "{ adapter: http, senders: [ eshop ] }",
            "{ adapter: http, address: /in }",
            "{ settings: { address: /in } }"
    })
    void aSenderOfSchemaVersionTwoRefusesWhatItDoesNotTake(String from) {
        assertFalse(flow(from, "{ type: xslt, id: a00017, stylesheet: a.xsl }").valid(), from);
    }

    @Test
    void aFlowOfSchemaVersionOneKeepsNamingEndpoints() {
        String v1 = V2.replace("schemaVersion: 2", "schemaVersion: 1");
        assertTrue(Schemas.FLOW.validate(Documents.yaml(v1.formatted("{ endpoint: in }", "{ type: to, id: a00018, endpoint: partner }"))).valid());
        assertFalse(Schemas.FLOW.validate(Documents.yaml(v1.formatted("{ adapter: http }", "{ type: to, id: a00019, endpoint: partner }"))).valid());
        assertFalse(Schemas.FLOW.validate(Documents.yaml(v1.formatted("{ endpoint: in }", "{ type: to, id: a00020, adapter: http, connection: acme/erp/rest }"))).valid());
    }

    @Test
    void aProcessOfAFlowOfSchemaVersionTwoSendsAsItsStepsDo() {
        String flow = V2.formatted("{ adapter: http }", "{ type: process, id: a00021, process: send }") + "processes:\n  send: { steps: [ %s ] }\n";
        assertTrue(Schemas.FLOW.validate(Documents.yaml(flow.formatted("{ type: to, id: a00022, adapter: http, connection: acme/erp/rest }"))).valid());
        assertFalse(Schemas.FLOW.validate(Documents.yaml(flow.formatted("{ type: to, id: a00023, endpoint: partner }"))).valid());
    }

    @Test
    void aTestOfSchemaVersionTwoKeysItsMocksByConnectionAndChecksTheSettings() {
        assertTrue(Schemas.TEST.validate(Documents.yaml("""
                schemaVersion: 2
                kind: test
                flow: sftp-invoice
                mocks:
                  billing/sftp: { files: fixtures/inbox/*.xml }
                  acme/erp/rest: { reply: fixtures/partner-ack.xml, delay: 20ms }
                  direct:/orders/partner: { reply: fixtures/partner-ack.xml }
                cases:
                  - name: invoice file
                    expect:
                      sent:
                        acme/erp/rest: { count: 1, settings: { path: /invoices }, xpath: /PartnerInvoice/@number, equals: "4711" }
                """)).valid());
        assertFalse(Schemas.TEST.validate(Documents.yaml("""
                schemaVersion: 2
                kind: test
                flow: f
                cases: [ { name: c, expect: { sent: { acme/erp/rest: { settings: { path: [ x ] } } } } } ]
                """)).valid());
    }
}
