package dev.rail8.cli;

import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.RetryCondition;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.components.mock.Behaviour;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.SendRun;
import dev.rail8.testkit.TestScopes;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The stand-in of an adapter in {@code rail8 test}: the adapter's description without its connection form, and a partner per
 * key that answers as the case's behaviour says, echoing where none is given, each send recorded once it has time left.
 */
class AdapterMockTest {

    static final Field<String> URL = Field.text("url", "Address", "Where it sends.").out().required();
    static final Field<String> DIR = Field.text("dir", "Folder", "Where it reads.").in().required();
    static final Field<String> PATTERN = Field.text("pattern", "Pattern", "Which files it reads.").in().required();
    static final Field<String> MODE = Field.text("mode", "Mode", "How it sends.").out().required();

    /** An adapter that reads files in rounds and sends requests that are answered, its target and folder in the connection form. */
    static final Description REAL = Description.of("files", Adapter.API)
            .forms(new Forms(Settings.of(URL, DIR), Settings.of(PATTERN, MODE),
                    Map.of(Direction.IN, Forms.Reach.CONNECTION, Direction.OUT, Forms.Reach.CONNECTION)))
            .receive(ReceiveSide.of(Mode.ROUNDS, Exchange.ONE_WAY).place(DIR, PATTERN))
            .send(SendSide.of(Exchange.REQUEST_REPLY).target(URL).retryOn(RetryCondition.of("connection", "Connection failed").byDefault(),
                    RetryCondition.coded("status", "Status code", 100, 599).byDefault("500-599")))
            .title("Files")
            .phrase("too-old", "the file {file} is too old")
            .build();

    /** The same adapter, its sends taken one way. */
    static final Description ONE_WAY = Description.of("oneway", Adapter.API)
            .forms(new Forms(Settings.of(URL), Settings.of(MODE), Map.of(Direction.OUT, Forms.Reach.CONNECTION)))
            .send(SendSide.of(Exchange.ONE_WAY).target(URL))
            .build();

    static final Deadline MINUTE = () -> Duration.ofMinutes(1);

    static Vertx vertx;

    @BeforeAll static void startVertx() { vertx = Vertx.vertx(); }

    @AfterAll static void closeVertx() { vertx.close().await(); }

    final FakeRuntime rt = FakeRuntime.create();

    @TempDir Path dir;

    private AdapterMock standIn(Description real) {
        return new AdapterMock(real, new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE));
    }

    private SendRun to(AdapterMock mock, String key) {
        return new TestScopes(rt, vertx).send(mock, mock.describe(), key, Map.of());
    }

    private Future<Envelope> send(SendRun run, String body, Deadline deadline) {
        return run.send(rt.ingress("orders/send", new Headers(Map.of("x-order", "7")), Buffer.buffer(body)), "partner", Map.of(), 1024, deadline);
    }

    private String body(Envelope e) {
        return rt.blobs().read(e.body().key()).await().toString();
    }

    private static Behaviour behaviour(Optional<Path> reply, Duration delay, Optional<Behaviour.Failure> fail, int after, int every) {
        return new Behaviour(reply, delay, fail, after, every);
    }

    @Test
    void theStandInDescribesNoConnectionNoTargetAndOnlyThePlacesOfTheFlowForm() {
        Description described = AdapterMock.described(REAL);

        assertEquals(Settings.NONE, described.forms().connection(), "no connection values, no secrets");
        assertEquals(REAL.forms().flow(), described.forms().flow(), "the flow form as the adapter's");
        assertEquals(REAL.forms().reach(), described.forms().reach(), "and its reach");
        assertTrue(described.send().orElseThrow().targetUrl().isEmpty(), "no target: it lived in the connection form");
        assertEquals(Exchange.REQUEST_REPLY, described.send().orElseThrow().exchange(), "the sends exchange as the adapter's");
        assertEquals(List.of(PATTERN), described.receive().orElseThrow().placeFields(), "only the places of the flow form");
        assertEquals(Mode.ROUNDS, described.receive().orElseThrow().mode(), "the receive mode as the adapter's");
        assertEquals(REAL.title(), described.title(), "the title as the adapter's");
        assertEquals(REAL.phrases(), described.phrases(), "the phrases as the adapter's");
        assertEquals(REAL.send().orElseThrow().retryConditions(), described.send().orElseThrow().retryConditions(), "the retry conditions as the adapter's");
        assertTrue(standIn(REAL).rounds(), "a stand-in of an adapter in rounds receives in rounds");
    }

    @Test
    void aPartnerNoBehaviourNamesEchoesTheRequestAsTheReplyWhereSendsAreAnswered() {
        AdapterMock mock = standIn(REAL);

        Envelope reply = send(to(mock, "partner"), "<Order/>", MINUTE).await();

        assertEquals("<Order/>", body(reply), "the request's body is the reply");
        assertEquals("7", reply.headers().get("x-order"), "with the request's headers");
        assertEquals(1, mock.sentTo("partner").size(), "the send is recorded");
        assertEquals("<Order/>", body(mock.sentTo("partner").getFirst()), "as it was sent");
        assertEquals(mock.sentTo("partner"), mock.sent(), "and among every send");
    }

    @Test
    void aPartnerNoBehaviourNamesTakesTheMessageOneWayWhereSendsAreNotAnswered() {
        AdapterMock mock = standIn(ONE_WAY);

        Envelope sent = send(to(mock, "partner"), "<Order/>", MINUTE).await();

        assertEquals("<Order/>", body(sent), "taken one way: the message as it was sent");
    }

    @Test
    void aBoundReplyAnswersWithTheFixtureAndTheContentTypeOfItsExtension() throws IOException {
        AdapterMock mock = standIn(REAL);
        Path ack = Files.writeString(dir.resolve("ack.xml"), "<Ack/>");
        mock.bind("partner", behaviour(Optional.of(ack), Duration.ZERO, Optional.empty(), 1, 1));

        Envelope reply = send(to(mock, "partner"), "<Order/>", MINUTE).await();

        assertEquals("<Ack/>", body(reply));
        assertEquals("application/xml", reply.headers().get(Envelope.H_CONTENT_TYPE));
    }

    @Test
    void aBoundReplyFailsTheSendWhereSendsAreTakenOneWay() throws IOException {
        AdapterMock mock = standIn(ONE_WAY);
        mock.bind("partner", behaviour(Optional.of(Files.writeString(dir.resolve("ack.xml"), "<Ack/>")), Duration.ZERO, Optional.empty(), 1, 1));

        Future<Envelope> sent = send(to(mock, "partner"), "<Order/>", MINUTE);
        sent.otherwiseEmpty().await();

        assertTrue(sent.failed(), "the adapter could not reply: " + sent.result());
    }

    @Test
    void aBoundFailureFailsTheSendsItNamesRetryableForA5xxAndFinalForA4xx() {
        AdapterMock mock = standIn(REAL);
        mock.bind("partner", behaviour(Optional.empty(), Duration.ZERO, Optional.of(new Behaviour.Status(503)), 2, 1));
        mock.bind("other", behaviour(Optional.empty(), Duration.ZERO, Optional.of(new Behaviour.Status(400)), 1, 1));
        SendRun partner = to(mock, "partner");

        assertEquals("<first/>", body(send(partner, "<first/>", MINUTE).await()), "the first send, before the failures start, is echoed");
        Future<Envelope> second = send(partner, "<second/>", MINUTE);
        second.otherwiseEmpty().await();
        NackException failed = assertInstanceOf(NackException.class, second.cause());
        assertEquals("mock partner answered 503", failed.reason());
        assertTrue(failed.retryable(), "a 5xx is retried");

        Future<Envelope> refused = send(to(mock, "other"), "<Order/>", MINUTE);
        refused.otherwiseEmpty().await();
        assertFalse(assertInstanceOf(NackException.class, refused.cause()).retryable(), "a 4xx is final");
    }

    /** A bound failure on a retry condition fails the send retryably, carrying the condition with its code. */
    @Test
    void aBoundFailureOnARetryConditionCarriesTheCondition() {
        AdapterMock mock = standIn(REAL);
        mock.bind("partner", behaviour(Optional.empty(), Duration.ZERO, Optional.of(new Behaviour.Condition("status", OptionalLong.of(404))), 1, 1));
        Future<Envelope> failed = send(to(mock, "partner"), "<Order/>", MINUTE);
        failed.otherwiseEmpty().await();
        NackException nack = assertInstanceOf(NackException.class, failed.cause());
        assertTrue(nack.retryable(), "the step's retryOn decides, not the Nack");
        RetryCondition.Met met = assertInstanceOf(RetryCondition.Met.class, nack.getCause());
        assertEquals("status", met.condition());
        assertEquals(OptionalLong.of(404), met.code());
    }

    @Test
    void aBoundDelayAnswersOnceTheCasesTimerHasRunIt() {
        AdapterMock mock = standIn(REAL);
        mock.bind("partner", behaviour(Optional.empty(), Duration.ofSeconds(2), Optional.empty(), 1, 1));

        Future<Envelope> reply = send(to(mock, "partner"), "<Order/>", MINUTE);

        assertEquals(Duration.ofSeconds(2), rt.timer().nextDelay(), "the answer waits on the case's timer");
        assertFalse(reply.isComplete(), "and not before");
        rt.clock().advance(Duration.ofSeconds(2));
        assertEquals("<Order/>", body(reply.await()));
    }

    /** A send whose deadline runs out once the node handed it over, before the stand-in took it. */
    @Test
    void aSendWithNoTimeLeftIsNotRecorded() {
        AdapterMock mock = standIn(REAL);
        AtomicInteger asked = new AtomicInteger();
        Deadline runsOut = () -> asked.getAndIncrement() == 0 ? Duration.ofMinutes(1) : Duration.ZERO;

        send(to(mock, "partner"), "<Order/>", runsOut).otherwiseEmpty().await();

        assertEquals(List.of(), mock.sent(), "a send that never reached the partner is no send");
    }
}
