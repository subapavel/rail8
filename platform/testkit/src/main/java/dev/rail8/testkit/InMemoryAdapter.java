package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.Envelope;
import dev.rail8.api.NackException;
import dev.rail8.api.Timer;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Dispatch;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import io.vertx.core.Promise;
import org.jspecify.annotations.Nullable;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collector;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;

import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An adapter of type {@code memory} whose partners are in memory. On the receive side a caller hands a message to the input
 * that listens on a queue ({@link #send}): it listens on every node, receives a request and answers it or takes a message one
 * way, and presents the kinds it was built with. Its part listens on its queue from its start until its stop; a message sent
 * to a queue nothing listens on fails. On the send side a connection sends to the partner its {@link #PARTNER} names
 * ({@link #partner}): each send streams the message's body to the partner, ends with the partner's reply, or, when it gives
 * none, one way, or with an empty reply where the send side only replies ({@link Exchange#REQUEST_REPLY}), and is cut,
 * failing retryably, once its deadline has no time left, re-read on the adapter's timer. It shows the smallest receive side
 * and send side, and the tests of the platform run the contract suite over it. Built with another adapter's description, it
 * is that adapter's mock; where that description receives in rounds, a caller leaves a message at a queue ({@link #leave})
 * and each round delivers the messages waiting there, in order: one the flow accepted or answered is taken; one it refused
 * finally (a final Nack, a body above the input's limit) is set aside and never delivered again; any other stays first and
 * ends the round. {@link #delivered} and {@link #waiting} tell a test what reached the flow on a queue and what is left.
 *
 * @since 0.5
 */
public final class InMemoryAdapter implements Receives, Sends {

    /** The queue an input listens on: a flow-form field serving in. */
    public static final Field<String> QUEUE = Field.text("queue", "Queue", "The in-memory queue the input listens on.").required().in();

    /** The partner a connection sends to: a connection-form field serving out. */
    public static final Field<String> PARTNER = Field.text("partner", "Partner", "The in-memory partner the connection sends to.").required().out();

    private static final Forms FORMS = new Forms(Settings.of(PARTNER), Settings.of(QUEUE),
            Map.of(Direction.IN, Forms.Reach.NO_CONNECTION, Direction.OUT, Forms.Reach.CONNECTION));

    private final Description description;
    private final @Nullable Field<String> queueField;     // null: an input reads the queue its flow names
    private final @Nullable Field<String> partnerField;   // null: a connection sends to the partner its key names, or nothing
    private final boolean byKey;                          // whether a connection without a partner field sends to its key's partner
    private final Map<String, InputScope> listening = new ConcurrentHashMap<>();
    private final Map<String, Deque<Buffer>> waiting = new ConcurrentHashMap<>();
    private final Map<String, List<String>> delivered = new ConcurrentHashMap<>();
    private final Map<String, InMemoryPartner> partners = new ConcurrentHashMap<>();

    /** An in-memory adapter whose callers present {@code kinds}. */
    public InMemoryAdapter(CredentialKind... kinds) {
        this(Description.of("memory", Adapter.API).title("In memory").forms(FORMS)
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).presents(kinds)).send(SendSide.of(Exchange.BOTH)).build(), QUEUE, PARTNER);
    }

    /**
     * The mock of another adapter: it describes itself with that adapter's {@code description}, so it passes the same contract
     * test as the adapter, and keeps its partners in memory. An input listens on the queue its flow-form field {@code queue}
     * names, and a connection sends to the partner its field {@code partner} names: a connection-form field, or a flow-form
     * field read at each send where the adapter has no connection; each field is one the form always sets, required or with
     * a default. It takes no message on the adapter's own transport.
     *
     * @since 0.5
     */
    public InMemoryAdapter(Description description, Field<String> queue, Field<String> partner) {
        this.description = Objects.requireNonNull(description, "description");
        this.queueField = Objects.requireNonNull(queue, "queue");
        this.partnerField = Objects.requireNonNull(partner, "partner");
        this.byKey = false;
    }

    private InMemoryAdapter(Description description, boolean byKey) {
        this.description = description;
        this.queueField = null;
        this.partnerField = null;
        this.byKey = byKey;
    }

    /**
     * The mock of an adapter that receives in rounds and sends nothing, for a test that knows its flows and not the adapter's
     * fields: it describes itself with {@code description}, and an input reads the queue its flow names
     * ({@link InputScope#flow()}, {@code <package>/<flow>}).
     *
     * @throws IllegalArgumentException {@code description} does not receive in rounds, or sends
     * @since 0.5
     */
    public static InMemoryAdapter byFlow(Description description) {
        if (!description.receive().map(side -> side.mode() == Mode.ROUNDS).orElse(false)) {
            throw new IllegalArgumentException("adapter '" + description.type() + "' does not receive in rounds");
        }
        if (description.send().isPresent()) throw new IllegalArgumentException("adapter '" + description.type() + "' sends: its mock needs a partner field");
        return new InMemoryAdapter(description, false);
    }

    /**
     * The mock of any adapter, for a test that knows its flows and connections and not the adapter's fields: it describes
     * itself with {@code description}, an input reads the queue its flow names ({@link InputScope#flow()},
     * {@code <package>/<flow>}), whether it listens ({@link #send}) or receives in rounds ({@link #leave}), and a connection
     * sends to the partner its key names ({@link ConnectionScope#key()}).
     *
     * @since 0.5
     */
    public static InMemoryAdapter byKey(Description description) {
        return new InMemoryAdapter(Objects.requireNonNull(description, "description"), true);
    }

    @Override
    public Description describe() {
        return description;
    }

    @Override
    public Receive receive(InputScope input) {
        String queue = queueField == null ? input.flow() : input.get(queueField);
        if (description.receive().map(side -> side.mode() == Mode.ROUNDS).orElse(false)) {
            return (Receive.Rounds) () -> round(input, queue(queue), ids(queue));
        }
        return new Receive.Listener() {
            @Override
            public Future<Void> start() {
                if (listening.putIfAbsent(queue, input) != null) return Future.failedFuture(new IllegalStateException("queue " + queue + " is taken"));
                return Future.succeededFuture();
            }

            @Override
            public Future<Void> stop() {
                listening.remove(queue, input);
                return Future.succeededFuture();
            }
        };
    }

    /**
     * One message from a caller who presented {@code presented}: handed to the input listening on {@code queue}, which
     * completes with the flow's {@link Ack}; it fails as the arrival or the delivery failed, and when nothing listens there.
     * {@code body} is handed over paused. Once the flow saw it, answered or not, its message id is {@link #delivered}.
     */
    public Future<Ack> send(String queue, Presented presented, Headers headers, ReadStream<Buffer> body) {
        Objects.requireNonNull(presented, "presented");
        Objects.requireNonNull(headers, "headers");
        InputScope input = listening.get(queue);
        if (input == null) return Future.failedFuture(new IllegalStateException("nothing listens on queue " + queue));
        body.pause();
        AtomicReference<String> id = new AtomicReference<>();
        Future<Ack> ack = input.arrive(presented).compose(arrival -> {
            id.set(arrival.messageId());
            return arrival.deliver(headers, Props.empty(), body);
        });
        return ack.andThen(answered -> {
            if (id.get() != null && handed(ack)) ids(queue).add(id.get());
        });
    }

    /** Whether the flow saw the message {@code ack} answers: it answered, or the input took its body before its delivery failed. */
    private static boolean handed(Future<Ack> ack) {
        return ack.succeeded() || !(ack.cause() instanceof BodyNotTaken || ack.cause() instanceof Refused);
    }

    private List<String> ids(String queue) {
        return delivered.computeIfAbsent(queue, q -> new CopyOnWriteArrayList<>());
    }

    /**
     * For a mock that receives in rounds: leaves one message, its body {@code body}, at {@code queue}, where the next round of
     * an input on that queue finds it.
     */
    public void leave(String queue, Buffer body) {
        queue(queue).addLast(body.copy());
    }

    private Deque<Buffer> queue(String queue) {
        return waiting.computeIfAbsent(Objects.requireNonNull(queue, "queue"), q -> new ConcurrentLinkedDeque<>());
    }

    /**
     * The message id of each message the rounds on {@code queue}, or the sends to it, handed to the flow, in order, taken or
     * not; one whose body the store or the input refused before the flow saw it is not counted. Takes no lock.
     */
    public List<String> delivered(String queue) {
        return List.copyOf(delivered.getOrDefault(Objects.requireNonNull(queue, "queue"), List.of()));
    }

    /**
     * For a mock that receives in rounds: how many messages left at {@code queue} a round would still deliver; those taken and
     * those set aside are not counted. Takes no lock.
     */
    public int waiting(String queue) {
        Deque<Buffer> left = waiting.get(Objects.requireNonNull(queue, "queue"));
        return left == null ? 0 : left.size();
    }

    /**
     * One round: each message waiting is delivered in turn and, once handed to the flow, its id added to {@code ids}. One the flow accepted or answered is
     * taken; one it refused finally — a final Nack, a body above the input's limit — is set aside for good and the round goes
     * on; any other stays first in the queue and ends the round: as failed when its delivery failed for another reason than
     * the input refusing it.
     */
    private static void round(InputScope input, Deque<Buffer> queue, List<String> ids) throws Exception {
        for (Buffer body = queue.pollFirst(); body != null; body = queue.pollFirst()) {
            Buffer message = body;
            AtomicReference<String> id = new AtomicReference<>();
            Future<Ack> ack = input.arrive(new Presented.Nothing(Presented.Via.of("memory", false))).compose(arrival -> {
                id.set(arrival.messageId());
                return arrival.deliver(Headers.empty(), Props.empty(), new ChunkedReadStream(List.of(message)));
            });
            ack.otherwiseEmpty().await();
            if (id.get() != null && handed(ack)) ids.add(id.get());
            if (ack.succeeded() && !(ack.result() instanceof Ack.Nack nack && nack.retryable())) continue;   // taken, or set aside
            if (ack.failed() && ack.cause() instanceof BodyNotTaken && ack.cause().getCause() instanceof BodyTooLargeException) continue;
            queue.addFirst(message);
            if (ack.failed() && !(ack.cause() instanceof Refused)) throw new IllegalStateException("message not delivered", ack.cause());
            return;
        }
    }

    /** The partner {@code name}, made the first time it is named. */
    public InMemoryPartner partner(String name) {
        return partners.computeIfAbsent(Objects.requireNonNull(name, "name"), n -> new InMemoryPartner());
    }

    @Override
    public Send send(ConnectionScope connection) {
        Field<String> partnerField = this.partnerField;
        Timer timer = connection.adapter().timer();
        boolean replies = description.send().map(side -> side.exchange() == Exchange.REQUEST_REPLY).orElse(false);
        if (partnerField == null) {
            if (!byKey) throw new IllegalStateException("adapter '" + description.type() + "' sends nothing");
            InMemoryPartner partner = partner(connection.key());
            return (out, use, message) -> new Sending(partner, timer, replies, out, message).start();
        }
        if (description.forms().connection().has(partnerField.name())) {
            String name = connection.get(partnerField);
            return (out, use, message) -> new Sending(partner(name), timer, replies, out, message).start();
        }
        return (out, use, message) -> new Sending(partner(use.get(partnerField)), timer, replies, out, message).start();
    }

    /** One send to a partner: the body read, taken by the partner, and cut once the deadline has no time left. */
    private static final class Sending {
        private final InMemoryPartner partner;
        private final Timer timer;
        private final boolean replies;
        private final Envelope out;
        private final Dispatch message;
        private final Promise<Envelope> outcome = Promise.promise();
        private Timer.@Nullable Cancellable cut;

        Sending(InMemoryPartner partner, Timer timer, boolean replies, Envelope out, Dispatch message) {
            this.partner = partner;
            this.timer = timer;
            this.replies = replies;
            this.out = out;
            this.message = message;
        }

        Future<Envelope> start() {
            reread();
            out.body().open().collect(Collector.of(Buffer::buffer, Buffer::appendBuffer, Buffer::appendBuffer)).onComplete(read -> {
                if (read.failed()) {
                    end(Future.failedFuture(read.cause()));
                } else if (!message.deadline().remaining().isPositive()) {   // obtained after the deadline: it never reaches the partner
                    end(Future.failedFuture(new NackException("message " + out.id() + " not sent: its deadline passed", true)));
                } else {
                    partner.take(out.headers(), read.result()).onComplete(answered -> {
                        if (answered.succeeded()) answer(answered.result());
                        else end(Future.failedFuture(answered.cause()));
                    });
                }
            });
            return outcome.future();
        }

        /** The partner's answer: its reply, or the message taken one way; an empty reply where the side only replies. */
        private synchronized void answer(Optional<InMemoryPartner.Reply> reply) {
            if (outcome.future().isComplete()) return;   // cut before the partner answered
            if (cut != null) cut.cancel();
            if (reply.isEmpty() && !replies) {
                outcome.complete(message.sent(out.headers(), out.props(), out.keys()));
            } else {
                Headers headers = reply.map(InMemoryPartner.Reply::headers).orElse(Headers.empty());
                message.reply(headers, out.props(), out.keys(), new ChunkedReadStream(reply.map(r -> List.of(r.body())).orElse(List.of())))
                        .onComplete(outcome::tryComplete, outcome::tryFail);   // a cut while the reply streams in has ended the send
            }
        }

        /** Re-reads the deadline: cuts the send once no time is left, else looks again when the time left has run out. */
        private synchronized void reread() {
            if (outcome.future().isComplete()) return;
            Duration left = message.deadline().remaining();
            if (left.isPositive()) {
                cut = timer.schedule(left, this::reread);
            } else {
                outcome.tryFail(new NackException("message " + out.id() + " cut at its deadline", true));
            }
        }

        private synchronized void end(Future<Envelope> result) {
            if (cut != null) cut.cancel();
            result.onComplete(outcome::tryComplete, outcome::tryFail);
        }
    }
}
