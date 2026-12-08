package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.Deadline;
import dev.rail8.api.NackException;
import dev.rail8.api.Body;
import dev.rail8.api.Keys;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.settings.Field;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Dispatch;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.adapter.Use;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.RetryCondition;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The cases every adapter passes, real or mock, over the scopes it is given: {@link TestScopes} by default, the node's own
 * when the node's tests run it. A test extends this class and supplies the adapter and, for each side it declares, what that
 * side needs: for the receive side the values of its input and its partner, what sends one message to a started receive
 * part in the adapter's protocol ({@link #send}); for the send side the values of its connection, the flow's settings
 * ({@link #sendSettings()}) and its partner ({@link #partner}). The cases of a side the adapter does not declare are skipped.
 *
 * <p>The cases: the connection form only adds to the one recorded in the test resources; the forms' texts are ICU messages
 * and each translation the jar carries keeps their keys and arguments; a build opens nothing and takes no
 * message before its start; each message of the partner reaches the flow once, with its body intact, and the partner gets the
 * flow's {@link Ack}, nothing while it is pending, and a failed answer or a {@link Ack.Nack} never as a message taken; each kind of credential the receive side presents is received (a certificate on the node's HTTP port
 * aside, which the port reads from the TLS session), and an input fails a kind it does not present; an arrival delivers once, also under two threads calling at once; a
 * body over the limit is not taken ({@link BodyNotTaken}) while the flow's own failure reaches the adapter as the flow's; a
 * body above the store's tree limit streams in; once stop began a caller is refused {@link Refused} {@code BUSY} and nothing
 * is stored; an arrival never delivered does not hold the stop; a body still streaming in when stop began is not handed to the
 * flow; an {@code Ack} not yet given holds the stop; a break is reported once and never during a stop; and a fresh part works
 * once the last one stopped.
 *
 * <p>An adapter that receives in rounds ({@link Mode#ROUNDS}) gives, for its partner, what leaves a message where its next
 * round finds it ({@link #leave}), and runs the rounds cases in place of the ones above that send to a started part: no
 * arrival is taken outside a round; each message left reaches the flow once in a round; a round whose {@code arrive} turns
 * BUSY partway leaves the rest for the next round; a body still streaming in when the window closes reaches the flow, and
 * the round ends after its {@code Ack}; an arrival of a round never delivered lapses with the round; and it is refused while
 * the next round runs.
 *
 * <p>The send cases: a build sends nothing; each send reaches the partner with the message id and its body, and its outcome
 * keeps the message's identity; with no time left nothing reaches the partner; a send still open at its deadline is cut and
 * fails retryably; a send open when its generation is closed is not cut, and the part closes after it settled and after its
 * prepare settled, once; a cut send's late completion after its connection's version changed changes nothing, the old part
 * closes once, and two flows keep sending through the fresh part; a break is reported once, never after the close, and a fresh part works; a send ends with one
 * {@code sent} or one {@code reply}, as the side's exchange allows, and a second, a wrong or a late answer fails, as does an
 * outcome its dispatch did not produce; a reply is written under the next key of its attempt, so two attempts keep each
 * reply under its own key; and a reply over the limit fails as the store refuses it. Each retry condition the send side
 * offers is provoked ({@link #provoke}) and the send's failure carries it ({@link RetryCondition.Met}), with a code within its
 * bounds where it takes codes and none where it does not.
 *
 * <p>The adapter declares a title. Every case also fails when a phrase built while it runs is malformed: a template, a
 * code or an argument that is not well formed, which a screen could show only as its bare English; and when a failure it
 * receives from the adapter says a phrase of the adapter's own that its description does not declare, or declares with
 * another template. Only that failure's outermost phrase is checked: its cause may be another's.
 *
 * @since 0.5
 */
@Timeout(60)
@ExtendWith(MalformedPhrases.class)
public abstract class AdapterContract {

    /** The flow every case's input belongs to. */
    protected static final String FLOW = "contract/in";

    /** The body limit of every case's input, and the largest reply of every send case. */
    protected static final long MAX_BYTES = 8L * 1024 * 1024;

    /** The flow every send case sends from. */
    protected static final String SEND_FLOW = "contract/out";

    /** A second flow that sends through the connection of the send cases. */
    static final String OTHER_SEND_FLOW = "contract/other-out";

    /** The send step of every send case. */
    protected static final String STEP = "send";

    /** The key of every send case's connection. */
    protected static final String CONNECTION = "contract-connection";

    /** How many arrivals the case of two calls at once races, each with two threads. */
    static final int RACES = 100;

    private static Vertx vertx;

    private final BiFunction<FakeRuntime, Vertx, Scopes> scopesOf;
    /** The case's runtime: its clock, timer, ids and blob store. */
    protected FakeRuntime rt;
    /** The case's scopes. */
    protected Scopes scopes;
    /** The description the adapter's scope was last built with in the case; null before. */
    private @Nullable Description scoped;

    /** The suite over {@link TestScopes}. */
    protected AdapterContract() {
        this(TestScopes::new);
    }

    /** The suite over the scopes {@code scopes} builds for each case from its runtime and Vert.x. */
    protected AdapterContract(BiFunction<FakeRuntime, Vertx, Scopes> scopes) {
        this.scopesOf = scopes;
    }

    /** A fresh adapter under test; called once per case. */
    protected abstract Adapter adapter();

    /** For an adapter that receives: the values of the fields of both forms that serve in, for the input of every case. */
    protected Map<String, Object> values() {
        throw new UnsupportedOperationException("an adapter that receives gives the values of its input");
    }

    /**
     * For an adapter that receives, the partner: sends one message whose caller presented {@code presented}, its body
     * {@code body}, to the receive part of {@code started} in {@code adapter}'s protocol, and completes as the adapter answered
     * it: with the {@link Ack} it gave its caller, or failed when it answered a failure, with the cause it answered or, over a
     * wire, with what the partner heard.
     */
    protected Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body) {
        throw new UnsupportedOperationException("an adapter that receives gives its partner's send");
    }

    /**
     * For an adapter that receives in rounds, the partner: leaves one message, its body {@code body}, where the next round of a
     * part of {@code adapter} built with {@link #values()} finds it.
     */
    protected void leave(Receives adapter, String body) {
        throw new UnsupportedOperationException("an adapter that receives in rounds gives its partner's leave");
    }

    /** For an adapter that sends: the values of the connection form's fields that serve out, for every send case. */
    protected Map<String, Object> connectionValues() {
        throw new UnsupportedOperationException("an adapter that sends gives the values of its connection");
    }

    /** For an adapter that sends: the flow's settings of every send case, the flow form's fields that serve out; none by default. */
    protected Map<String, Object> sendSettings() {
        return Map.of();
    }

    /** For an adapter that sends: the partner its connection of {@link #connectionValues()} sends to. */
    protected SendPartner partner(Sends adapter) {
        throw new UnsupportedOperationException("an adapter that sends gives its partner");
    }

    /**
     * For an adapter whose send side offers retry conditions: readies {@code partner} so that a send meets {@code condition},
     * and answers the values of the connection form's fields that serve out the send goes through,
     * {@link #connectionValues()} when it needs no others.
     */
    protected Map<String, Object> provoke(SendPartner partner, RetryCondition condition) {
        throw new UnsupportedOperationException("an adapter that offers retry conditions provokes each");
    }

    /** How long a case waits for an asynchronous outcome before it fails. */
    protected Duration patience() {
        return Duration.ofSeconds(10);
    }

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() {
        vertx.close().await();
    }

    @BeforeEach
    void freshScopes() {
        rt = FakeRuntime.create();
        scoped = null;
        scopes = new Declaring(scopesOf.apply(rt, vertx));
    }

    /**
     * The early message goes once the adapter's {@code receive} has built the part and before that part's {@code start} runs,
     * whichever of the two the scopes call when: an adapter that opens its listener while it builds the part takes it.
     */
    @Test
    public void aBuildOpensNothingAndTakesNoMessageBeforeItsStart() {
        Adapter given = adapter();
        receiving(given.describe());
        HeldStart adapter = new HeldStart((Receives) given);
        begun(adapter);
        Flow flow = new Flow();
        ReceiveRun run = receive(adapter, flow);
        Future<Void> start = run.start();
        waitFor(() -> adapter.built.get() == 1, "the receive part was built");
        assertTrue(settled(send(adapter.adapter, run, nothing(), body("early"))).failed(), "nothing takes a message before the start");
        assertEquals(0, rt.blobs().objects(), "nothing is stored");
        adapter.go.complete();
        if (settled(start).failed()) fail("the receive part did not start", start.cause());
        assertEquals(Ack.Accepted.class, settled(send(adapter.adapter, run, nothing(), body("on time"))).result().getClass());
        assertEquals(1, flow.got.size());
        stopped(run);
    }

    @Test
    public void eachMessageOfThePartnerReachesTheFlowOnceWithItsBody() {
        Receives adapter = begun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        for (String text : List.of("one", "two", "three")) {
            Ack ack = settled(send(adapter, run, nothing(), body(text))).result();
            Envelope in = flow.got.getLast();
            assertEquals(new Ack.Accepted(in.id()), ack, "the partner gets the flow's Ack");
            assertEquals(FLOW, in.flow());
            assertEquals(0, in.step());
            assertEquals(text, settled(rt.blobs().read(in.body().key())).result().toString(), "the body is intact");
        }
        assertEquals(3, flow.got.size(), "one delivery per message");
        assertEquals(3, flow.got.stream().map(Envelope::id).distinct().count(), "each with an id of its own");
        stopped(run);
    }

    /**
     * The partner hears nothing while the flow's answer is pending, and an answer that fails, or a {@link Ack.Nack}, never
     * reaches it as a message taken.
     */
    @Test
    public void thePartnerHearsTheFlowsAnswerOnlyOnceGivenAndAFailureOrANackNeverAsTaken() {
        Receives adapter = begun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        Promise<Ack> failing = Promise.promise();
        flow.answer = failing.future();
        Future<Ack> failed = send(adapter, run, nothing(), body("fails"));
        waitFor(() -> flow.got.size() == 1, "the flow got the message");
        assertFalse(failed.isComplete(), "the partner hears nothing while the answer is pending");
        failing.fail(new IllegalStateException("the flow failed the message"));
        assertTrue(settled(failed).failed(), "a failed answer is no message taken");

        Promise<Ack> refusing = Promise.promise();
        flow.answer = refusing.future();
        Future<Ack> refused = send(adapter, run, nothing(), body("refused"));
        waitFor(() -> flow.got.size() == 2, "the flow got the second message");
        assertFalse(refused.isComplete(), "the partner hears nothing while the answer is pending");
        Ack.Nack nack = new Ack.Nack("the flow is full", true);
        refusing.complete(nack);
        settled(refused);
        assertTrue(refused.failed() || !(refused.result() instanceof Ack.Accepted), "a Nack is no message taken: " + refused.result());
        stopped(run);
    }

    @Test
    public void eachPresentedKindIsReceivedAndAnInputFailsAKindItDoesNotPresent() {
        Receives adapter = begun();
        Set<CredentialKind> declared = side(adapter).presentedKinds();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        int sent = 0;
        for (CredentialKind kind : declared) {
            // the node's HTTP port reads a certificate from the TLS session, which the port's own tests present
            if (kind == CredentialKind.CERTIFICATE && side(adapter).isOnNodePort()) continue;
            assertTrue(settled(send(adapter, run, presented(kind), body(kind.name()))).succeeded(), kind + " is received");
            sent++;
        }
        assertTrue(settled(run.input().arrive(nothing())).succeeded(), "a caller who presented nothing arrives");
        for (CredentialKind kind : EnumSet.complementOf(enumSet(declared))) {
            assertInstanceOf(IllegalStateException.class, settled(run.input().arrive(presented(kind))).cause(), kind + " is not presented");
        }
        assertEquals(sent, flow.got.size());
        stopped(run);
    }

    /** Two threads call {@code deliver} on one arrival at the same moment, {@link #RACES} arrivals in a row. */
    @Test
    public void anArrivalDeliversOnceAlsoUnderTwoCallsAtOnce() throws InterruptedException {
        Receives adapter = begun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        Arrival arrival = null;
        for (int race = 1; race <= RACES; race++) {
            arrival = settled(run.input().arrive(nothing())).result();
            List<Future<Ack>> calls = raced(arrival);
            Future<Ack> first = settled(calls.get(0));
            Future<Ack> second = settled(calls.get(1));
            assertTrue(first.succeeded() != second.succeeded(), "race " + race + ": one of the two hands the message on");
            assertInstanceOf(IllegalStateException.class, (first.failed() ? first : second).cause());
            assertEquals(race, flow.got.size(), "race " + race + ": one message reached the flow");
        }
        Future<Ack> third = arrival.deliver(Headers.empty(), Props.empty(), body("third"));
        assertInstanceOf(IllegalStateException.class, settled(third).cause());
        assertEquals(RACES, flow.got.size(), "one message per arrival reached the flow");
        stopped(run);
    }

    /**
     * What a delivery hands the adapter is read where the adapter gets it, from {@code deliver}, so a partner that hears the
     * adapter's answer only in its protocol (a status, say) still shows that the adapter answered a failure.
     */
    @Test
    public void aBodyOverTheLimitIsNotTakenWhileTheFlowsOwnFailureIsTheFlows() {
        Receives adapter = begun();
        BodyTooLargeException flowsOwn = new BodyTooLargeException(dev.rail8.api.BlobKey.body("elsewhere", 1), 10, 5);
        Flow flow = new Flow();
        List<Future<Ack>> delivered = new CopyOnWriteArrayList<>();
        ReceiveRun run = started(scopes.receive(new Watched(adapter, delivered), adapter.describe(), FLOW, values(), MAX_BYTES, flow::deliver));
        assertTrue(settled(send(adapter, run, nothing(), new GeneratedReadStream(MAX_BYTES + 1, 64 * 1024))).failed(),
                "the partner hears a failure");
        assertEquals(1, delivered.size(), "one delivery");
        Throwable store = settled(delivered.getFirst()).cause();
        assertInstanceOf(BodyNotTaken.class, store, "the input store's limit: the body was not taken");
        assertInstanceOf(BodyTooLargeException.class, store.getCause());
        assertTrue(flow.got.isEmpty(), "nothing reached the flow");
        flow.failing = flowsOwn;
        assertTrue(settled(send(adapter, run, nothing(), body("small"))).failed(), "the partner hears a failure");
        assertEquals(2, delivered.size(), "one delivery more");
        assertSame(flowsOwn, settled(delivered.getLast()).cause(), "the flow's own failure reaches the adapter as the flow's");
        stopped(run);
    }

    /** The adapter declares a title, the name screens show it by. */
    @Test
    public void theAdapterHasATitle() {
        Description d = adapter().describe();
        if (d.title().isEmpty()) fail("adapter " + d.type() + " declares no title");
    }

    /**
     * The connection form only adds to the one recorded in the test resources, {@code forms/<type>.json}: no field gone, of
     * another type, with its {@code server()} mark or its default changed, made required or narrowed, and no new field
     * required. Stored connection values, exports and consents outlive a release. A test without the file fails and prints
     * what to write in it, once, for a new adapter.
     */
    @Test
    public void theConnectionFormOnlyAddsToTheRecordedOne() {
        Description d = adapter().describe();
        RecordedForm.assertOnlyAdds(getClass(), d.type(), d.forms());
    }

    /**
     * Every English text of the forms is an ICU message, and each file of translations the adapter's jar carries,
     * {@code META-INF/rail8/texts/<type>/<language>.json}, holds only keys the description declares: of the forms, each an ICU
     * message with the same argument names as its English, each of the same type; of the title, an ICU message with no
     * argument, not blank, of at most 64 characters and with no control character; of a phrase, an ICU message whose argument
     * names are the template's placeholder names. Every declared template is checked, said in a case or not; a failure names
     * the type, the language and the key.
     */
    @Test
    public void theTextsAreIcuMessagesAndEachTranslationKeepsTheKeysAndArgumentsOfTheEnglish() {
        Adapter adapter = adapter();
        Description d = adapter.describe();
        assertEquals(List.of(), Translations.problems(d, Translations.location(adapter.getClass())),
                "the texts of adapter " + d.type() + " and its translations");
    }

    @Test
    public void aBodyAboveTheTreeLimitStreamsIn() {
        Receives adapter = begun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        long size = rt.blobs().treeLimit() * 3 + 17;
        assertTrue(settled(send(adapter, run, nothing(), new GeneratedReadStream(size, 64 * 1024))).succeeded());
        assertEquals(size, flow.got.getFirst().body().size());
        stopped(run);
    }

    @Test
    public void onceStopBeganACallerIsRefusedBusyAndNothingIsStored() {
        Receives adapter = begun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        stopped(run);
        Refused refused = assertInstanceOf(Refused.class, settled(run.input().arrive(nothing())).cause());
        assertEquals(Refused.Reason.BUSY, refused.reason());
        assertEquals(0, rt.blobs().objects());
        assertTrue(flow.got.isEmpty());
    }

    @Test
    public void anArrivalNeverDeliveredDoesNotHoldTheStop() {
        Receives adapter = begun();
        ReceiveRun run = started(receive(adapter, new Flow()));
        settled(run.input().arrive(nothing())).result();
        stopped(run);
    }

    @Test
    public void aBodyStillStreamingInWhenStopBeganIsNotHandedToTheFlow() {
        Receives adapter = begun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        Arrival arrival = settled(run.input().arrive(nothing())).result();
        Trickle body = new Trickle();
        Future<Ack> delivered = arrival.deliver(Headers.empty(), Props.empty(), body);
        body.push(Buffer.buffer("half"));
        Future<Void> stop = run.stop();
        body.push(Buffer.buffer(" and the rest"));
        body.end();
        Refused refused = assertInstanceOf(Refused.class, settled(delivered).cause());
        assertEquals(Refused.Reason.BUSY, refused.reason());
        assertTrue(settled(stop).succeeded());
        assertTrue(flow.got.isEmpty(), "the stored body was not handed to the flow");
    }

    @Test
    public void anAckNotYetGivenHoldsTheStop() {
        Receives adapter = begun();
        Flow flow = new Flow();
        Promise<Ack> later = Promise.promise();
        flow.answer = later.future();
        ReceiveRun run = started(receive(adapter, flow));
        Future<Ack> sent = send(adapter, run, nothing(), body("held"));
        waitFor(() -> flow.got.size() == 1, "the flow got the message");
        Future<Void> stop = run.stop();
        assertFalse(stop.isComplete(), "the stop waits for the Ack");
        later.complete(new Ack.Accepted(flow.got.getFirst().id()));
        assertTrue(settled(stop).succeeded());
        assertTrue(settled(sent).succeeded(), "the partner gets the Ack");
    }

    @Test
    public void aBreakIsReportedOnceAndNeverDuringAStop() {
        Receives adapter = begun();
        ReceiveRun run = started(receive(adapter, new Flow()));
        IllegalStateException first = new IllegalStateException("dropped");
        run.input().broken(first);
        run.input().broken(new IllegalStateException("dropped again"));
        assertSame(first, settled(run.broken()).cause(), "the first break counts");
        stopped(run);
        ReceiveRun next = started(receive(adapter, new Flow()));
        Future<Void> stop = next.stop();
        next.input().broken(new IllegalStateException("while stopping"));
        assertTrue(settled(stop).succeeded());
        assertFalse(next.broken().isComplete(), "a break during the stop changes nothing");
    }

    @Test
    public void aFreshPartWorksOnceTheLastOneStopped() {
        Receives adapter = begun();
        Flow flow = new Flow();
        stopped(started(receive(adapter, flow)));
        ReceiveRun next = started(receive(adapter, flow));
        assertTrue(settled(send(adapter, next, nothing(), body("again"))).succeeded());
        assertEquals(1, flow.got.size());
        stopped(next);
    }

    @Test
    public void aStartThatEndsAfterTheStopWasAskedIsStoppedOnce() {
        Held held = new Held(listening());
        ReceiveRun run = receive(held, new Flow());
        Future<Void> start = run.start();
        waitFor(() -> held.starting.future().isComplete(), "the part's start was called");
        Future<Void> stop = run.stop();
        assertFalse(stop.isComplete(), "the stop waits for the start to end");
        held.starting.future().result().complete();
        settled(start);
        assertTrue(settled(stop).succeeded(), "the stop completes once the start ended");
        assertEquals(1, held.stops.get(), "and stops the part exactly once");
    }

    @Test
    public void aBreakReportedWhileTheStartRunsIsKept() {
        Held held = new Held(listening());
        ReceiveRun run = receive(held, new Flow());
        Future<Void> start = run.start();
        waitFor(() -> held.starting.future().isComplete(), "the part's start was called");
        IllegalStateException early = new IllegalStateException("dropped while starting");
        run.input().broken(early);
        held.starting.future().result().complete();
        settled(start);
        assertSame(early, settled(run.broken()).cause(), "a break before the start ended counts");
        stopped(run);
    }

    @Test
    public void noArrivalIsTakenOutsideARound() {
        Receives adapter = roundsBegun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        leave(adapter, "waiting");
        busy(settled(run.input().arrive(nothing())), "no arrival before a round");
        assertTrue(flow.got.isEmpty(), "nothing is taken before a round");
        assertTrue(settled(run.round(() -> true)).succeeded());
        assertEquals(List.of("waiting"), bodies(flow));
        busy(settled(run.input().arrive(nothing())), "nor after it");
        stopped(run);
        assertTrue(settled(run.round(() -> true)).failed(), "no round once the stop began");
    }

    @Test
    public void eachMessageLeftReachesTheFlowOnceInARound() {
        Receives adapter = roundsBegun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        for (String text : List.of("one", "two", "three")) leave(adapter, text);
        assertTrue(settled(run.round(() -> true)).succeeded());
        assertEquals(List.of("one", "three", "two"), bodies(flow), "each body intact");
        assertTrue(settled(run.round(() -> true)).succeeded());
        assertEquals(3, flow.got.size(), "the next round finds none of them again");
        assertEquals(3, flow.got.stream().map(Envelope::id).distinct().count(), "each with an id of its own");
        stopped(run);
    }

    @Test
    public void aRoundWhoseArriveTurnsBusyPartwayLeavesTheRestForTheNextRound() {
        Receives adapter = roundsBegun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        for (String text : List.of("one", "two", "three")) leave(adapter, text);
        AtomicInteger reads = new AtomicInteger();
        settled(run.round(() -> reads.incrementAndGet() <= 2));   // the window closes after two arrivals
        assertEquals(2, flow.got.size(), "the two arrivals the window took reached the flow");
        assertTrue(settled(run.round(() -> true)).succeeded());
        assertEquals(List.of("one", "three", "two"), bodies(flow), "the next round delivers the rest: no message lost, none twice");
        stopped(run);
    }

    @Test
    public void aBodyStillStreamingWhenTheWindowClosesReachesTheFlowAndTheRoundEndsAfterItsAck() {
        Receives adapter = roundsBegun();
        Flow flow = new Flow();
        Promise<Ack> later = Promise.promise();
        flow.answer = later.future();
        ReceiveRun run = started(receive(adapter, flow));
        leave(adapter, "late");
        AtomicInteger reads = new AtomicInteger();
        Future<Void> round = run.round(() -> reads.incrementAndGet() <= 1);   // closed once the first arrival was taken
        waitFor(() -> flow.got.size() == 1, "the body taken before the window closed reached the flow");
        busy(settled(run.input().arrive(nothing())), "the window is closed");
        assertFalse(round.isComplete(), "the round ends after the Ack of what it delivered");
        later.complete(new Ack.Accepted(flow.got.getFirst().id()));
        assertTrue(settled(round).succeeded());
        assertEquals(List.of("late"), bodies(flow));
        stopped(run);
    }

    @Test
    public void anArrivalOfARoundNeverDeliveredLapsesWithTheRound() {
        Receives adapter = roundsBegun();
        Flow flow = new Flow();
        Promise<Ack> later = Promise.promise();
        flow.answer = later.future();
        ReceiveRun run = started(receive(adapter, flow));
        leave(adapter, "one");
        Future<Void> round = run.round(() -> true);
        waitFor(() -> flow.got.size() == 1, "the round runs");
        Arrival unused = settled(run.input().arrive(nothing())).result();   // taken while the round runs
        later.complete(new Ack.Accepted(flow.got.getFirst().id()));
        assertTrue(settled(round).succeeded(), "an arrival never delivered does not hold the round");
        long stored = rt.blobs().objects();
        busy(settled(unused.deliver(Headers.empty(), Props.empty(), body("too late"))), "it lapsed with its round");
        assertEquals(stored, rt.blobs().objects(), "nothing is stored for it");
        assertEquals(1, flow.got.size());
        stopped(run);
    }

    @Test
    public void anArrivalOfARoundIsRefusedWhileTheNextRoundRuns() {
        Receives adapter = roundsBegun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        Promise<Ack> first = Promise.promise();
        flow.answer = first.future();
        leave(adapter, "one");
        Future<Void> round = run.round(() -> true);
        waitFor(() -> flow.got.size() == 1, "the first round runs");
        Arrival unused = settled(run.input().arrive(nothing())).result();   // taken while the first round runs
        first.complete(new Ack.Accepted(flow.got.getFirst().id()));
        assertTrue(settled(round).succeeded());
        Promise<Ack> second = Promise.promise();
        flow.answer = second.future();
        leave(adapter, "two");
        Future<Void> next = run.round(() -> true);
        waitFor(() -> flow.got.size() == 2, "the next round runs");
        busy(settled(unused.deliver(Headers.empty(), Props.empty(), body("too late"))), "an arrival of the round before is refused while the next one runs");
        second.complete(new Ack.Accepted(flow.got.get(1).id()));
        assertTrue(settled(next).succeeded());
        assertEquals(List.of("one", "two"), bodies(flow), "nothing of the round before reaches the flow");
        stopped(run);
    }

    @Test
    public void aSendBuildSendsNothing() {
        Sends adapter = sendsBegun();
        SendPartner partner = partner(adapter);
        SendRun run = build(adapter);
        assertTrue(partner.received().isEmpty(), "building the part sent nothing");
        closed(run);
    }

    @Test
    public void eachSendReachesThePartnerWithItsMessageIdAndItsBody() {
        Sends adapter = sendsBegun();
        SendPartner partner = partner(adapter);
        SendRun run = build(adapter);
        for (String text : List.of("one", "two", "three")) {
            Envelope e = message(text);
            Envelope outcome = succeeded(dispatched(run, e));
            SendPartner.Received got = partner.received().getLast();
            assertEquals(e.id(), got.headers().get(Envelope.H_MESSAGE_ID), "the message id reaches the partner");
            assertEquals(text, got.body().toString(), "the body reaches the partner intact");
            assertEquals(e.id(), outcome.id(), "the outcome is the same message");
            assertEquals(e.flow(), outcome.flow());
        }
        assertEquals(3, partner.received().size(), "one message per send");
        closed(run);
    }

    @Test
    public void withNoTimeLeftNothingReachesThePartner() {
        Sends adapter = sendsBegun();
        SendPartner partner = partner(adapter);
        SendRun run = build(adapter);
        Throwable late = settled(run.send(message("late"), STEP, sendSettings(), MAX_BYTES, () -> Duration.ZERO)).cause();
        assertTrue(assertInstanceOf(NackException.class, late).retryable(), "it fails retryably");
        assertTrue(partner.received().isEmpty(), "nothing reached the partner");
        closed(run);
    }

    @Test
    public void aSendStillOpenAtItsDeadlineIsCutAndFailsRetryably() {
        Sends adapter = sendsBegun();
        SendPartner partner = partner(adapter);
        SendRun run = build(adapter);
        partner.hold();
        Future<Envelope> sent = run.send(message("held"), STEP, sendSettings(), MAX_BYTES, within(Duration.ofSeconds(5)));
        waitFor(() -> partner.received().size() == 1, "the send reached the partner");
        assertFalse(sent.isComplete(), "the partner holds the send");
        rt.clock().advance(Duration.ofSeconds(6));
        assertTrue(assertInstanceOf(NackException.class, settled(sent).cause()).retryable(), "the cut send fails retryably");
        partner.release();
        closed(run);
    }

    @Test
    public void aSendOpenWhenItsGenerationIsClosedIsNotCutAndThePartClosesAfterIt() {
        Sends adapter = sendsBegun();
        SendPartner partner = partner(adapter);
        SendRun run = build(adapter);
        partner.hold();
        Future<Envelope> sent = dispatched(run, message("open"));
        waitFor(() -> partner.received().size() == 1, "the send reached the partner");
        Future<Void> close = run.close();
        assertFalse(close.isComplete(), "the part closes only after its open send settled");
        partner.release();
        assertTrue(settled(sent).succeeded(), "closing the generation cut no live send");
        assertTrue(settled(close).succeeded());
    }

    /**
     * Two flows send through one connection; one send is cut at its deadline; the connection's version changes, so a fresh
     * part is built; then the cut send's late completion arrives. The late outcome changes nothing: neither part reports a
     * break and none closes; both flows keep sending through the fresh part; the old part closes once, when it is closed.
     */
    @Test
    public void aCutSendsLateCompletionAcrossAVersionChangeChangesNothing() {
        Adapter given = adapter();
        sending(given.describe());
        CountedCloses adapter = new CountedCloses((Sends) given);
        sendsBegun(adapter);
        SendPartner partner = partner(adapter.adapter);
        SendRun old = build(adapter);
        assertTrue(settled(dispatched(old, message(SEND_FLOW, "first"))).succeeded(), "the first flow sends");
        assertTrue(settled(dispatched(old, message(OTHER_SEND_FLOW, "second"))).succeeded(), "the second flow sends");
        partner.hold();
        Future<Envelope> cut = old.send(message(SEND_FLOW, "cut"), STEP, sendSettings(), MAX_BYTES, within(Duration.ofSeconds(5)));
        waitFor(() -> partner.received().size() == 3, "the send reached the partner");
        rt.clock().advance(Duration.ofSeconds(6));
        assertTrue(assertInstanceOf(NackException.class, settled(cut).cause()).retryable(), "the cut send fails retryably");

        SendRun fresh = build(adapter);   // the connection's version changed
        partner.release();                // the cut send's late completion arrives
        assertTrue(settled(dispatched(fresh, message(SEND_FLOW, "third"))).succeeded(), "the first flow sends through the fresh part");
        assertTrue(settled(dispatched(fresh, message(OTHER_SEND_FLOW, "fourth"))).succeeded(), "the second flow sends through the fresh part");
        assertEquals(5, partner.received().size(), "every send reached the partner once");
        assertFalse(old.broken(), "the late completion reports no break of the old part");
        assertFalse(fresh.broken(), "nor of the fresh one");
        assertEquals(0, adapter.closes.get(), "no part is closed before it is asked to");

        assertTrue(settled(old.close()).succeeded(), "the old part closes after its last send");
        assertEquals(1, adapter.closes.get(), "the old part is closed once");
        closed(fresh);
        assertEquals(2, adapter.closes.get(), "each part is closed once");
    }

    @Test
    public void aBreakIsReportedOnceNeverAfterTheCloseAndAFreshPartWorks() {
        Sends adapter = sendsBegun();
        SendRun run = build(adapter);
        run.connection().broken(new IllegalStateException("dropped"));
        run.connection().broken(new IllegalStateException("dropped again"));
        assertTrue(run.broken(), "the break counts");
        closed(run);
        SendRun next = build(adapter);
        assertFalse(next.broken(), "a fresh part is not broken");
        assertTrue(settled(dispatched(next, message("again"))).succeeded(), "and works");
        closed(next);
        next.connection().broken(new IllegalStateException("after its close"));
        assertFalse(next.broken(), "a break of a retired generation changes nothing");
    }

    @Test
    public void twoAttemptsKeepEachReplyUnderItsOwnKey() {
        Sends adapter = sendsBegun();
        assumeTrue(exchange(adapter) != Exchange.ONE_WAY, "the side sends one way");
        SendPartner partner = partner(adapter);
        SendRun run = build(adapter);
        Envelope first = message("ask");
        Envelope second = first.with(Envelope.ATTEMPT, 2);
        partner.replyWith(Buffer.buffer("first answer"));
        Envelope firstReply = succeeded(dispatched(run, first));
        partner.replyWith(Buffer.buffer("second answer"));
        Envelope secondReply = succeeded(dispatched(run, second));
        assertEquals(first.nextKey(), firstReply.body().key());
        assertEquals(second.nextKey(), secondReply.body().key());
        assertNotEquals(firstReply.body().key(), secondReply.body().key(), "each attempt's reply has a key of its own");
        assertEquals("first answer", settled(rt.blobs().read(firstReply.body().key())).result().toString());
        assertEquals("second answer", settled(rt.blobs().read(secondReply.body().key())).result().toString());
        assertEquals(first.step() + 1, firstReply.step(), "a reply is the next step's");
        closed(run);
    }

    @Test
    public void aReplyOverTheLimitFailsAsTheStoreRefusesIt() {
        Sends adapter = sendsBegun();
        assumeTrue(exchange(adapter) != Exchange.ONE_WAY, "the side sends one way");
        SendPartner partner = partner(adapter);
        SendRun run = build(adapter);
        partner.replyWith(Buffer.buffer("x".repeat(65)));
        Throwable failure = settled(run.send(message("ask"), STEP, sendSettings(), 64, within(Duration.ofSeconds(30)))).cause();
        assertTrue(causes(failure).stream().anyMatch(BodyTooLargeException.class::isInstance), "the store's refusal: " + failure);
        closed(run);
    }

    @Test
    public void eachOfferedRetryConditionIsProvokedAndTheFailureCarriesIt() {
        List<RetryCondition> offered = sendingDescription().send().orElseThrow().retryConditions();
        assumeTrue(!offered.isEmpty(), "the send side offers no retry condition");
        for (RetryCondition condition : offered) {
            Sends adapter = sendsBegun();
            SendPartner partner = partner(adapter);
            SendRun run = scopes.send(adapter, adapter.describe(), CONNECTION, provoke(partner, condition));
            Future<Envelope> sent = settled(dispatched(run, message(condition.name())));
            assertTrue(sent.failed(), "a send that meets '" + condition.name() + "' fails");
            RetryCondition.Met met = causes(sent.cause()).stream().filter(RetryCondition.Met.class::isInstance).map(RetryCondition.Met.class::cast)
                    .findFirst().orElseThrow(() -> new AssertionError("the failure carries no condition met", sent.cause()));
            assertEquals(condition.name(), met.condition(), "the failure carries the condition provoked");
            if (condition.coded()) {
                long code = met.code().orElseThrow(() -> new AssertionError("a coded condition carries its code"));
                assertTrue(code >= condition.min() && code <= condition.max(), "the code " + code + " is within the condition's bounds");
            } else {
                assertTrue(met.code().isEmpty(), "a condition that takes no codes carries none");
            }
            partner.release();
            closed(run);
        }
    }

    @Test
    public void aSendEndsWithOneSentWhereItsSideAllows() {
        Description d = sendingDescription();
        Exchange exchange = d.send().orElseThrow().exchange();
        assumeTrue(exchange != Exchange.REQUEST_REPLY, "the side sends request-reply");
        List<@Nullable Throwable> refused = new CopyOnWriteArrayList<>();
        SendRun run = scopes.send(new Probe(d, (out, use, message) -> {
            if (exchange == Exchange.ONE_WAY) refused.add(message.reply(Headers.empty(), out.props(), out.keys(), body("no reply")).cause());
            Envelope sent = message.sent(Headers.empty().with("x-answer", "sent"), out.props(), out.keys().with("ref", "7"));
            refused.add(thrown(() -> message.sent(out.headers(), out.props(), out.keys())));
            refused.add(message.reply(Headers.empty(), out.props(), out.keys(), body("too late")).cause());
            return Future.succeededFuture(sent);
        }), d, CONNECTION, connectionValues());
        Envelope e = message("one way");
        Envelope outcome = succeeded(dispatched(run, e));
        assertEquals(e.id(), outcome.id());
        assertEquals(e.step(), outcome.step(), "sent is the message itself, not a next step");
        assertEquals(e.body(), outcome.body());
        assertEquals("sent", outcome.headers().get("x-answer"), "with the headers given");
        assertEquals(Optional.of("7"), outcome.key("ref"), "and the keys given");
        assertEquals(exchange == Exchange.ONE_WAY ? 3 : 2, refused.size());
        refused.forEach(t -> assertInstanceOf(IllegalStateException.class, t, "a wrong or a second answer fails"));
        closed(run);
    }

    @Test
    public void aSendEndsWithOneReplyWrittenUnderTheNextKeyOfItsAttemptWhereItsSideAllows() {
        Description d = sendingDescription();
        Exchange exchange = d.send().orElseThrow().exchange();
        assumeTrue(exchange != Exchange.ONE_WAY, "the side sends one way");
        List<@Nullable Throwable> refused = new CopyOnWriteArrayList<>();
        SendRun run = scopes.send(new Probe(d, (out, use, message) -> {
            if (exchange == Exchange.REQUEST_REPLY) refused.add(thrown(() -> message.sent(out.headers(), out.props(), out.keys())));
            Future<Envelope> reply = message.reply(Headers.empty().with("x-answer", "reply"), out.props(), out.keys(), body("the answer"));
            refused.add(message.reply(Headers.empty(), out.props(), out.keys(), body("again")).cause());
            refused.add(thrown(() -> message.sent(out.headers(), out.props(), out.keys())));
            return reply;
        }), d, CONNECTION, connectionValues());
        Envelope e = message("ask").with(Envelope.ATTEMPT, 2);
        Envelope reply = succeeded(dispatched(run, e));
        assertEquals(e.id(), reply.id());
        assertEquals(e.step() + 1, reply.step(), "a reply is the next step's");
        assertEquals(e.nextKey(), reply.body().key(), "written under the next key of its attempt");
        assertEquals("the answer", settled(rt.blobs().read(reply.body().key())).result().toString());
        assertEquals("reply", reply.headers().get("x-answer"), "with the headers given");
        assertEquals(exchange == Exchange.REQUEST_REPLY ? 3 : 2, refused.size());
        refused.forEach(t -> assertInstanceOf(IllegalStateException.class, t, "a wrong or a second answer fails"));
        closed(run);
    }

    @Test
    public void anAnswerAfterTheSendSettledFailsAsDoesAnOutcomeItsDispatchDidNotProduce() {
        Description d = sendingDescription();
        AtomicReference<@Nullable Dispatch> kept = new AtomicReference<>();
        SendRun run = scopes.send(new Probe(d, (out, use, message) -> {
            kept.set(message);
            return Future.succeededFuture(out);
        }), d, CONNECTION, connectionValues());
        Envelope e = message("not produced");
        assertInstanceOf(IllegalStateException.class, settled(dispatched(run, e)).cause(), "an outcome the dispatch did not produce fails the send");
        Dispatch late = Objects.requireNonNull(kept.get());
        assertInstanceOf(IllegalStateException.class, thrown(() -> late.sent(e.headers(), e.props(), e.keys())), "a sent after the send settled fails");
        assertInstanceOf(IllegalStateException.class, late.reply(Headers.empty(), e.props(), e.keys(), body("late")).cause(),
                "a reply after the send settled fails");
        closed(run);
    }

    @Test
    public void thePartClosesOnceAfterItsPrepareSettled() {
        Description d = sendingDescription();
        Promise<Void> preparing = Promise.promise();
        AtomicInteger closes = new AtomicInteger();
        SendRun run = scopes.send(new Probe(d, new Send() {
            @Override public Future<Envelope> send(Envelope out, Use use, Dispatch message) {
                return Future.failedFuture(new IllegalStateException("no sends in this case"));
            }

            @Override public Future<Void> prepare() {
                return preparing.future();
            }

            @Override public Future<Void> close() {
                closes.incrementAndGet();
                return Future.succeededFuture();
            }
        }), d, CONNECTION, connectionValues());
        Future<Void> close = run.close();
        assertFalse(close.isComplete(), "the close waits for the prepare");
        preparing.complete();
        assertTrue(settled(close).succeeded());
        assertEquals(1, closes.get(), "the part is closed once");
    }

    /** A fresh adapter, begun over the case's scope; the case is skipped when it does not receive, or receives in rounds. */
    private Receives begun() {
        return begun(adapter());
    }

    private Receives begun(Adapter adapter) {
        Description d = receiving(adapter.describe());
        assumeTrue(d.receive().orElseThrow().mode() != Mode.ROUNDS, "adapter '" + d.type() + "' receives in rounds");
        adapter.begin(scopes.adapter(adapter, adapter.describe()));
        return (Receives) adapter;
    }

    /** A fresh adapter, begun over the case's scope; the case is skipped when it does not receive in rounds. */
    private Receives roundsBegun() {
        Adapter adapter = adapter();
        Description d = receiving(adapter.describe());
        assumeTrue(d.receive().orElseThrow().mode() == Mode.ROUNDS, "adapter '" + d.type() + "' does not receive in rounds");
        adapter.begin(scopes.adapter(adapter, adapter.describe()));
        return (Receives) adapter;
    }

    /** The description of the adapter under test; the case is skipped when it does not receive, or receives in rounds. */
    private Description listening() {
        Description d = receiving(adapter().describe());
        assumeTrue(d.receive().orElseThrow().mode() != Mode.ROUNDS, "adapter '" + d.type() + "' receives in rounds");
        return d;
    }

    /** Two threads, released together, each calling {@code deliver} on {@code arrival} once; their answers, in thread order. */
    private static List<Future<Ack>> raced(Arrival arrival) throws InterruptedException {
        CountDownLatch together = new CountDownLatch(1);
        List<AtomicReference<Future<Ack>>> answers = List.of(new AtomicReference<>(), new AtomicReference<>());
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            AtomicReference<Future<Ack>> answer = answers.get(i);
            String text = "call " + (i + 1);
            threads.add(Thread.ofPlatform().name("contract-" + text.replace(' ', '-')).start(() -> {
                try {
                    together.await();
                    answer.set(arrival.deliver(Headers.empty(), Props.empty(), body(text)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException thrown) {
                    answer.set(Future.failedFuture(thrown));
                }
            }));
        }
        together.countDown();
        for (Thread t : threads) t.join();
        return answers.stream().map(a -> Objects.requireNonNull(a.get(), "a racing call answered nothing")).toList();
    }

    private static Description receiving(Description d) {
        assumeTrue(d.receive().isPresent(), "adapter '" + d.type() + "' does not receive");
        return d;
    }

    /** A fresh adapter, begun over the case's scope; the case is skipped when it does not send. */
    private Sends sendsBegun() {
        return sendsBegun(adapter());
    }

    private Sends sendsBegun(Adapter adapter) {
        sending(adapter.describe());
        adapter.begin(scopes.adapter(adapter, adapter.describe()));
        return (Sends) adapter;
    }

    /** The description of the adapter under test; the case is skipped when it does not send. */
    private Description sendingDescription() {
        return sending(adapter().describe());
    }

    private static Description sending(Description d) {
        assumeTrue(d.send().isPresent(), "adapter '" + d.type() + "' does not send");
        return d;
    }

    private static Exchange exchange(Sends adapter) {
        return adapter.describe().send().orElseThrow().exchange();
    }

    /** A fresh build of {@code adapter}'s send part for the case's connection. */
    private SendRun build(Sends adapter) {
        return scopes.send(adapter, adapter.describe(), CONNECTION, connectionValues());
    }

    /** One send of {@code e} by the case's step, its time left 30 seconds on the case's clock. */
    private Future<Envelope> dispatched(SendRun run, Envelope e) {
        return run.send(e, STEP, sendSettings(), MAX_BYTES, within(Duration.ofSeconds(30)));
    }

    /** A message of the send cases' flow, its body {@code text}, stored in the case's blob store. */
    private Envelope message(String text) {
        return message(SEND_FLOW, text);
    }

    /** A message of {@code flow}, its body {@code text}, stored in the case's blob store. */
    private Envelope message(String flow, String text) {
        return rt.ingress(flow, Headers.empty(), Buffer.buffer(text));
    }

    /** The time left until {@code time} from now on the case's clock, re-read at each call. */
    private Deadline within(Duration time) {
        Instant until = rt.clock().instant().plus(time);
        return () -> Duration.between(rt.clock().instant(), until);
    }

    private Envelope succeeded(Future<Envelope> sent) {
        Future<Envelope> done = settled(sent);
        if (done.failed()) fail("the send failed", done.cause());
        return done.result();
    }

    private void closed(SendRun run) {
        Future<Void> close = settled(run.close());
        if (close.failed()) fail("the send part did not close cleanly", close.cause());
    }

    /** What {@code call} throws; null when it returns. */
    private static @Nullable Throwable thrown(Runnable call) {
        try {
            call.run();
            return null;
        } catch (RuntimeException failed) {
            return failed;
        }
    }

    private static List<Throwable> causes(@Nullable Throwable failure) {
        List<Throwable> chain = new ArrayList<>();
        for (Throwable t = failure; t != null && !chain.contains(t); t = t.getCause()) chain.add(t);
        return chain;
    }

    private ReceiveRun receive(Receives adapter, Flow flow) {
        return scopes.receive(adapter, adapter.describe(), FLOW, values(), MAX_BYTES, flow::deliver);
    }

    private static ReceiveSide side(Receives adapter) {
        Description d = adapter.describe();
        return d.receive().orElseThrow(() -> new AssertionError("adapter '" + d.type() + "' implements Receives without a receive side"));
    }

    private ReceiveRun started(ReceiveRun run) {
        Future<Void> start = settled(run.start());
        if (start.failed()) fail("the receive part did not start", start.cause());
        return run;
    }

    private void stopped(ReceiveRun run) {
        Future<Void> stop = settled(run.stop());
        if (stop.failed()) fail("the receive part did not stop cleanly", stop.cause());
    }

    /**
     * Waits until {@code f} has completed, either way, for at most {@link #patience()}. When it failed, the phrase its failure
     * says must be one the adapter's description declares, with the same template.
     */
    protected final <T> Future<T> settled(Future<T> f) {
        try {
            f.otherwiseEmpty().await(patience().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException pending) {
            fail("still pending after " + patience() + ": " + f);
        }
        if (f.failed() && scoped != null) DeclaredPhrases.check(scoped, DeclaredPhrases.said(f.cause()));
        return f;
    }

    private void waitFor(java.util.function.BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + patience().toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("not within " + patience() + ": " + what);
            Thread.onSpinWait();
            Thread.yield();
        }
    }

    /** Fails unless {@code f} failed with {@link Refused} {@code BUSY}. */
    private static void busy(Future<?> f, String why) {
        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, f.cause(), why).reason(), why);
    }

    /** The bodies the flow got, sorted. */
    private List<String> bodies(Flow flow) {
        return flow.got.stream().map(e -> settled(rt.blobs().read(e.body().key())).result().toString()).sorted().toList();
    }

    private static ReadStream<Buffer> body(String text) {
        return new ChunkedReadStream(List.of(text));
    }

    private static Presented nothing() {
        return new Presented.Nothing(Presented.Via.of("127.0.0.1", true));
    }

    private static EnumSet<CredentialKind> enumSet(Set<CredentialKind> kinds) {
        return kinds.isEmpty() ? EnumSet.noneOf(CredentialKind.class) : EnumSet.copyOf(kinds);
    }

    /** A credential of {@code kind}, as a caller presents it. */
    protected static Presented presented(CredentialKind kind) {
        Presented.Via via = Presented.Via.of("127.0.0.1", true);
        return switch (kind) {
            case BASIC -> new Presented.Basic("contract-user", "contract-password", via);
            case API_KEY -> new Presented.ApiKey("contract-key", via);
            case OAUTH2 -> new Presented.Bearer("contract-token", via);
            case CERTIFICATE -> new Presented.Certificate(List.<X509Certificate>of(), via);
        };
    }

    /**
     * An adapter of {@code description} whose part's start ends when the case completes the promise it hands over in
     * {@link #starting}, and which counts the part's stops.
     */
    private static final class Held implements Receives {
        final Description description;
        final Promise<Promise<Void>> starting = Promise.promise();
        final AtomicInteger stops = new AtomicInteger();

        Held(Description description) {
            this.description = description;
        }

        @Override public Description describe() { return description; }

        @Override
        public Receive receive(InputScope input) {
            return new Receive.Listener() {
                @Override
                public Future<Void> start() {
                    Promise<Void> ends = Promise.promise();
                    starting.complete(ends);
                    return ends.future();
                }

                @Override
                public Future<Void> stop() {
                    stops.incrementAndGet();
                    return Future.succeededFuture();
                }
            };
        }
    }

    /** {@code adapter}, each of whose parts' deliveries is kept in {@code delivered} as the adapter gets it. */
    private static final class Watched implements Receives {
        final Receives adapter;
        final List<Future<Ack>> delivered;

        Watched(Receives adapter, List<Future<Ack>> delivered) {
            this.adapter = adapter;
            this.delivered = delivered;
        }

        @Override public Description describe() { return adapter.describe(); }

        @Override
        public Receive receive(InputScope input) {
            return adapter.receive(new InputScope() {
                @Override public AdapterScope adapter() { return input.adapter(); }
                @Override public String key() { return input.key(); }
                @Override public String flow() { return input.flow(); }
                @Override public long maxBodyBytes() { return input.maxBodyBytes(); }
                @Override public <T> T get(Field<T> field) { return input.get(field); }
                @Override public <T> @Nullable T find(Field<T> field) { return input.find(field); }
                @Override public void broken(Throwable cause) { input.broken(cause); }
                @Override public Future<Arrival> arrive(Presented presented) { return input.arrive(presented).map(WatchedArrival::new); }
            });
        }

        /** One arrival, its deliveries kept. */
        private final class WatchedArrival implements Arrival {
            private final Arrival arrival;

            WatchedArrival(Arrival arrival) {
                this.arrival = arrival;
            }

            @Override public String messageId() { return arrival.messageId(); }

            @Override public String flow() { return arrival.flow(); }

            @Override
            public Future<Ack> deliver(Headers headers, Props props, ReadStream<Buffer> body) {
                return kept(arrival.deliver(headers, props, body));
            }

            @Override
            public Future<Ack> deliver(Headers headers, Props props, Keys keys, Body body) {
                return kept(arrival.deliver(headers, props, keys, body));
            }

            private Future<Ack> kept(Future<Ack> delivery) {
                delivered.add(delivery);
                return delivery;
            }
        }
    }

    /**
     * The case's scopes, which keep the description the adapter's scope is built with in {@link #scoped}: every case
     * begins the adapter it runs over that scope.
     */
    private final class Declaring implements Scopes {
        final Scopes scopes;

        Declaring(Scopes scopes) { this.scopes = scopes; }

        @Override
        public AdapterScope adapter(Adapter adapter, Description description) {
            scoped = description;
            return scopes.adapter(adapter, description);
        }

        @Override
        public ReceiveRun receive(Receives adapter, Description description, String flow, Map<String, Object> values, long maxBodyBytes,
                                  Function<Envelope, Future<Ack>> delivery) {
            return scopes.receive(adapter, description, flow, values, maxBodyBytes, delivery);
        }

        @Override
        public SendRun send(Sends adapter, Description description, String key, Map<String, Object> connection) {
            return scopes.send(adapter, description, key, connection);
        }

        @Override public InMemoryBlobStore blobs() { return scopes.blobs(); }
    }

    /** The adapter under test, the closes of every send part it built counted in {@link #closes}. */
    private static final class CountedCloses implements Sends {
        final Sends adapter;
        final AtomicInteger closes = new AtomicInteger();

        CountedCloses(Sends adapter) { this.adapter = adapter; }

        @Override public Description describe() { return adapter.describe(); }

        @Override public void begin(AdapterScope scope) { adapter.begin(scope); }

        @Override public Future<Void> end() { return adapter.end(); }

        @Override
        public Send send(ConnectionScope connection) {
            Send part = adapter.send(connection);
            return new Send() {
                @Override public Future<Envelope> send(Envelope out, Use use, Dispatch message) { return part.send(out, use, message); }

                @Override public Future<Void> prepare() { return part.prepare(); }

                @Override public Future<Void> close() {
                    closes.incrementAndGet();
                    return part.close();
                }
            };
        }
    }

    /** An adapter of {@code description} whose every connection's send part is {@code part}. */
    private static final class Probe implements Sends {
        final Description description;
        final Send part;

        Probe(Description description, Send part) {
            this.description = description;
            this.part = part;
        }

        @Override public Description describe() { return description; }

        @Override public Send send(ConnectionScope connection) { return part; }
    }

    /**
     * The adapter under test, its receive parts held: a listener's {@code start} waits for {@link #go} before the adapter's
     * own runs, and {@link #built} counts the parts its {@code receive} returned.
     */
    private static final class HeldStart implements Receives {
        final Receives adapter;
        final Promise<Void> go = Promise.promise();
        final AtomicInteger built = new AtomicInteger();

        HeldStart(Receives adapter) { this.adapter = adapter; }

        @Override public Description describe() { return adapter.describe(); }

        @Override public void begin(AdapterScope scope) { adapter.begin(scope); }

        @Override public Future<Void> end() { return adapter.end(); }

        @Override
        public Receive receive(InputScope input) {
            Receive part = adapter.receive(input);
            built.incrementAndGet();
            if (!(part instanceof Receive.Listener listener)) return part;
            return new Receive.Listener() {
                @Override public Future<Void> start() {   // on the scopes' thread of the start, which may block
                    go.future().await();
                    return listener.start();
                }

                @Override public Future<Void> stop() { return listener.stop(); }
            };
        }
    }

    /** The flow of a case: records each envelope and answers it, as it is set to. */
    private static final class Flow {
        final List<Envelope> got = new CopyOnWriteArrayList<>();
        volatile @Nullable Throwable failing;
        volatile @Nullable Future<Ack> answer;

        Future<Ack> deliver(Envelope in) {
            got.add(in);
            Throwable fails = failing;
            if (fails != null) return Future.failedFuture(fails);
            Future<Ack> given = answer;
            return given != null ? given : Future.succeededFuture(new Ack.Accepted(in.id()));
        }
    }

    /** A body that arrives as the case pushes it. */
    private static final class Trickle implements ReadStream<Buffer> {
        private final Queue<Buffer> waiting = new ArrayDeque<>();
        private @Nullable Handler<Buffer> handler;
        private @Nullable Handler<Void> endHandler;
        private boolean paused;
        private boolean ended;

        synchronized void push(Buffer chunk) {
            waiting.add(chunk);
            drain();
        }

        synchronized void end() {
            ended = true;
            drain();
        }

        private void drain() {
            while (!paused && handler != null && !waiting.isEmpty()) handler.handle(waiting.poll());
            if (!paused && ended && waiting.isEmpty() && endHandler != null) {
                Handler<Void> once = endHandler;
                endHandler = null;
                once.handle(null);
            }
        }

        @Override public synchronized Trickle exceptionHandler(@Nullable Handler<Throwable> h) { return this; }

        @Override public synchronized Trickle handler(@Nullable Handler<Buffer> h) {
            handler = h;
            drain();
            return this;
        }

        @Override public synchronized Trickle pause() {
            paused = true;
            return this;
        }

        @Override public synchronized Trickle resume() {
            paused = false;
            drain();
            return this;
        }

        @Override public synchronized Trickle fetch(long amount) {
            return resume();
        }

        @Override public synchronized Trickle endHandler(@Nullable Handler<Void> h) {
            endHandler = h;
            drain();
            return this;
        }
    }
}
