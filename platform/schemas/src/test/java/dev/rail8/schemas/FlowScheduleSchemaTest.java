package dev.rail8.schemas;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The sender's {@code schedule} in a flow of schemaVersion 2: exactly one of its two forms, {@code every} or {@code at} with
 * {@code zone}. Whether the adapter takes one, the duration's range and the zone's name are checked at deploy.
 */
class FlowScheduleSchemaTest {

    static Schemas.Report flowWith(String schedule) {
        return Schemas.FLOW.validate(Documents.yaml("""
                schemaVersion: 2
                kind: flow
                title: Orders
                id: orders
                version: 1.0.0
                from: { adapter: sftp, connection: billing/sftp, schedule: %s }
                delivery: { mode: at-least-once }
                limits: { maxBodyBytes: 1024 }
                steps:
                  - { type: to, id: a00001, name: out, adapter: partner, connection: acme/erp/rest }
                """.formatted(schedule)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{ every: 30s }",
            "{ every: 1500ms }",
            "{ at: ['06:00', '18:30'], zone: Europe/Prague }",
            "{ at: ['23:59'], days: [mon, fri], zone: UTC }",
    })
    void aScheduleOfEitherFormIsTaken(String schedule) {
        Schemas.Report r = flowWith(schedule);
        assertTrue(r.valid(), schedule + ": " + r);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{ every: PT30S }",
            "{ every: 30s, zone: UTC }",
            "{ every: 30s, at: ['06:00'], zone: UTC }",
            "{ at: ['06:00'] }",
            "{ at: [], zone: UTC }",
            "{ at: ['6:00'], zone: UTC }",
            "{ at: ['24:00'], zone: UTC }",
            "{ at: ['06:00', '06:00'], zone: UTC }",
            "{ at: ['06:00'], days: [monday], zone: UTC }",
            "{ at: ['06:00'], days: [], zone: UTC }",
            "{ at: ['06:00'], zone: UTC, when: now }",
            "30s",
    })
    void aScheduleOfNeitherFormIsRefusedAtItsPath(String schedule) {
        Schemas.Report r = flowWith(schedule);
        assertFalse(r.valid(), schedule + " must be invalid");
        assertTrue(r.problems().stream().anyMatch(p -> p.path().startsWith("/from/schedule")), schedule + ": a problem under /from/schedule, got " + r);
    }

    @Test
    void aSenderWithoutAScheduleIsStillTaken() {
        Schemas.Report r = Schemas.FLOW.validate(Documents.yaml("""
                schemaVersion: 2
                kind: flow
                title: Orders
                id: orders
                version: 1.0.0
                from: { adapter: http, settings: { address: /orders } }
                delivery: { mode: sync }
                limits: { maxBodyBytes: 1024 }
                steps:
                  - { type: to, id: a00002, name: out, adapter: partner, connection: acme/erp/rest }
                """));
        assertTrue(r.valid(), r.toString());
    }
}
