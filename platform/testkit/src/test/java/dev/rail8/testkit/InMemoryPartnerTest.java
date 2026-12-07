package dev.rail8.testkit;

import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/** A partner of the in-memory adapter told how to answer each message it takes: a reply, none, or a failure, now or later. */
class InMemoryPartnerTest {

    static Vertx vertx;

    @BeforeAll static void startVertx() { vertx = Vertx.vertx(); }

    @AfterAll static void closeVertx() { vertx.close().await(); }

    /** A deadline that never runs out within a case. */
    static final Deadline MINUTE = () -> Duration.ofMinutes(1);

    final FakeRuntime rt = FakeRuntime.create();
    final InMemoryAdapter adapter = new InMemoryAdapter();
    final InMemoryPartner partner = adapter.partner("billing");
    final SendRun run = new TestScopes(rt, vertx).send(adapter, adapter.describe(), "billing", Map.of(InMemoryAdapter.PARTNER.name(), "billing"));

    private Future<Envelope> send(String body) {
        Envelope e = rt.ingress("orders/send", Headers.empty(), Buffer.buffer(body));
        return run.send(e, "send", Map.of(), 1024, MINUTE);
    }

    private String body(Envelope e) {
        return rt.blobs().read(e.body().key()).await().toString();
    }

    @Test
    void eachMessageIsAnsweredAsTheAnswerSaysWithTheReplysHeadersAndBody() {
        List<String> seen = new CopyOnWriteArrayList<>();
        partner.answerWith(m -> {
            seen.add(m.body().toString());
            return Future.succeededFuture(Optional.of(new InMemoryPartner.Reply(new Headers(Map.of("Content-Type", "application/xml")),
                    Buffer.buffer("<ack of='" + m.body() + "'/>"))));
        });

        Envelope reply = send("order-1").await();

        assertEquals("<ack of='order-1'/>", body(reply), "the answer's body is the reply");
        assertEquals("application/xml", reply.headers().get("Content-Type"), "with the answer's headers");
        assertEquals(List.of("order-1"), seen, "the answer is given each message as the partner took it");
        assertEquals(1, partner.received().size(), "and the partner records it");
    }

    @Test
    void anAnswerOfNoReplyTakesTheMessageOneWay() {
        partner.answerWith(m -> Future.succeededFuture(Optional.empty()));

        Envelope sent = send("order-1").await();

        assertEquals("order-1", body(sent), "taken one way: the message as it was sent");
    }

    @Test
    void aFailedAnswerFailsTheSendWithItsCause() {
        partner.answerWith(m -> Future.failedFuture(new NackException("the partner refuses", false)));

        Future<Envelope> sent = send("order-1");
        sent.otherwiseEmpty().await();

        NackException refused = assertInstanceOf(NackException.class, sent.cause());
        assertEquals("the partner refuses", refused.reason());
        assertFalse(refused.retryable(), "a final refusal stays final");
    }

    @Test
    void anAnswerGivenLaterEndsTheSendThenAndAReplyGivenAfterwardReplacesIt() {
        Promise<Optional<InMemoryPartner.Reply>> later = Promise.promise();
        partner.answerWith(m -> later.future());

        Future<Envelope> sent = send("order-1");
        assertFalse(sent.isComplete(), "the send waits for the answer");
        later.complete(Optional.of(new InMemoryPartner.Reply(Headers.empty(), Buffer.buffer("late"))));
        assertEquals("late", body(sent.await()));

        partner.replyWith(Buffer.buffer("fixed"));
        assertEquals("fixed", body(send("order-2").await()), "replyWith replaces the answer");
        assertEquals(2, partner.received().size());
    }
}
