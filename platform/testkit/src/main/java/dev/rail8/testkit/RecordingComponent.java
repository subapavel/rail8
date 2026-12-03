package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.Call;
import dev.rail8.api.Component;
import dev.rail8.api.Connection;
import dev.rail8.api.Consumer;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Deadline;
import dev.rail8.api.Entry;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Inbound;
import dev.rail8.api.NackException;
import dev.rail8.api.Outbound;
import dev.rail8.api.Presented;
import dev.rail8.api.Producer;
import dev.rail8.api.Refused;
import dev.rail8.api.Timer;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import io.vertx.core.Future;
import io.vertx.core.Promise;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The mock binding of a scheme for flow tests (a flow file is byte-identical everywhere, the
 * mocks live next to it). Its forms describe nothing and both directions reach a connection, so the node hands every
 * consumer and producer a {@link Connection} whose key is the endpoint's id; everything here is keyed by that key. A
 * producer records every envelope it is sent, per connection, and answers: with the reply of the consumer running on that
 * same connection (the loopback of the contract suite), else
 * with {@link #replyWith(Function)} (identity by default), or with the next failure queued by
 * {@link #failNext(int, Supplier)} — the way a test plays "partner down" for a retry. Each delivery calls a consumer's handler
 * on a virtual thread of its own; a consumer's {@code stop()} completes once the answers its handler handed out have
 * completed. Health is up while a consumer runs. The consumer's handler receives the envelope with its
 * {@link Envelope#H_MESSAGE_ID} ({@link Envelope#withOutboundId()}); {@link #sent()} records it as it was given. A bounded send
 * ({@code send(e, call, d)}) with no time left is refused with a retryable {@link NackException}, not recorded; one built with a
 * {@link Timer} is cut there — the same failure — when its deadline, re-read at each firing, has run out. It declares the
 * kinds of credential its real component reads ({@link #reading}); a consumer built with an entry
 * ({@link #consumer(Inbound, Entry)}) enters each message with what its headers present ({@link FakeEntry#presented}), and a
 * refused one fails its sender's send with a {@link NackException} that carries the refusal's code. Standing in for an
 * adapter on the node's HTTP port (it reads {@link HttpIngress#READS}), every consumer hands a message on as that port hands
 * a request's head on: without the {@link HttpIngress#PROOF_HEADERS} and with the {@link HttpIngress#PLATFORM_COOKIES} cut
 * ({@link FakeEntry#head}). Passes
 * {@link ComponentContract}.
 *
 * @since 0.1
 */
public final class RecordingComponent implements Component {

    private final String scheme;
    private final Timer timer;   // null: a bounded send is never cut
    private final List<Envelope> sent = new CopyOnWriteArrayList<>();
    private final Map<String, List<Envelope>> sentTo = new ConcurrentHashMap<>();
    private final ConcurrentLinkedDeque<Supplier<? extends Throwable>> failures = new ConcurrentLinkedDeque<>();
    private final AtomicInteger producersBuilt = new AtomicInteger();
    private volatile Function<Envelope, Envelope> reply = e -> e;
    private final Map<String, Function<Envelope, Future<Ack>>> handlers = new ConcurrentHashMap<>();   // by connection key
    // record and take are one step: a send takes its hold and is recorded under this lock, so a visible send has
    // taken its hold and holds are taken in the order sends are recorded; no caller code runs under it
    private final Object recordAndTake = new Object();
    private final ArrayDeque<CountDownLatch> holds = new ArrayDeque<>();   // guarded by recordAndTake
    private final List<Waiter> waiters = new CopyOnWriteArrayList<>();
    private volatile Runnable afterSendVisible;   // null: none; a test seam
    private volatile Set<CredentialKind> reads = Set.of();

    public RecordingComponent(String scheme) {
        this.scheme = Objects.requireNonNull(scheme, "scheme");
        this.timer = null;
    }

    /** One whose bounded sends ({@code send(e, call, d)}) are cut on {@code timer} once their deadline, re-read there, has run out. */
    public RecordingComponent(String scheme, Timer timer) {
        this.scheme = Objects.requireNonNull(scheme, "scheme");
        this.timer = Objects.requireNonNull(timer, "timer");
    }

    /** Declares {@code kinds}, the kinds of credential the real component reads, as this mock's {@link #reads()}. */
    public RecordingComponent reading(Set<CredentialKind> kinds) {
        this.reads = Set.copyOf(kinds);
        return this;
    }

    @Override public Set<CredentialKind> reads() { return reads; }

    /** What the producers were sent, in order. */
    public List<Envelope> sent() { return List.copyOf(sent); }

    /** What the producers of the connection {@code key} were sent, in order. */
    public List<Envelope> sentTo(String key) { return List.copyOf(sentTo.getOrDefault(key, List.of())); }

    /** Producers built so far, across connections. */
    public int producersBuilt() { return producersBuilt.get(); }

    /** The reply a send gets while no consumer runs; the function sees the envelope as sent. */
    public RecordingComponent replyWith(Function<Envelope, Envelope> reply) {
        this.reply = Objects.requireNonNull(reply, "reply");
        return this;
    }

    /** The next {@code times} sends fail with a fresh exception from {@code failure}, before any reply. */
    public RecordingComponent failNext(int times, Supplier<? extends Throwable> failure) {
        Objects.requireNonNull(failure, "failure");
        if (times < 0) throw new IllegalArgumentException("times must not be negative, was " + times);
        for (int i = 0; i < times; i++) failures.addLast(failure);
        return this;
    }

    /** Failures queued and not yet used. */
    public int failuresLeft() { return failures.size(); }

    /**
     * The next {@code times} sends are recorded at once (they count for {@link #awaitSent(int)}) and answered only after
     * the returned latch is counted down — the way a test holds a message "at the partner". The send's future is pending
     * meanwhile; no thread of the caller waits. A queued {@link #failNext} failure applies after the release. Holds are
     * taken in the order the sends are recorded; a send that is visible (to {@link #awaitSent(int)}, {@link #sent()},
     * {@link #sentTo(String)}) has already taken its hold, so a hold armed after a send was seen waits for the next send.
     * Holds are one FIFO across every producer and connection of this component, not keyed by connection.
     */
    public CountDownLatch holdNext(int times) {
        if (times < 0) throw new IllegalArgumentException("times must not be negative, was " + times);
        CountDownLatch release = new CountDownLatch(1);
        // ArrayDeque is not thread-safe: the lock excludes a concurrent take that could lose or corrupt elements, and
        // publishes the armed hold to the sending thread
        synchronized (recordAndTake) {
            for (int i = 0; i < times; i++) holds.addLast(release);
        }
        return release;
    }

    /**
     * Runs {@code hook} on the sending thread after each send is recorded, counted for {@link #awaitSent(int)} and has
     * taken its hold, before {@code send} returns, with no lock held; {@code null} = none (the default). A test seam.
     */
    void afterSendVisible(Runnable hook) { this.afterSendVisible = hook; }

    /**
     * Waits until at least {@code n} envelopes have been sent, across connections, on a latch counted down by the sends
     * (never a sleep). Bounded by {@link #AWAIT_BOUND}: an {@link IllegalStateException} names how many arrived.
     */
    public void awaitSent(int n) {
        awaitSent(n, AWAIT_BOUND);
    }

    /** {@link #awaitSent(int)} bounded by {@code bound} instead of {@link #AWAIT_BOUND}. */
    public void awaitSent(int n, Duration bound) {
        Objects.requireNonNull(bound, "bound");
        Waiter w = new Waiter(n, new CountDownLatch(1));
        waiters.add(w);
        try {
            if (sent.size() >= n) w.latch().countDown();
            if (!w.latch().await(bound.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException(sent.size() + " of " + n + " sends arrived within " + bound);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for " + n + " sends, " + sent.size() + " arrived", interrupted);
        } finally {
            waiters.remove(w);
        }
    }

    /** How long {@link #awaitSent(int)} waits at most. */
    public static final Duration AWAIT_BOUND = Duration.ofSeconds(10);

    private record Waiter(int count, CountDownLatch latch) {}

    @Override public String scheme() { return scheme; }

    /** No form describes a field; both directions reach a connection. */
    public static final Forms FORMS = new Forms(Settings.NONE, Settings.NONE, Map.of(Direction.IN, Forms.Reach.CONNECTION, Direction.OUT, Forms.Reach.CONNECTION));

    /** The body limit of {@link #inbound(String)} and the reply limit of {@link #CALL}. */
    public static final long MAX_BYTES = 64L * 1024 * 1024;

    /** A call of the flow {@code test}, step {@code send}, with no settings and a reply limit of {@link #MAX_BYTES}. */
    public static final Call CALL = new Call("test", "send", Map.of(), MAX_BYTES, Optional.empty());

    /** What a consumer of the connection {@code key} is built for: the flow {@code test}, no settings, {@link #MAX_BYTES}. */
    public static Inbound inbound(String key) {
        return new Inbound("test", Optional.of(new Connection(key, Map.of(), Map.of())), Map.of(), MAX_BYTES);
    }

    /** What a producer of the connection {@code key} is built for. */
    public static Outbound outbound(String key) {
        return new Outbound(Optional.of(new Connection(key, Map.of(), Map.of())));
    }

    @Override public Forms forms() { return FORMS; }

    /**
     * A consumer that hands each message on; standing in for an adapter on the node's HTTP port ({@link #reads()} is
     * {@link HttpIngress#READS}), as that port hands a request's head on ({@link FakeEntry#head}).
     *
     * @throws IllegalArgumentException when {@code in} holds no connection: both directions reach one
     */
    @Override
    public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> h) {
        Objects.requireNonNull(h, "handler");
        String key = keyOf(in.connection(), "in");
        Drain drain = new Drain();
        return consumer(key, drain, e -> drain.deliver(h, onThePort() ? withHead(e, FakeEntry.head(e.headers())) : e));
    }

    /**
     * A consumer that enters each message through {@code entry} with what its headers present ({@link FakeEntry#presented}),
     * and hands it on as a message of {@code in}'s flow; standing in for an adapter on the node's HTTP port ({@link #reads()}
     * is {@link HttpIngress#READS}), as that port hands a request's head on ({@link FakeEntry#head}). A refused one fails its
     * sender's send with a {@link NackException} that carries the refusal's code and text, retryable when it waits.
     *
     * @throws IllegalArgumentException when {@code in} holds no connection: both directions reach one
     */
    @Override
    public Consumer consumer(Inbound in, Entry entry) {
        Objects.requireNonNull(entry, "entry");
        String key = keyOf(in.connection(), "in");
        Drain drain = new Drain();
        return consumer(key, drain, e -> entry.enter(FakeEntry.presented(e.headers(), Presented.Via.of("", true))).transform(entered -> {
            // taken in as a message of this sender's flow, as a transport hands its receiver the bytes and headers it was sent
            Envelope taken = new Envelope(e.id(), in.flow(), e.step(), onThePort() ? FakeEntry.head(e.headers()) : e.headers(), e.props(), e.keys(),
                    e.body(), e.attachments(), e.views());
            if (entered.succeeded()) return drain.deliver(entered.result(), taken);
            if (entered.cause() instanceof Refused r) return Future.failedFuture(new NackException(r.code() + ": " + r.getMessage(), r.retryAfter().isPresent()));
            return Future.failedFuture(entered.cause());
        }));
    }

    /** Whether it stands in for an adapter on the node's HTTP port: it reads what that port reads. */
    private boolean onThePort() {
        return reads.equals(HttpIngress.READS);
    }

    private static Envelope withHead(Envelope e, Headers head) {
        return head == e.headers() ? e : new Envelope(e.id(), e.flow(), e.step(), head, e.props(), e.keys(), e.body(), e.attachments(), e.views());
    }

    private Consumer consumer(String key, Drain drain, Function<Envelope, Future<Ack>> tracked) {
        return new Consumer() {
            @Override public Future<Void> start() { handlers.put(key, tracked); return Future.succeededFuture(); }
            /** Unregisters the handler at once; completes once every answer it handed out has completed. */
            @Override public Future<Void> stop() { handlers.remove(key, tracked); return drain.stop(); }
        };
    }

    private static String keyOf(Optional<Connection> connection, String direction) {
        return connection.orElseThrow(() -> new IllegalArgumentException("the " + direction + " direction of the mock reaches a connection: none was handed over")).key();
    }

    /**
     * The answers a consumer's handler handed out and that are still outstanding: the consumer itself holds one more
     * until {@link #stop}, so the count reaches zero — and the drain completes — only after the stop and the last answer.
     */
    private static final class Drain {
        private final Promise<Void> drained = Promise.promise();
        private final Promise<Void> stopping = Promise.promise();   // completes once, however often stop() is called
        private int open = 1;                                       // guarded by this: the consumer's own hold plus each outstanding answer

        Drain() {
            stopping.future().onComplete(stopped -> release());
        }

        /**
         * Calls {@code handler} with {@code e} on a virtual thread of its own — one per delivery, never the sender's —
         * and returns its answer, counted until it completes before the handler runs: a stop issued meanwhile waits for it.
         * A handler that throws or answers null fails the answer ({@link Future#future} catches what its handler throws).
         */
        Future<Ack> deliver(Function<Envelope, Future<Ack>> handler, Envelope e) {
            Promise<Ack> answer = Promise.promise();
            synchronized (this) { open++; }
            answer.future().onComplete(done -> release());
            Thread.ofVirtual().name("recording-handler").start(() -> Future.<Ack>future(p -> handler.apply(e).onComplete(p)).onComplete(answer));
            return answer.future();
        }

        private void release() {
            boolean last;
            synchronized (this) { last = --open == 0; }
            if (last) drained.tryComplete();
        }

        /** Completes once no answer is outstanding, at once when none is; the same future for every call. */
        Future<Void> stop() {
            stopping.tryComplete();
            return drained.future();
        }
    }

    /** @throws IllegalArgumentException when {@code out} holds no connection: both directions reach one */
    @Override
    public Producer producer(Outbound out) {
        String key = keyOf(out.connection(), "out");
        producersBuilt.incrementAndGet();
        List<Envelope> mine = sentTo.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
        return new Producer() {
            @Override public Future<Envelope> send(Envelope e, Call call, Deadline d) {
                Duration left = d.remaining();
                if (!left.isPositive()) return Future.failedFuture(new NackException("deadline passed: message " + e.id() + " not sent", true));
                return timer == null ? send(e, call) : cutAt(d, left, () -> send(e, call));
            }

            @Override public Future<Envelope> send(Envelope e, Call call) {
                Objects.requireNonNull(call, "call");
                CountDownLatch hold;
                synchronized (recordAndTake) {   // the hold is taken before the send is visible, in record order
                    hold = holds.pollFirst();
                    sent.add(e);
                    mine.add(e);
                }
                for (Waiter w : waiters) if (sent.size() >= w.count()) w.latch().countDown();
                Runnable hook = afterSendVisible;
                if (hook != null) hook.run();
                if (hold == null) return answer(e);
                Promise<Envelope> held = Promise.promise();
                // the caller gets a pending future; the wait for the release happens on a virtual thread of its own
                Thread.ofVirtual().name("recording-hold-" + scheme).start(() -> {
                    try {
                        hold.await();
                    } catch (InterruptedException interrupted) {
                        held.fail(interrupted);
                        return;
                    }
                    answer(e).onComplete(held);
                });
                return held.future();
            }

            private Future<Envelope> answer(Envelope e) {
                Supplier<? extends Throwable> failure = failures.pollFirst();
                if (failure != null) return Future.failedFuture(failure.get());
                Function<Envelope, Future<Ack>> running = handlers.get(key);
                if (running != null) {
                    return running.apply(e.withOutboundId()).compose(ack -> switch (ack) {
                        case Ack.Reply r -> Future.succeededFuture(r.reply());
                        case Ack.Accepted a -> Future.succeededFuture(e);
                        case Ack.Nack n -> Future.failedFuture(new NackException(n.reason(), n.retryable()));
                    });
                }
                return Future.succeededFuture(reply.apply(e));
            }
            @Override public Future<Void> close() { return Future.succeededFuture(); }
        };
    }

    /**
     * {@code send}'s outcome, unless {@code d} — {@code left} at the start, re-read each time the timer fires, re-armed while
     * time is left — runs out first: then a retryable Nack. Armed before {@code send} runs, cancelled once its future settles.
     */
    private Future<Envelope> cutAt(Deadline d, Duration left, Supplier<Future<Envelope>> send) {
        Promise<Envelope> out = Promise.promise();
        AtomicReference<Timer.Cancellable> armed = new AtomicReference<>();
        Runnable[] reread = new Runnable[1];
        reread[0] = () -> {
            if (out.future().isComplete()) return;
            Duration now = d.remaining();
            if (now.isPositive()) armed.set(timer.schedule(now, reread[0]));
            else out.tryFail(new NackException("deadline passed: the send was cut", true));
        };
        armed.set(timer.schedule(left, reread[0]));
        send.get().onComplete(settled -> {
            armed.get().cancel();
            if (settled.succeeded()) out.tryComplete(settled.result());
            else out.tryFail(settled.cause());
        });
        return out.future();
    }

    @Override
    public Future<Health> health() {
        return Future.succeededFuture(handlers.isEmpty() ? Health.down("no consumer running") : Health.up());
    }
}
