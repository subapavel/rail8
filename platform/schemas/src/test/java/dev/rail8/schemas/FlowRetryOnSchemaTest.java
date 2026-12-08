package dev.rail8.schemas;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A send step's {@code retryOn}, as the flow schema takes it: a list of at most 16 entries, each a condition's name {@code on}
 * and, for one that takes codes, the {@code codes} as codes and ranges joined by commas; nothing else. Whether the step's
 * adapter offers each condition, and whether the codes are within its bounds, is checked when the flow loads. A mock of a test
 * fails on a condition with {@code {on, code}}.
 */
class FlowRetryOnSchemaTest {

    static Schemas.Report v2(String retryOn) {
        return ConnectionsSchemaTest.step("{ type: to, id: a00001, adapter: http, connection: acme/erp/rest, retryOn: " + retryOn + " }");
    }

    static Schemas.Report v1(String retryOn) {
        return FlowProcessesSchemaTest.flowWith("[{ type: to, id: a00001, name: out, endpoint: partner, retryOn: " + retryOn + " }]", "{}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[ { on: connection } ]", "[ { on: connection }, { on: timeout }, { on: status, codes: '429,500-599' } ]",
            "[ { on: status, codes: '0' } ]", "[ { on: refused-by-partner2, codes: '999999999' } ]"})
    void aListOfConditionsIsTaken(String retryOn) {
        Schemas.Report two = v2(retryOn);
        assertTrue(two.valid(), retryOn + ": " + two);
        Schemas.Report one = v1(retryOn);
        assertTrue(one.valid(), retryOn + ": " + one);
    }

    @ParameterizedTest
    @ValueSource(strings = {"connection", "{ on: connection }", "[ connection ]", "[ { codes: '500' } ]", "[ { on: Status } ]",
            "[ { on: 5xx } ]", "[ { on: status, codes: 500 } ]", "[ { on: status, codes: '5xx' } ]", "[ { on: status, codes: '500,' } ]",
            "[ { on: status, codes: '1234567890' } ]", "[ { on: status, when: always } ]",
            "[ {on: a}, {on: b}, {on: c}, {on: d}, {on: e}, {on: f}, {on: g}, {on: h}, {on: i}, {on: j}, {on: k}, {on: l}, {on: m}, {on: n}, {on: o}, {on: p}, {on: q} ]"})
    void anythingElseIsRefused(String retryOn) {
        assertFalse(v2(retryOn).valid(), retryOn);
        assertFalse(v1(retryOn).valid(), retryOn);
    }

    @Test
    void aNameOverThirtyTwoCharactersIsRefused() {
        assertTrue(v2("[ { on: " + "a".repeat(32) + " } ]").valid());
        assertFalse(v2("[ { on: " + "a".repeat(33) + " } ]").valid());
    }

    static Schemas.Report test(String fail) {
        return Schemas.TEST.validate(Documents.yaml("""
                schemaVersion: 2
                kind: test
                flow: invoices
                mocks:
                  acme/erp/rest: { fail: %s }
                cases:
                  - name: down
                    send: fixtures/in.xml
                    expect: { dlq: 1 }
                """.formatted(fail)));
    }

    @Test
    void aMockFailsOnAConditionWithItsCode() {
        for (String fail : new String[] {"{ on: status, code: 404 }", "{ on: connection }", "503", "timeout"}) {
            Schemas.Report r = test(fail);
            assertTrue(r.valid(), fail + ": " + r);
        }
        for (String fail : new String[] {"{ code: 404 }", "{ on: status, code: '404' }", "{ on: status, code: -1 }", "{ on: Status }",
                "{ on: status, when: always }"}) {
            assertFalse(test(fail).valid(), fail);
        }
    }
}
