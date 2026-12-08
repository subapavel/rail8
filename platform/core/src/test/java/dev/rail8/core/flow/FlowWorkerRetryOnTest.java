package dev.rail8.core.flow;

import dev.rail8.api.Envelope;
import dev.rail8.api.Fault;
import dev.rail8.api.NackException;
import dev.rail8.api.adapter.RetryCondition;
import dev.rail8.core.dlq.Parked;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static dev.rail8.core.flow.FlowWorkerRetryTest.REWRITE;
import static dev.rail8.core.flow.FlowWorkerRetryTest.retries;
import static dev.rail8.core.flow.FlowWorkerTest.NO_FILES;
import static dev.rail8.core.flow.FlowWorkerTest.until;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A send step's {@code retryOn} decides, for a failure that carries the retry condition it met, whether the step is tried again
 * in place and whether the message runs again later: a failure that meets a listed condition (with a listed code where the
 * condition takes codes) is retried as any other, one that meets no listed condition is final — no try in place, no later run,
 * parked at once. A failure that carries no condition, and every failure of a step without {@code retryOn}, keeps the rules a
 * step had before: an HTTP 404 is tried again in place and run again later.
 *
 * <p>The flows are at-least-once, one retry in place a second apart and one later run a minute apart, so a message is sent at
 * most four times; the partner's adapter type {@code mock} offers {@code connection} and {@code status}, the latter with the
 * codes 100 to 599, as the http adapter does. The fake clock drives every wait.
 */
@Timeout(60)
class FlowWorkerRetryOnTest {

    static final Duration IN_PLACE = Duration.ofSeconds(1);
    static final Duration LATER = Duration.ofMinutes(1);
    static final List<RetryCondition> OFFERED = List.of(RetryCondition.of("connection", "Connection failed").byDefault(),
            RetryCondition.coded("status", "Status code", 100, 599).byDefault("429,500-599"));
    /** The list a step's editor writes by default: every condition its adapter offers by default, with its default codes. */
    static final List<Map<String, Object>> DEFAULTS = List.of(Map.of("on", "connection"), Map.of("on", "status", "codes", "429,500-599"));

    /** The failure an answer of {@code status} meets, as the http adapter's carries it. */
    static final class Status extends RuntimeException implements Fault, RetryCondition.Met {
        private final int status;

        Status(int status) {
            super("HTTP " + status + " from partner");
            this.status = status;
        }

        @Override public Kind kind() { return Kind.DOWNSTREAM; }

        @Override public String condition() { return "status"; }

        @Override public OptionalLong code() { return OptionalLong.of(status); }
    }

    /** A 404 as the http adapter fails with it: the status itself. */
    static Throwable notFound() {
        return new Status(404);
    }

    /** A 503 as the http adapter fails with it: a retryable Nack that carries the status. */
    static Throwable unavailable() {
        return new NackException("HTTP 503 from partner", true).initCause(new Status(503));
    }

    /** A send step to the partner, tried again in place, with {@code retryOn} unless null. */
    static Map<String, Object> to(List<Map<String, Object>> retryOn) {
        Map<String, Object> step = new HashMap<>(Map.of("type", "to", "id", TestIds.next(), "name", "partner", "endpoint", "partner", "retryable", true));
        if (retryOn != null) step.put("retryOn", retryOn);
        return step;
    }

    static FlowDefinition flow(Map<String, Object> to) {
        Map<String, Object> doc = FlowWorkerRetryTest.flow(retries(1, "1m"), List.of(REWRITE, to));
        doc.put("retry", Map.of("attempts", 1, "initial", "1s", "max", "1s"));
        return FlowDefinition.from(doc);
    }

    final FlowWorkerRetryTest.World w = new FlowWorkerRetryTest.World();

    @AfterEach
    void tearDown() {
        w.close();
    }

    FlowBuilder builder() {
        return w.builder().retryConditions(type -> type.equals("mock") ? OFFERED : List.of());
    }

    /** Waits for send {@code n}, then lets the retry in place that follows it run once its pause is set. */
    void sentThenRetriedInPlace(int n) {
        until(() -> w.partner.sent().size() >= n, () -> n + " sends: " + w.partner.sent().size());
        until(() -> w.rt.timer().pending() > 0 && w.rt.timer().nextDelay().compareTo(IN_PLACE) <= 0, () -> "the pause in place is set");
        w.rt.clock().advance(IN_PLACE);
    }

    /** The single DLQ row: the message {@code in}, parked after {@code attempt} runs. */
    void parked(Envelope in, int attempt) {
        until(() -> !w.dlq().isEmpty(), () -> "parked: " + w.dlq() + ", defers " + w.queue.deferCalls());
        List<Parked> all = w.dlq();
        assertEquals(1, all.size(), "one DLQ row: " + all);
        assertEquals(in.id(), all.get(0).messageId());
        assertEquals(Optional.of(attempt), all.get(0).props().get(Envelope.ATTEMPT), "parked after attempt " + attempt);
    }

    /** Sends 1 and 2 in the first run, 3 and 4 in the run a minute later, then the park after two runs. */
    void retriedToTheBound(FlowWorker worker, Envelope in) throws Exception {
        sentThenRetriedInPlace(1);
        w.sent(worker, 2);
        assertEquals(1, w.queue.deferCalls().size(), "run again later: " + w.queue.deferCalls());
        w.rt.clock().advance(LATER);   // the worker's own wake runs it
        sentThenRetriedInPlace(3);
        w.sent(worker, 4);
        parked(in, 2);
    }

    /** One send, nothing tried again in place or later, parked after the first run. */
    void finalAtOnce(FlowWorker worker, Envelope in) throws Exception {
        parked(in, 1);
        w.settled(worker);
        assertEquals(1, w.partner.sent().size(), "sent once, not tried again in place");
        assertEquals(List.of(), w.queue.deferCalls(), "not run again later");
        w.rt.clock().advance(Duration.ofHours(1));
        assertEquals(0, worker.poll().await(5, SECONDS), "nothing left to run");
        assertEquals(1, w.partner.sent().size());
    }

    @Test
    void aFourOhFourUnderTheDefaultListIsFinal() throws Exception {
        w.partner.failNext(4, FlowWorkerRetryOnTest::notFound);
        FlowBuilder b = builder();
        FlowDefinition def = flow(to(DEFAULTS));
        FlowWorker worker = w.started(b, def, "n1");
        finalAtOnce(worker, w.accept(b.delivery(def, NO_FILES)));
    }

    @Test
    void aFiveOhThreeUnderTheDefaultListIsRetriedToTheBound() throws Exception {
        w.partner.failNext(4, FlowWorkerRetryOnTest::unavailable);
        FlowBuilder b = builder();
        FlowDefinition def = flow(to(DEFAULTS));
        FlowWorker worker = w.started(b, def, "n1");
        retriedToTheBound(worker, w.accept(b.delivery(def, NO_FILES)));
    }

    @Test
    void anEmptyListMakesAFiveOhThreeFinal() throws Exception {
        w.partner.failNext(4, FlowWorkerRetryOnTest::unavailable);
        FlowBuilder b = builder();
        FlowDefinition def = flow(to(List.of()));
        FlowWorker worker = w.started(b, def, "n1");
        finalAtOnce(worker, w.accept(b.delivery(def, NO_FILES)));
    }

    @Test
    void aFailureThatCarriesNoConditionKeepsTodaysRules() throws Exception {
        w.partner.failNext(4, () -> new NackException("partner down", true));
        FlowBuilder b = builder();
        FlowDefinition def = flow(to(DEFAULTS));
        FlowWorker worker = w.started(b, def, "n1");
        retriedToTheBound(worker, w.accept(b.delivery(def, NO_FILES)));
    }

    /** As before: a final Nack is tried again in place, and not run again later. */
    @Test
    void aFinalNackThatCarriesNoConditionKeepsTodaysRules() throws Exception {
        w.partner.failNext(4, () -> new NackException("refused", false));
        FlowBuilder b = builder();
        FlowDefinition def = flow(to(DEFAULTS));
        FlowWorker worker = w.started(b, def, "n1");
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        sentThenRetriedInPlace(1);
        parked(in, 1);
        w.settled(worker);
        assertEquals(2, w.partner.sent().size(), "tried again in place");
        assertEquals(List.of(), w.queue.deferCalls(), "not run again later");
    }

    @Test
    void aStepWithoutRetryOnTriesAFourOhFourAgainInPlaceAndLater() throws Exception {
        w.partner.failNext(4, FlowWorkerRetryOnTest::notFound);
        FlowBuilder b = builder();
        FlowDefinition def = flow(to(null));
        FlowWorker worker = w.started(b, def, "n1");
        retriedToTheBound(worker, w.accept(b.delivery(def, NO_FILES)));
    }
}
