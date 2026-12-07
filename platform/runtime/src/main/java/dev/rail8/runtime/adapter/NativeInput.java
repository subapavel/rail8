package dev.rail8.runtime.adapter;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.BlobStore;
import dev.rail8.api.Body;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.IdGenerator;
import dev.rail8.api.Keys;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.Views;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * The node's scope of one input, for one build of its receive part (one generation), and the gate of its messages.
 *
 * <p>{@link #arrive} admits every caller, as the node's entry does today, and hands out an {@link Arrival}: one object per
 * message, which carries the one atomic state of its delivery. Its {@code deliver} mints the message's id, streams the body
 * into the blob store, builds the envelope and runs the flow's delivery on a virtual thread of its own, completing on the
 * caller's context with the flow's {@link Ack}: the same work a component's consumer did, done once by the node.
 *
 * <p>The generation is live until {@link #stop()}: from then on {@code arrive} and {@code deliver} are refused with
 * {@link Refused} {@code BUSY}, and a body stored after it is not handed to the flow: it is never made durable, and retention
 * removes it. {@link #stop()} completes once the caller of every message handed to the flow has its {@link Ack}. An input
 * that receives on one node at a time is refused as well while its gate is closed ({@link #gate}): closed until the node
 * sets it.
 *
 * <p>An input of a flow an install brings is born shut: until the install opens the flow, {@code arrive} and {@code deliver} are
 * refused {@code BUSY} as while stopping, and nothing reaches the flow. A shut input asks its opening at each arrival and turns
 * open for good once it answers true; an open one reads only its state, as it reads whether it stops. A stop ends either.
 *
 * <p>An input in {@code ROUNDS} takes an arrival only while a round is open ({@link #open}) and that round's window is open.
 * Each arrival belongs to its round, under the round's holding: its {@code deliver} is refused once the round is closed, but not
 * when only the window closed, and the round's close waits for every delivery that passed, its body still streaming included.
 */
final class NativeInput implements InputScope {

    /** The refusal while the input does not take messages: it carries no stack trace, so one serves every call. */
    static final Refused BUSY = new Refused(Refused.Reason.BUSY, Optional.of(Duration.ofSeconds(1)));

    private static final int OPEN = 0;
    private static final int SHUT = 1;
    private static final int STOPPING = 2;
    private static final AtomicIntegerFieldUpdater<NativeInput> STATE = AtomicIntegerFieldUpdater.newUpdater(NativeInput.class, "state");

    private final AdapterScope adapter;
    private final String key;
    private final String flow;
    private final long maxBodyBytes;
    private final Map<String, Object> values;
    private final Set<CredentialKind> kinds;
    private final Function<Envelope, Future<Ack>> delivery;
    private final BlobStore blobs;
    private final IdGenerator ids;
    private final String threadName;

    private final Promise<Void> broken = Promise.promise();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final Promise<Void> drained = Promise.promise();
    /** Whether the generation takes messages: {@link #OPEN}, {@link #SHUT} until its flow opens, or {@link #STOPPING} for good. */
    private volatile int state;
    /** Whether the install opened the flow; asked only while the input is shut. */
    private final BooleanSupplier opened;
    /** Whether a new message of an exclusive input may enter, besides the generation being live: closed until the node sets it. */
    private volatile BooleanSupplier gate;
    /** Whether the input receives on one node at a time; one that does not never asks its gate. */
    private final boolean exclusive;
    /** Whether the input works in rounds: it takes an arrival only within a round. */
    private final boolean rounds;
    /** The round open now, for an input in rounds; null between rounds. */
    private final AtomicReference<@Nullable OpenRound> current = new AtomicReference<>();

    /**
     * @param values   the value of each field of either form that serves in and is set, defaults filled in, a secret field's as
     *                 its handle, a whole number as a {@link Long}
     * @param kinds    the kinds of credential the receive side presents
     * @param delivery the flow's delivery: the envelope of one message to its {@link Ack}
     * @param mode     the side's mode: an input that does not listen takes messages only while its {@link #gate} is open, and
     *                 one in rounds only within a round
     * @param opened   whether the flow is open: the input is shut, taking nothing, until it answers true
     */
    NativeInput(AdapterScope adapter, String key, String flow, long maxBodyBytes, Map<String, Object> values, Set<CredentialKind> kinds,
                   Function<Envelope, Future<Ack>> delivery, BlobStore blobs, IdGenerator ids, Mode mode, BooleanSupplier opened) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.key = Objects.requireNonNull(key, "key");
        this.flow = Objects.requireNonNull(flow, "flow");
        if (maxBodyBytes < 1) throw new IllegalArgumentException("maxBodyBytes must be at least 1, was " + maxBodyBytes);
        this.maxBodyBytes = maxBodyBytes;
        this.values = Map.copyOf(values);
        this.kinds = Set.copyOf(kinds);
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.blobs = Objects.requireNonNull(blobs, "blobs");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.exclusive = Objects.requireNonNull(mode, "mode") != Mode.LISTENS;
        this.rounds = mode == Mode.ROUNDS;
        this.gate = () -> false;
        this.opened = Objects.requireNonNull(opened, "opened");
        this.state = SHUT;
        this.threadName = "rail8-in-" + flow;
    }

    @Override public AdapterScope adapter() { return adapter; }

    @Override public String key() { return key; }

    @Override public String flow() { return flow; }

    @Override public long maxBodyBytes() { return maxBodyBytes; }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Field<T> field) {
        if (!field.alwaysSet()) {
            throw new IllegalStateException("field '" + field.name() + "' may be unset: read it with find");
        }
        T value = find(field);
        if (value == null) throw new IllegalStateException("field '" + field.name() + "' is not a field of this input");
        return value;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T find(Field<T> field) {
        if (!field.serves(Direction.IN)) throw new IllegalStateException("field '" + field.name() + "' does not serve the in direction");
        return (T) values.get(field.name());
    }

    @Override
    public void broken(Throwable cause) {
        Objects.requireNonNull(cause, "cause");
        if (state != STOPPING) broken.tryFail(cause);
    }

    /** Fails once the part reported a break; never succeeds. */
    Future<Void> breaks() {
        return broken.future();
    }

    /** From now on a new message enters only while {@code open} answers true, and the generation is live. */
    void gate(BooleanSupplier open) {
        gate = Objects.requireNonNull(open, "open");
    }

    /** Whether the input works in rounds. */
    boolean rounds() {
        return rounds;
    }

    /**
     * Opens a round of {@code part} whose arrivals are taken while {@code window} answers true; see {@link RoundsInput#open}.
     *
     * @throws IllegalStateException when the input does not work in rounds, or a round is open already
     */
    RoundsInput.Round open(Receive.Rounds part, BooleanSupplier window) {
        if (!rounds) throw new IllegalStateException("the input of flow '" + flow + "' does not work in rounds");
        OpenRound round = new OpenRound(Objects.requireNonNull(part, "part"), Objects.requireNonNull(window, "window"));
        if (!current.compareAndSet(null, round)) throw new IllegalStateException("a round of flow '" + flow + "' is open already");
        return round;
    }

    /** Whether a new message may enter now: the generation is live and open, and the gate is open. */
    private boolean takes() {
        return live() && (!exclusive || gate.getAsBoolean());
    }

    /**
     * Whether the generation is live and open: one read of its state while open; while shut, its opening is asked, and once it
     * answers true the input turns open for good, unless a stop came first.
     */
    private boolean live() {
        int now = state;
        if (now == OPEN) return true;
        if (now == STOPPING || !opened.getAsBoolean()) return false;
        return STATE.compareAndSet(this, SHUT, OPEN) || state == OPEN;
    }

    /**
     * Whether a delivery of an arrival of {@code round} (null: of no round) that passed its first check may reach the flow now: a
     * delivery of a round is counted from that check, so the round's holding is held until it has its {@code Ack}.
     */
    private boolean takes(@Nullable OpenRound round) {
        return round == null ? takes() : round.live();
    }

    @Override
    public Future<Arrival> arrive(Presented presented) {
        Objects.requireNonNull(presented, "presented");
        if (!(presented instanceof Presented.Nothing) && !kinds.contains(kind(presented))) {
            return Future.failedFuture(new IllegalStateException("the input presents no " + kind(presented) + ": its description declares "
                    + kinds.stream().sorted().toList()));
        }
        if (rounds) {
            OpenRound round = current.get();
            if (round == null || !round.admits()) return Future.failedFuture(BUSY);
            round.found.increment();
            return Future.succeededFuture(new NativeArrival(round));
        }
        if (!takes()) return Future.failedFuture(BUSY);
        return Future.succeededFuture(new NativeArrival(null));
    }

    private static CredentialKind kind(Presented presented) {
        return switch (presented) {
            case Presented.Basic b -> CredentialKind.BASIC;
            case Presented.ApiKey k -> CredentialKind.API_KEY;
            case Presented.Certificate c -> CredentialKind.CERTIFICATE;
            case Presented.Bearer b -> CredentialKind.OAUTH2;
            case Presented.Nothing n -> throw new IllegalArgumentException("nothing presented has no kind");
        };
    }

    /**
     * Takes no new message from now on, and completes once the caller of every message handed to the flow has its {@link Ack}.
     * Called once.
     */
    Future<Void> stop() {
        state = STOPPING;
        if (inFlight.get() == 0) drained.tryComplete();
        return drained.future();
    }

    /** Counts a message of {@code round} that may reach the flow; false, counting nothing, once its delivery may not go on. */
    private boolean enter(@Nullable OpenRound round) {
        inFlight.incrementAndGet();
        if (takes(round)) return true;
        leave();
        return false;
    }

    private void leave() {
        if (inFlight.decrementAndGet() == 0 && state == STOPPING) drained.tryComplete();
    }

    /**
     * One round of the part: its window, its holding until {@link #close}, and the deliveries that passed and have no {@code Ack}
     * yet, each counted from its first check until its {@code Ack}.
     */
    private final class OpenRound implements RoundsInput.Round {

        private final Receive.Rounds part;
        private final BooleanSupplier window;
        private final LongAdder found = new LongAdder();
        private final LongAdder delivered = new LongAdder();
        private final AtomicInteger pending = new AtomicInteger();
        private final Promise<Void> settled = Promise.promise();
        /** Set by the close: the round's holding counts as released. */
        private volatile boolean closed;

        OpenRound(Receive.Rounds part, BooleanSupplier window) {
            this.part = part;
            this.window = window;
        }

        /** Whether an arrival may be taken now. */
        boolean admits() {
            return holds() && window.getAsBoolean();
        }

        /** Whether a delivery of the round may begin now: its holding is held, the generation is live and the gate is open. */
        boolean holds() {
            return !closed && live();
        }

        /** Whether the generation is live and the gate is open. */
        boolean live() {
            return NativeInput.this.live() && gate.getAsBoolean();
        }

        /** Counts a delivery that may go on; false, counting nothing, when it may not. */
        boolean enter() {
            pending.incrementAndGet();
            if (holds()) return true;
            leave();
            return false;
        }

        void leave() {
            if (pending.decrementAndGet() == 0 && closed) settled.tryComplete();
        }

        /** {@code answer}, once completed, uncounted, an {@code Accepted} or {@code Reply} counted as delivered. */
        Future<Ack> counted(Future<Ack> answer) {
            return answer.andThen(done -> {
                if (done.succeeded() && (done.result() instanceof Ack.Accepted || done.result() instanceof Ack.Reply)) delivered.increment();
                leave();
            });
        }

        @Override public void run() throws Exception {
            part.round();
        }

        @Override public Future<Void> close() {
            closed = true;
            current.compareAndSet(this, null);
            if (pending.get() == 0) settled.tryComplete();
            return settled.future();
        }

        @Override public long found() {
            return found.sum();
        }

        @Override public long delivered() {
            return delivered.sum();
        }
    }

    /** One message of this generation, of {@code round} when the input works in rounds. */
    private final class NativeArrival implements Arrival {

        private static final AtomicIntegerFieldUpdater<NativeArrival> TAKEN = AtomicIntegerFieldUpdater.newUpdater(NativeArrival.class, "taken");

        @SuppressWarnings("unused")   // through TAKEN
        private volatile int taken;
        private volatile @Nullable String id;
        private final @Nullable OpenRound round;

        NativeArrival(@Nullable OpenRound round) {
            this.round = round;
        }

        @Override
        public String messageId() {
            String mine = id;
            if (mine != null) return mine;
            synchronized (this) {
                if (id == null) id = ids.next();
                return Objects.requireNonNull(id);
            }
        }

        @Override
        public String flow() {
            return flow;
        }

        @Override
        public Future<Ack> deliver(Headers headers, Props props, ReadStream<Buffer> body) {
            Objects.requireNonNull(headers, "headers");
            Objects.requireNonNull(props, "props");
            Objects.requireNonNull(body, "body");
            if (!TAKEN.compareAndSet(this, 0, 1)) return Future.failedFuture(new IllegalStateException("an arrival delivers once"));
            if (round != null) return round.enter() ? round.counted(stream(headers, props, body)) : Future.failedFuture(BUSY);
            if (!takes()) return Future.failedFuture(BUSY);
            return stream(headers, props, body);
        }

        /** Streams {@code body} into the blob store, then hands the message to the flow. */
        private Future<Ack> stream(Headers headers, Props props, ReadStream<Buffer> body) {
            String messageId = messageId();
            Context context = Vertx.currentContext();
            Promise<Ack> answer = Promise.promise();
            Future<Body> writing;
            try {
                writing = blobs.write(BlobKey.body(messageId, 0), body, maxBodyBytes);
            } catch (RuntimeException e) {
                return Future.failedFuture(new BodyNotTaken(e));
            }
            writing.onComplete(written -> {
                if (written.failed()) complete(context, answer, Future.failedFuture(new BodyNotTaken(written.cause())));
                else run(new Envelope(messageId, flow, 0, headers, props, Keys.empty(), written.result(), Map.of(), new Views()), context, answer);
            });
            return answer.future();
        }

        @Override
        public Future<Ack> deliver(Headers headers, Props props, Keys keys, Body body) {
            Objects.requireNonNull(headers, "headers");
            Objects.requireNonNull(props, "props");
            Objects.requireNonNull(keys, "keys");
            Objects.requireNonNull(body, "body");
            if (!TAKEN.compareAndSet(this, 0, 1)) return Future.failedFuture(new IllegalStateException("an arrival delivers once"));
            if (round == null ? !takes() : !round.enter()) return Future.failedFuture(BUSY);
            Promise<Ack> answer = Promise.promise();
            if (body.store() != blobs) {
                answer.fail(new BodyNotTaken(new IllegalArgumentException("the body " + body.key() + " is not in the node's blob store")));
            } else if (body.size() > maxBodyBytes) {
                answer.fail(new BodyNotTaken(new BodyTooLargeException(body.key(), body.size(), maxBodyBytes)));
            } else {
                run(new Envelope(messageId(), flow, 0, headers, props, keys, body, Map.of(), new Views()), Vertx.currentContext(), answer);
            }
            return round == null ? answer.future() : round.counted(answer.future());
        }

        /**
         * Hands {@code in} to the flow on a virtual thread of its own, unless the generation stopped meanwhile, and completes
         * {@code answer} on {@code context}; the message counts as handed to the flow until then, so the drain waits for it.
         */
        private void run(Envelope in, @Nullable Context context, Promise<Ack> answer) {
            if (!enter(round)) {
                complete(context, answer, Future.failedFuture(BUSY));
                return;
            }
            Thread.ofVirtual().name(threadName).start(() -> Future.<Ack>future(flowRun -> delivery.apply(in).onComplete(flowRun))
                    .onComplete(done -> complete(context, answer, done, NativeInput.this::leave)));
        }
    }

    /**
     * Completes {@code answer} with {@code result} on {@code context}, the caller's, or where it is when the caller had none.
     * It asks no thread for its context: on the flow's virtual thread that would build the thread's locals for each message.
     */
    private static void complete(@Nullable Context context, Promise<Ack> answer, AsyncResult<Ack> result) {
        complete(context, answer, result, () -> { });
    }

    /** Completes {@code answer} with {@code result} as {@link #complete(Context, Promise, AsyncResult)} does, then runs {@code then}. */
    private static void complete(@Nullable Context context, Promise<Ack> answer, AsyncResult<Ack> result, Runnable then) {
        if (context == null) {
            handOver(answer, result, then);
        } else {
            context.runOnContext(v -> handOver(answer, result, then));
        }
    }

    private static void handOver(Promise<Ack> answer, AsyncResult<Ack> result, Runnable then) {
        try {
            answer.handle(result);
        } finally {
            then.run();
        }
    }
}
