package dev.rail8.components.direct;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.BlobNotFoundException;
import dev.rail8.api.Body;
import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.Fault;
import dev.rail8.api.Headers;
import dev.rail8.api.Key;
import dev.rail8.api.NackException;
import dev.rail8.api.Part;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import dev.rail8.api.text.Ref;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.SendRun;
import dev.rail8.testkit.TestScopes;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A call from one flow to another through the direct adapter: what the callee's flow receives, what the caller gets back
 * for each answer, the order of the refusals, the claim of an address and its release at a stop. The adapter runs over the
 * testkit's scopes.
 */
@Timeout(30)
class DirectAdapterTest {

    private static final Key<String> STAGE = new Key<>("stage");
    private static final Key<Object> DEPTH = new Key<>("rail8.depth");

    static Vertx vertx;

    private final FakeRuntime rt = FakeRuntime.create();
    private final TestScopes scopes = new TestScopes(rt, vertx);
    private final DirectAdapter direct = new DirectAdapter();
    /** The one send part every flow sends through: no connection. */
    private final SendRun part = scopes.send(direct, DirectAdapter.DESCRIPTION, DirectAdapter.TYPE, Map.of());
    /** Sends to {@code /orders} through {@link #part}. */
    private final Sender call = e -> send(e, "/orders");
    private final List<ReceiveRun> running = new ArrayList<>();

    @BeforeAll
    static void start() { vertx = Vertx.vertx(); }

    @AfterAll
    static void stop() { vertx.close().await(); }

    @AfterEach
    void stopAll() {
        for (ReceiveRun r : running) r.stop().await();
        part.close().await();
    }

    /** One send: what a send to {@code address} yields. */
    interface Sender {
        Future<Envelope> send(Envelope e);
    }

    /** A send of {@code e} by the step {@code send} to {@code address} (none: null), 30 seconds left on the case's clock. */
    private Future<Envelope> send(Envelope e, String address) {
        return send(part, e, address == null ? Map.of() : Map.of("address", address), within(Duration.ofSeconds(30)));
    }

    private static Future<Envelope> send(SendRun through, Envelope e, Map<String, Object> settings, Deadline deadline) {
        return through.send(e, "send", settings, 1024, deadline);
    }

    /** The time left until {@code time} from now on the case's clock, re-read at each call. */
    private Deadline within(Duration time) {
        Instant until = rt.clock().instant().plus(time);
        return () -> Duration.between(rt.clock().instant(), until);
    }

    /** A started input of {@code /orders} for the flow {@code flow}, taking bodies of up to 1 KiB; stopped after the case. */
    private ReceiveRun serve(String flow, Function<Envelope, Future<Ack>> handler) {
        return serve(flow, "/orders", 1024, handler);
    }

    private ReceiveRun serve(String flow, String address, long maxBodyBytes, Function<Envelope, Future<Ack>> handler) {
        ReceiveRun r = input(flow, address, maxBodyBytes, handler);
        r.start().await();
        running.add(r);
        return r;
    }

    /** A fresh input of {@code address} for {@code flow}, not started. */
    private ReceiveRun input(String flow, String address, long maxBodyBytes, Function<Envelope, Future<Ack>> handler) {
        Map<String, Object> values = new HashMap<>();
        if (address != null) values.put("address", address);
        return scopes.receive(direct, DirectAdapter.DESCRIPTION, flow, values, maxBodyBytes, handler);
    }

    /** The calling flow's message after its first step: a header, a prop and a key of its own. */
    private Envelope caller(String body) {
        return rt.ingress("shop", Headers.empty().with("content-type", "text/plain"), Buffer.buffer(body))
                .advance().with(STAGE, "priced").withKey("order", "42");
    }

    private static Throwable failure(Future<?> f) {
        f.otherwiseEmpty().await();
        assertTrue(f.failed(), "it fails: " + f);
        return f.cause();
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(10, TimeUnit.SECONDS), "the handler was invoked");
    }

    // --- the address

    @Test
    void theAddressIsTheInternalAddressOfBothSides() {
        assertEquals(DirectAdapter.ADDRESS, direct.describe().receive().orElseThrow().internalAddress().orElseThrow());
        assertEquals(DirectAdapter.ADDRESS, direct.describe().send().orElseThrow().internalAddress().orElseThrow());
    }

    @Test
    void neitherDirectionReachesAConnectionAndTheFlowFormHoldsTheAddressForBoth() {
        Forms forms = direct.describe().forms();
        assertEquals(Map.of(Direction.IN, Forms.Reach.NO_CONNECTION, Direction.OUT, Forms.Reach.NO_CONNECTION), forms.reach());
        assertEquals(List.of(), forms.connection().toJson().get("fields"), "no connection field");
        assertTrue(forms.flow().has("address"));
        assertSame(forms, direct.describe().forms(), "the same forms on every call");
    }

    @Test
    void aUseWithoutAWellFormedAddressIsRefusedWhereverItIsUsed() throws Exception {
        serve("fulfil", a -> Future.succeededFuture(new Ack.Accepted(a.id())));
        assertInstanceOf(IllegalArgumentException.class, failure(input("fulfil", "/orders/", 1024, a -> Future.succeededFuture(new Ack.Accepted(a.id()))).start()),
                "an input of /orders/ fails its start");
        for (Map<String, Object> bad : List.<Map<String, Object>>of(Map.of(), Map.of("address", "/orders/"))) {
            Throwable refused = failure(send(part, caller("x"), bad, within(Duration.ofSeconds(30))));
            assertEquals(Fault.Kind.INVALID, assertInstanceOf(Fault.class, refused).kind(), "a send of " + bad + ": the flow's settings are wrong");
            assertTrue(refused.getMessage().contains("flow 'shop', step 'send'"), refused.getMessage());
            Phrase phrase = said(refused, "address-form");
            assertEquals(Ref.flow("shop"), phrase.refs().get("flow"), "the flow as a reference");
            assertEquals(Ref.setting("address"), phrase.refs().get("setting"), "the setting as a reference");
        }
    }

    @Test
    void oneSendPartCallsTheFlowServingTheAddressOfEachSend() {
        serve("fulfil", a -> Future.succeededFuture(new Ack.Reply(a.withHeader("x-by", "fulfil"))));
        serve("billing", "/billing", 1024, a -> Future.succeededFuture(new Ack.Reply(a.withHeader("x-by", "billing"))));

        Future<Envelope> toOrders = send(caller("a"), "/orders");
        Future<Envelope> toBilling = send(caller("b"), "/billing");

        assertEquals("fulfil", toOrders.await().header("x-by").orElseThrow());
        assertEquals("billing", toBilling.await().header("x-by").orElseThrow(), "the same send part, the callee picked by each send");
    }

    @Test
    void theFlowFormTakesAPathOfAtMost256CharactersAndNothingElse() {
        for (String good : List.of("/orders", "/orders/eu-1", "/a.b_c~d", "/" + "a".repeat(255))) {
            assertEquals(List.of(), DirectAdapter.FORMS.flow().check(Map.of("address", good), Direction.OUT), good);
            assertEquals(List.of(), DirectAdapter.FORMS.flow().check(Map.of("address", good, "flow", "fulfil", "maxBodyBytes", 1024L), Direction.IN), good);
        }
        for (String bad : List.of("/", "orders", "//orders", "/orders/", "/orders//eu", "/or ders", "/" + "a".repeat(256))) {
            assertNotEquals(List.of(), DirectAdapter.FORMS.flow().check(Map.of("address", bad), Direction.OUT), bad);
        }
        assertNotEquals(List.of(), DirectAdapter.FORMS.flow().check(Map.of(), Direction.OUT), "a send names its address");
        assertNotEquals(List.of(), DirectAdapter.FORMS.flow().check(Map.of("flow", "fulfil", "maxBodyBytes", 1024L), Direction.IN), "a sender names its address");
    }

    // --- the callee's three ways of answering

    @Test
    void aSyncCalleesReplyComesBackAsTheCallersNextStepWithTheBodyWrittenUnderTheCallersNextKey() {
        FakeRuntime callee = FakeRuntime.create();
        serve("fulfil", a -> {
            Body confirmed = callee.store(a, Buffer.buffer("{\"confirmed\":true}"));
            Envelope answer = Envelope.ingress(a.id(), a.flow(), Headers.empty().with("content-type", "application/json").with("x-status", "done"), confirmed)
                    .withAttachment(new Part("receipt", "text/plain", confirmed));
            return Future.succeededFuture(new Ack.Reply(answer));
        });
        Envelope sent = caller("order").withHeader("x-partner", "acme")
                .withAttachment(new Part("invoice", "text/plain", caller("invoice").body()));

        Envelope reply = call.send(sent).await();

        assertEquals(sent.id(), reply.id(), "the caller's message goes on");
        assertEquals(sent.flow(), reply.flow());
        assertEquals(sent.step() + 1, reply.step());
        assertEquals(sent.props(), reply.props(), "the caller's props");
        assertEquals(sent.keys().with("rail8.ref", sent.id()), reply.keys(), "the caller's keys, plus the reference of the chain");
        assertEquals(Map.of("content-type", "application/json", "x-status", "done"), reply.headers().asMap(),
                "the reply's headers replace the caller's");
        assertEquals(sent.nextKey(), reply.body().key(), "the reply's body under the caller's next key");
        assertSame(rt.blobs(), reply.body().store(), "written into the node's store");
        assertEquals("{\"confirmed\":true}", reply.body().whole().toString());
        assertEquals(sent.attachments(), reply.attachments(), "the caller's attachments, not the reply's");
    }

    @Test
    void anAtLeastOnceCalleeGetsANewMessageOverTheSameBodyAndTheCallerGetsItsOwnMessageBack() {
        List<Envelope> intake = new CopyOnWriteArrayList<>();   // the callee's flow takes the message in, then accepts it
        serve("fulfil", a -> {
            intake.add(a);
            return Future.succeededFuture(new Ack.Accepted(a.id()));
        });
        Envelope sent = caller("order").withHeader("X-Message-Id", "forwarded-from-upstream");

        Envelope accepted = call.send(sent).await();

        assertEquals(1, intake.size());
        Envelope arrival = intake.get(0);
        assertNotEquals(sent.id(), arrival.id(), "a new id");
        assertEquals("fulfil", arrival.flow(), "the callee's flow");
        assertEquals(0, arrival.step(), "as it arrived");
        assertEquals(Map.of("content-type", "text/plain", "x-message-id", sent.id()), arrival.headers().asMap(),
                "the caller's headers, the message id the caller's");
        assertSame(sent.body(), arrival.body(), "the same body, not a copy");
        assertEquals(Map.of("rail8.ref", sent.id()), arrival.keys().asMap(), "the reference of the chain: the caller's id");
        assertEquals(Map.of("rail8.depth", 1), arrival.props().asMap(), "one call deep");
        assertEquals(Map.of(), arrival.attachments());

        assertEquals(sent.id(), accepted.id(), "the message as sent");
        assertEquals(sent.step(), accepted.step());
        assertSame(sent.body(), accepted.body());
        assertEquals(sent.withOutboundId().headers(), accepted.headers(), "the headers it was sent with");
        assertEquals(sent.props(), accepted.props());
        assertEquals(sent.keys().with("rail8.ref", sent.id()), accepted.keys(), "plus the reference of the chain");
    }

    @Test
    void anAtMostOnceCalleeAnswersBeforeItRunsAndWhatItsRunDoesLaterNeverReachesTheCaller() {
        Promise<Void> run = Promise.promise();   // the callee's run, which goes on after its answer
        List<String> ran = new CopyOnWriteArrayList<>();
        AtomicReference<String> calleeId = new AtomicReference<>();
        ReceiveRun callee = serve("fulfil", a -> {
            calleeId.set(a.id());
            run.future().onComplete(done -> ran.add(a.id() + (done.failed() ? " failed" : " done")));
            return Future.succeededFuture(new Ack.Accepted(a.id()));
        });
        Envelope sent = caller("order");

        Future<Envelope> accepted = call.send(sent);

        assertEquals(sent.id(), accepted.await().id(), "accepted while the callee's run is still to come");
        callee.stop().await();   // a stop drains the answers, not the runs after them
        running.remove(callee);
        run.fail(new IllegalStateException("the run failed after the answer"));
        assertEquals(List.of(calleeId.get() + " failed"), ran);
        assertTrue(accepted.succeeded(), "the caller keeps its answer: " + accepted);
    }

    @Test
    void aCallerThatIsItselfACalleeHandsItsReferenceOnAndGoesOneCallDeeper() {
        List<Envelope> intake = new CopyOnWriteArrayList<>();
        serve("fulfil", a -> {
            intake.add(a);
            return Future.succeededFuture(new Ack.Accepted(a.id()));
        });
        Envelope sent = caller("order").withKey("rail8.ref", "root-7").with(DEPTH, 3);

        Envelope accepted = call.send(sent).await();

        assertEquals("root-7", intake.get(0).key("rail8.ref").orElseThrow(), "the chain keeps the reference of its first message");
        assertEquals(Map.of("rail8.depth", 4), intake.get(0).props().asMap());
        assertEquals("root-7", accepted.key("rail8.ref").orElseThrow());
    }

    @Test
    void aNackOfTheCalleeFailsTheSendWithItsReasonAndItsRetryable() {
        AtomicInteger asked = new AtomicInteger();
        serve("fulfil", a -> Future.succeededFuture(asked.incrementAndGet() == 1 ? new Ack.Nack("busy", true) : new Ack.Nack("refused", false)));

        NackException busy = assertInstanceOf(NackException.class, failure(call.send(caller("one"))));
        NackException refused = assertInstanceOf(NackException.class, failure(call.send(caller("two"))));

        assertEquals("busy", busy.reason());
        assertTrue(busy.retryable());
        assertEquals("refused", refused.reason());
        assertFalse(refused.retryable());
    }

    // --- a failed answer: the callee's failure, named by the callee's message id

    /** A fault of the kind {@code kind}, as a step reports one. */
    static final class KindFault extends RuntimeException implements Fault {
        private final Kind kind;

        KindFault(Kind kind, String message) {
            super(message);
            this.kind = kind;
        }

        @Override public Kind kind() { return kind; }
    }

    /** The send's failure when the callee's flow fails with {@code thrown}, and the callee's message id. */
    private record Failed(Throwable failure, String calleeId) {}

    private Failed failedWith(Throwable thrown) {
        AtomicReference<String> id = new AtomicReference<>();
        ReceiveRun callee = serve("fulfil", a -> {
            id.set(a.id());
            return Future.failedFuture(thrown);
        });
        Throwable failure = failure(call.send(caller("fails")));
        callee.stop().await();
        running.remove(callee);
        return new Failed(failure, id.get());
    }

    @Test
    void aFailedNackExceptionIsRebuiltWithTheCalleesMessageIdAndTheSameRetryable() {
        NackException thrown = new NackException("partner said no", false);
        Failed f = failedWith(thrown);

        NackException nack = assertInstanceOf(NackException.class, f.failure());
        assertFalse(nack.retryable(), "final as the callee's");
        assertTrue(nack.reason().contains(f.calleeId()) && nack.reason().contains("partner said no"), nack.reason());
        assertEquals(Phrase.of("callee-nacked", "message {message} of the called flow: {reason}", "message", f.calleeId(),
                "reason", Phrase.quote("partner said no")), said(nack, "callee-nacked"), "the callee's reason quoted");
        assertSame(thrown, nack.getCause(), "the callee's failure is the cause");
    }

    @Test
    void aNackExceptionBelowAWrapperDecidesTheSameWay() {
        RuntimeException thrown = new RuntimeException("step failed", new NackException("partner busy", true));
        Failed f = failedWith(thrown);

        NackException nack = assertInstanceOf(NackException.class, f.failure());
        assertTrue(nack.retryable(), "retryable as the callee's");
        assertTrue(nack.reason().contains(f.calleeId()) && nack.reason().contains("partner busy"), nack.reason());
        assertSame(thrown, nack.getCause());
    }

    @Test
    void anotherFaultKeepsItsKindAtTheTopWhereTheWorkerAndTheHttpStatusReadIt() {
        for (Fault.Kind kind : Fault.Kind.values()) {
            KindFault thrown = new KindFault(kind, "bad order " + kind);
            Failed f = failedWith(new RuntimeException("wrapped", thrown));

            Fault fault = assertInstanceOf(Fault.class, f.failure(), kind + ": a fault at the top");
            assertFalse(f.failure() instanceof NackException, kind + ": not a refusal of the partner");
            assertEquals(kind, fault.kind(), "the callee's kind");
            assertTrue(f.failure().toString().contains(f.calleeId()), "the failed row names the callee's message: " + f.failure());
            assertTrue(f.failure().toString().contains("bad order " + kind), "and what failed there: " + f.failure());
            said(f.failure(), "callee-failed");
            assertSame(thrown, f.failure().getCause().getCause(), "the callee's failure is the cause");
        }
    }

    @Test
    void aFailureWithoutAFaultIsInternal() {
        IllegalStateException thrown = new IllegalStateException("boom");
        Failed f = failedWith(thrown);

        assertEquals(Fault.Kind.INTERNAL, assertInstanceOf(Fault.class, f.failure()).kind());
        assertTrue(f.failure().toString().contains(f.calleeId()) && f.failure().toString().contains("boom"), f.failure().toString());
        assertEquals(Phrase.quote(thrown.toString()), said(f.failure(), "callee-failed").values().get("failure"), "the failure quoted");
        assertSame(thrown, f.failure().getCause());
    }

    @Test
    void aCauseChainThatLoopsIsWalkedOnce() {
        RuntimeException a = new RuntimeException("a");
        RuntimeException b = new RuntimeException("b", a);
        a.initCause(b);

        assertEquals(Fault.Kind.INTERNAL, assertInstanceOf(Fault.class, failedWith(a).failure()).kind());
    }

    @Test
    void anErrorOrAnInterruptPassesThroughAsItIs() {
        LinkageError error = new LinkageError("callee broke");
        InterruptedException interrupted = new InterruptedException("stopping");

        assertSame(error, failedWith(error).failure());
        assertSame(interrupted, failedWith(interrupted).failure());
    }

    @Test
    void aHandlerThatThrowsIsAnInternalFailureNamingTheCalleesMessage() {
        AtomicReference<String> calleeId = new AtomicReference<>();
        serve("fulfil", a -> {
            calleeId.set(a.id());
            throw new IllegalStateException("handler threw");
        });

        Throwable failure = failure(call.send(caller("x")));

        assertEquals(Fault.Kind.INTERNAL, assertInstanceOf(Fault.class, failure).kind());
        assertTrue(failure.toString().contains(calleeId.get()) && failure.toString().contains("handler threw"), failure.toString());
    }

    @Test
    void aReplyWhoseBodyCannotBeReadFailsTheSendWithTheStoresFailure() {
        Envelope sent = caller("order");
        Body gone = Body.of(rt.blobs(), BlobKey.body("gone", 0), sent.body().hash(), sent.body().size());
        serve("fulfil", a -> Future.succeededFuture(new Ack.Reply(a.next(gone))));

        assertInstanceOf(BlobNotFoundException.class, failure(call.send(sent)));
    }

    // --- the refusals, in their order

    @Test
    void theDepthIsCappedAt8Calls() {
        List<Envelope> intake = new CopyOnWriteArrayList<>();
        serve("fulfil", a -> {
            intake.add(a);
            return Future.succeededFuture(new Ack.Accepted(a.id()));
        });

        call.send(caller("seventh").with(DEPTH, 7)).await();
        call.send(caller("restored").with(DEPTH, 7L)).await();
        assertEquals(List.of(8, 8), intake.stream().map(a -> a.props().asMap().get("rail8.depth")).toList(), "the eighth call is made");

        NackException deep = assertInstanceOf(NackException.class, failure(call.send(caller("ninth").with(DEPTH, 8))));
        assertFalse(deep.retryable(), "a chain that deep never gets shallower");
        assertTrue(deep.reason().contains("8"), deep.reason());
        said(deep, "too-deep");
        assertEquals(2, intake.size(), "the ninth call is not made");
    }

    @Test
    void aDepthThatIsNotAWholeNumberOfCallsIsAFinalNack() {
        AtomicInteger delivered = new AtomicInteger();
        serve("fulfil", a -> {
            delivered.incrementAndGet();
            return Future.succeededFuture(new Ack.Accepted(a.id()));
        });

        for (Object bad : List.of("3", 2.5, -1, Integer.MAX_VALUE, Long.MAX_VALUE, Double.NaN)) {
            NackException nack = assertInstanceOf(NackException.class, failure(call.send(caller("bad").with(DEPTH, bad))), String.valueOf(bad));
            assertFalse(nack.retryable(), bad + ": final");
            assertEquals(Phrase.quote(String.valueOf(bad)), said(nack, "depth-unreadable").values().get("depth"), bad + ": the prop's value quoted");
        }
        assertEquals(0, delivered.get(), "none of them is called");
    }

    @Test
    void aCallToAnAddressNoFlowServesIsARetryableNack() {
        serve("billing", "/billing", 1024, a -> Future.succeededFuture(new Ack.Accepted(a.id())));

        NackException nack = assertInstanceOf(NackException.class, failure(call.send(caller("order"))));

        assertTrue(nack.retryable(), "the callee's flow may be deployed later");
        assertTrue(nack.reason().contains("/orders"), nack.reason());
        said(nack, "not-served");
    }

    @Test
    void theDepthIsCheckedBeforeTheAddress() {
        assertFalse(assertInstanceOf(NackException.class, failure(call.send(caller("ninth").with(DEPTH, 8)))).retryable());
    }

    @Test
    void aBodyAboveTheCalleesLimitIsAFinalNackAndTheCalleeNeverSeesIt() {
        AtomicInteger delivered = new AtomicInteger();
        ReceiveRun callee = serve("fulfil", "/orders", 4, a -> {
            delivered.incrementAndGet();
            return Future.succeededFuture(new Ack.Accepted(a.id()));
        });

        call.send(caller("1234")).await();
        NackException nack = assertInstanceOf(NackException.class, failure(call.send(caller("12345"))));

        assertFalse(nack.retryable(), "the same body is as large next time");
        assertTrue(nack.reason().contains("4") && nack.reason().contains("fulfil"), nack.reason());
        assertEquals(Ref.flow("fulfil"), said(nack, "body-too-large").refs().get("flow"), "the callee's flow as a reference");
        assertEquals(1, delivered.get(), "only the body within the limit is delivered");
        assertTrue(callee.stop().isComplete(), "nothing is left in flight");
        running.remove(callee);
    }

    /** The phrase {@code failure} says: of {@code code}, its English the failure's text (a Nack's reason). */
    private static Phrase said(Throwable failure, String code) {
        Phrase phrase = assertInstanceOf(Phrased.class, failure, "a phrase: " + failure).phrase();
        assertEquals(code, phrase.code(), failure.getMessage());
        assertEquals(failure instanceof NackException nack ? nack.reason() : failure.getMessage(), phrase.english(), "its text is its phrase's English");
        return phrase;
    }

    // --- claim, stop and swap

    @Test
    void aSecondInputOfAnAddressFailsToStartAndTheFirstKeepsServing() {
        serve("fulfil", a -> Future.succeededFuture(new Ack.Reply(a.withHeader("x-by", "fulfil"))));
        ReceiveRun second = input("billing", "/orders", 1024, a -> Future.succeededFuture(new Ack.Reply(a.withHeader("x-by", "billing"))));

        Throwable refused = failure(second.start());

        assertInstanceOf(IllegalStateException.class, refused);
        assertTrue(refused.getMessage().contains("/orders") && refused.getMessage().contains("fulfil"), refused.getMessage());
        assertEquals(Ref.flow("fulfil"), said(refused, "address-taken").refs().get("flow"), "the serving flow as a reference");
        assertEquals("fulfil", call.send(caller("order")).await().header("x-by").orElseThrow());
        second.stop().await();
        assertEquals("fulfil", call.send(caller("order")).await().header("x-by").orElseThrow(), "the refused one's stop releases nothing");
    }

    @Test
    void aStoppedInputFreesItsAddress() {
        ReceiveRun once = serve("fulfil", a -> Future.succeededFuture(new Ack.Accepted(a.id())));
        once.stop().await();
        running.remove(once);

        assertTrue(assertInstanceOf(NackException.class, failure(call.send(caller("order")))).retryable(), "no flow serves the address");
        serve("billing", a -> Future.succeededFuture(new Ack.Reply(a.withHeader("x-by", "billing"))));
        assertEquals("billing", call.send(caller("order")).await().header("x-by").orElseThrow(), "another input may claim it");
    }

    @Test
    void aVersionSwapReleasesTheAddressAtTheOldStopAndTheOldAnswerStillReachesItsCaller() throws Exception {
        Promise<Ack> oldAnswer = Promise.promise();
        CountDownLatch oldEntered = new CountDownLatch(1);
        ReceiveRun old = serve("fulfil", a -> {
            oldEntered.countDown();
            return oldAnswer.future();
        });
        Future<Envelope> inFlight = call.send(caller("first"));
        await(oldEntered);

        Future<Void> oldStopped = old.stop();
        running.remove(old);
        assertFalse(oldStopped.isComplete(), "the old input drains the answer in flight");
        assertTrue(assertInstanceOf(NackException.class, failure(call.send(caller("between")))).retryable(),
                "between the versions no flow serves the address");
        serve("fulfil", a -> Future.succeededFuture(new Ack.Reply(a.withHeader("x-version", "2"))));

        assertEquals("2", call.send(caller("second")).await().header("x-version").orElseThrow(), "the new version serves the address");
        assertFalse(inFlight.isComplete(), "the old version's answer is still to come");
        oldAnswer.complete(new Ack.Reply(Envelope.ingress("old", "fulfil", Headers.empty().with("x-version", "1"), caller("reply").body())));
        assertEquals("1", inFlight.await().header("x-version").orElseThrow(), "the old version's answer reaches its caller");
        oldStopped.await();
    }

    @Test
    void aSendCutAtItsDeadlineDropsTheLateAnswerWithoutWritingItAndTheStopWaitsForIt() throws Exception {
        Promise<Ack> answer = Promise.promise();
        AtomicReference<Envelope> arrival = new AtomicReference<>();
        CountDownLatch entered = new CountDownLatch(1);
        ReceiveRun callee = serve("fulfil", a -> {
            arrival.set(a);
            entered.countDown();
            return answer.future();
        });
        Envelope sent = caller("late");

        Future<Envelope> cut = send(part, sent, Map.of("address", "/orders"), within(Duration.ofSeconds(5)));
        await(entered);
        rt.clock().advance(Duration.ofSeconds(5));

        assertTrue(assertInstanceOf(NackException.class, failure(cut)).retryable(), "cut: the caller may try again");
        Future<Void> stopped = callee.stop();
        running.remove(callee);
        assertFalse(stopped.isComplete(), "the late answer is still outstanding");
        FakeRuntime other = FakeRuntime.create();
        answer.complete(new Ack.Reply(arrival.get().next(other.store(arrival.get(), Buffer.buffer("too late")))));
        stopped.await();
        assertFalse(rt.blobs().contains(sent.nextKey()), "the late reply was not written");
        said(failure(cut), "call-cut");
    }

    @Test
    void aSendWithNoTimeLeftCallsNothing() {
        AtomicInteger delivered = new AtomicInteger();
        serve("fulfil", a -> {
            delivered.incrementAndGet();
            return Future.succeededFuture(new Ack.Accepted(a.id()));
        });

        assertTrue(assertInstanceOf(NackException.class, failure(send(part, caller("x"), Map.of("address", "/orders"), () -> Duration.ZERO))).retryable());
        assertEquals(0, delivered.get());
    }

    @Test
    void aCallWhoseTimeRunsOutBeforeTheCalleeIsReachedHandsItNothing() {
        AtomicInteger delivered = new AtomicInteger();
        serve("fulfil", a -> {
            delivered.incrementAndGet();
            return Future.succeededFuture(new Ack.Accepted(a.id()));
        });
        AtomicInteger reads = new AtomicInteger();
        Deadline lapsing = () -> reads.incrementAndGet() <= 2 ? Duration.ofSeconds(1) : Duration.ZERO;   // time left at the checks, none at the cut

        assertTrue(assertInstanceOf(NackException.class, failure(send(part, caller("x"), Map.of("address", "/orders"), lapsing))).retryable());
        assertEquals(0, delivered.get(), "the callee never got the message of a call already cut");
    }
}
