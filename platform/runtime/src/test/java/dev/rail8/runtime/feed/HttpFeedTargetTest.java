package dev.rail8.runtime.feed;

import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The HTTP target against a local server that answers every select with a 200 and the body a case sets, as ClickHouse
 * answers in TabSeparated, and every other statement with an empty 200: an answer that is not the numbers asked for fails
 * with a {@link TargetFailure} naming the select and what came back, its length, its start, its query id and its format.
 */
class HttpFeedTargetTest {

    static Vertx vertx;
    static HttpServer server;
    /** What the server answers to a select. */
    static volatile String selectAnswer;

    HttpFeedTarget target;

    @BeforeAll
    static void start() {
        vertx = Vertx.vertx();
        server = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(sql -> {
            req.response().putHeader("X-ClickHouse-Query-Id", "q-1");
            if (sql.toString().startsWith("select")) {
                req.response().putHeader("X-ClickHouse-Format", "TabSeparated").end(selectAnswer);
            } else {
                req.response().end();
            }
        })).listen(0, "127.0.0.1").await();
    }

    @AfterAll
    static void stop() {
        vertx.close().await();
    }

    @BeforeEach
    void connect() {
        URI url = URI.create("http://127.0.0.1:" + server.actualPort() + "/feed");
        target = new HttpFeedTarget(vertx, new FeedConfig(url, "rail8", "pw", Optional.empty(), FeedOptions.DEFAULTS), 1,
                new FakeTimer(FakeClock.at(Instant.EPOCH)));
    }

    @AfterEach
    void close() {
        target.close();
    }

    @Test
    void theNumbersAnsweredAreRead() {
        selectAnswer = "42\n";
        assertEquals(42L, target.maxTx("message_rows").await());
        assertEquals(42, target.schemaVersion().await());
        selectAnswer = "0\t0\n";
        target.apply(List.of("alter table message_rows delete where tx > 6")).await();   // nothing runs, nothing matches: done
    }

    @Test
    void anEmptyAnswerToTheMaxTransactionFailsNamingTheTableAndTheAnswer() {
        selectAnswer = "";

        TargetFailure empty = assertThrows(TargetFailure.class, () -> target.maxTx("message_rows").await());

        assertEquals("ClickHouse's answer to select max(tx) from message_rows format TabSeparated is not 1 number:"
                + " status 200, 0 bytes \"\", query id q-1, format TabSeparated", empty.getMessage());
    }

    @Test
    void anAnswerToTheSchemaVersionThatIsNotANumberFailsNamingTheTableAndTheAnswer() {
        selectAnswer = "not a number\n";

        TargetFailure text = assertThrows(TargetFailure.class, () -> target.schemaVersion().await());

        assertEquals("ClickHouse's answer to select max(version) from schema_version FORMAT TabSeparated is not 1 number:"
                + " status 200, 13 bytes \"not a number\\n\", query id q-1, format TabSeparated", text.getMessage());
    }

    @Test
    void aMutationsCheckAnsweredWithOneCountFailsNamingTheCheck() {
        selectAnswer = "0\n";

        TargetFailure one = assertThrows(TargetFailure.class,
                () -> target.apply(List.of("alter table message_rows delete where tx > 6")).await());

        assertTrue(one.getMessage().startsWith("ClickHouse's answer to select (select count() from system.mutations where"), one.getMessage());
        assertTrue(one.getMessage().endsWith("is not 2 numbers: status 200, 2 bytes \"0\\n\", query id q-1, format TabSeparated"), one.getMessage());
    }

    @Test
    void aLongAnswerIsToldByItsLengthAndItsStart() {
        selectAnswer = "x".repeat(5_000);

        TargetFailure longOne = assertThrows(TargetFailure.class, () -> target.maxTx("message_rows").await());

        assertTrue(longOne.getMessage().contains("5000 bytes \"" + "x".repeat(HttpFeedTarget.ANSWER_START) + "…\""), longOne.getMessage());
        assertFalse(longOne.getMessage().contains("x".repeat(HttpFeedTarget.ANSWER_START + 1)), "only the answer's start is kept");
    }
}
