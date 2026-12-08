package dev.rail8.runtime.feed;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What every {@link FeedTarget} does, the real one over HTTP against ClickHouse and the tests' in memory alike: each case starts
 * from a target with schema V1 applied and nothing inserted.
 */
abstract class FeedTargetContract {

    /** A target of the case's own, with schema V1 applied. */
    abstract FeedTarget target();

    /** A target of the same ClickHouse whose password is wrong. */
    abstract FeedTarget withWrongPassword();

    /** The rows {@code table} holds, copies included. */
    abstract List<JsonObject> rows(String table);

    /** How many mutations of {@code table} were submitted. */
    abstract long mutations(String table);

    static final String ARRIVED = Instant.now().toString();

    /** For each transaction id one arrival row of {@code message_rows}, of message {@code m<tx>}, as JSONEachRow. */
    static Buffer lines(long... txs) {
        StringBuilder b = new StringBuilder();
        for (long tx : txs) {
            b.append(new JsonObject().put("id", "m" + tx).put("step", 0).put("attempt", 1).put("arrived_at", ARRIVED).put("flow", "f")
                    .put("step_name", "ingress").put("outcome", "ok").put("error", "").put("started_at", ARRIVED).put("wall_ns", 0).put("cpu_ns", 0)
                    .put("headers", "{}").put("props", "{}").put("keys", new JsonObject()).put("log", "").put("body_hash", "00")
                    .put("hash_algorithm", "sha256-64").put("body_key", "").put("body_size", 0).put("versions", "{}").put("tx", tx).encode()).append('\n');
        }
        return Buffer.buffer(b.toString());
    }

    List<Long> txs(String table) {
        return rows(table).stream().map(r -> r.getLong("tx")).sorted().toList();
    }

    @Test
    void aTokenSeenBeforeStoresNothingAgain() {
        FeedTarget t = target();
        t.insert("message_rows", "history:o:e:0:2", lines(1, 2)).await();
        t.insert("message_rows", "history:o:e:0:2", lines(1, 2)).await();
        assertEquals(List.of(1L, 2L), txs("message_rows"));
    }

    @Test
    void theLargestTxIsZeroForAnEmptyTableAndTheLargestOtherwise() {
        FeedTarget t = target();
        assertEquals(0L, t.maxTx("message_rows").await());
        t.insert("message_rows", "a", lines(5, 9, 7)).await();
        assertEquals(9L, t.maxTx("message_rows").await());
    }

    @Test
    void aDeleteRemovesExactlyTheRowsAboveAndIsSubmittedOnlyWhileRowsMatch() {
        FeedTarget t = target();
        t.insert("message_rows", "a", lines(1, 2, 3, 4)).await();
        t.apply(List.of("alter table message_rows delete where tx > 2")).await();
        assertEquals(List.of(1L, 2L), txs("message_rows"), "done when the call completes");
        assertEquals(1, mutations("message_rows"));
        t.apply(List.of("alter table message_rows delete where tx > 2", "alter table message_rows delete where tx > 7")).await();
        assertEquals(1, mutations("message_rows"), "nothing matches: nothing is submitted");
    }

    @Test
    void anUpdateSetsEveryTxToZero() {
        FeedTarget t = target();
        t.insert("message_rows", "a", lines(3, 8)).await();
        t.apply(List.of("alter table message_rows update tx = 0 where tx > 0")).await();
        assertEquals(List.of(0L, 0L), txs("message_rows"));
        assertEquals(0L, t.maxTx("message_rows").await());
    }

    @Test
    void theSchemaVersionIsWhatWasRecorded() {
        FeedTarget t = target();
        assertEquals(0, t.schemaVersion().await());
        t.apply(List.of("insert into schema_version values (1, now())")).await();
        assertEquals(1, t.schemaVersion().await());
    }

    @Test
    void aLineThatIsNotJsonIsRefusedAndNothingIsStored() {
        FeedTarget t = target();
        Buffer body = lines(1).appendString("not json\n");
        TargetFailure refused = assertThrows(TargetFailure.class, () -> t.insert("message_rows", "a", body).await());
        assertTrue(refused.refused(), refused.getMessage());
        assertTrue(refused.getMessage().contains("(at row 2)"), "ClickHouse names the row: " + refused.getMessage());
        assertEquals(List.of(), rows("message_rows"));
    }

    @Test
    void aMissingTableAndAWrongPasswordAreFailuresNotRefusals() {
        TargetFailure missing = assertThrows(TargetFailure.class, () -> target().insert("no_such_table", "a", lines(1)).await());
        assertFalse(missing.refused(), missing.getMessage());
        TargetFailure password = assertThrows(TargetFailure.class, () -> withWrongPassword().insert("message_rows", "a", lines(1)).await());
        assertFalse(password.refused(), password.getMessage());
    }
}
