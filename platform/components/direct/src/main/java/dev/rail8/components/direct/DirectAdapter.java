package dev.rail8.components.direct;

import dev.rail8.api.Ack;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.Envelope;
import dev.rail8.api.Fault;
import dev.rail8.api.Key;
import dev.rail8.api.Keys;
import dev.rail8.api.NackException;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.Timer;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Dispatch;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.adapter.Use;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import dev.rail8.api.text.Ref;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * The {@code direct} adapter: calls between the flows of one node. An input of type {@code direct} serves an
 * {@code address}; a send naming the same address calls the flow it belongs to, and the send ends with what that flow
 * answered. Nothing leaves the node: the callee's flow receives the caller's body itself, by reference, not a copy. Neither
 * direction reaches a connection: the flow form's {@code address} is all there is.
 *
 * <p><b>Address</b> (the flow form's field {@code address}, in and out): a path such as {@code /orders} or
 * {@code /orders/eu}, at most 256 characters, matched exactly. It is each side's internal address.
 *
 * <p><b>Input</b>: its start claims the address, and fails with an {@link IllegalStateException} naming the flow that serves
 * it already. Its stop releases the address at once, so the next version of the flow can claim it; the node takes nothing
 * new for the input from then on, and its stop completes once every answer its flow still owes has been given.
 *
 * <p><b>Send</b>: one part serves every flow; a send reads the address of its step and is refused, in this order:
 * <ol>
 *   <li>the step's {@code address} is absent or not a path: a {@link Fault} of kind {@link Fault.Kind#INVALID};</li>
 *   <li>the call would be more than {@value #MAX_DEPTH} calls deep (the prop {@code rail8.depth} the caller arrived with,
 *       plus one): a final {@link NackException}, also for a depth that is not a whole number from 0;</li>
 *   <li>the message's deadline has no time left: a retryable {@link NackException}, nothing called;</li>
 *   <li>no flow serves the address, or its input is stopping: a retryable {@link NackException};</li>
 *   <li>the body is above the callee's largest body: a final {@link NackException}.</li>
 * </ol>
 * Otherwise the callee's flow receives a new message ({@link Arrival#deliver(dev.rail8.api.Headers, Props, Keys,
 * dev.rail8.api.Body)}): a new id, the caller's headers with {@link Envelope#H_MESSAGE_ID} set to the caller's id, the
 * caller's body, the key {@code rail8.ref} (the caller's own {@code rail8.ref}, else the caller's id: every message of a
 * chain of calls carries the id of its first) and the prop {@code rail8.depth}; nothing else. What the caller gets:
 * <ul>
 *   <li>a {@link Ack.Reply}: the reply ({@link Dispatch#reply}) — the caller's message one step on, its props, its keys plus
 *       {@code rail8.ref}, with the reply's headers and the reply's body written under the caller's next key;</li>
 *   <li>an {@link Ack.Accepted}: the message as sent ({@link Dispatch#sent}), plus {@code rail8.ref};</li>
 *   <li>an {@link Ack.Nack}: a {@link NackException} with its reason and its retryable;</li>
 *   <li>a failed answer, or one that answers nothing: a failure whose text names the callee's message id and whose cause is
 *       the callee's failure. The first {@link Fault} in the callee's failure decides: a {@link NackException} gives a
 *       {@link NackException} with the same retryable, another fault a fault of the same kind, none at all a fault of kind
 *       {@link Fault.Kind#INTERNAL}. So the caller's flow judges the failure final or retryable as the callee's flow would
 *       judge a fault. An {@link Error} or an {@link InterruptedException} passes through as it is.</li>
 * </ul>
 * A send still unanswered when its deadline runs out is cut on the adapter's {@link Timer} — the deadline re-read each time
 * it fires — with a retryable {@link NackException}, and the answer that comes later is dropped, nothing written.
 *
 * @since 0.5
 */
public final class DirectAdapter implements Receives, Sends {

    /** The adapter's type, as an endpoint names it. */
    public static final String TYPE = "direct";
    /** The key every message of a chain of calls carries: the id of the chain's first message. */
    private static final String REF = "rail8.ref";
    /** The prop of a callee's message: how many calls deep it is. */
    private static final String DEPTH = "rail8.depth";
    private static final Key<Integer> DEPTH_KEY = new Key<>(DEPTH);
    /** The most calls deep a chain may go. */
    static final int MAX_DEPTH = 8;
    private static final String ADDRESS_PATTERN = "^(?=.{2,256}$)/[A-Za-z0-9._~-]+(/[A-Za-z0-9._~-]+)*$";
    private static final Pattern ADDRESS_FORM = Pattern.compile(ADDRESS_PATTERN);
    /** What a local caller presents: nothing, from inside the node. */
    private static final Presented LOCAL = new Presented.Nothing(Presented.Via.of("", true));

    /** The address an input serves and a send calls; a flow-form field serving both directions. */
    static final Field<String> ADDRESS = Field.text("address", "Address", "The address in this node: a sender serves it, a send calls the flow serving it. "
            + "A path such as /orders, matched exactly.").required().pattern(ADDRESS_PATTERN);

    /** The forms: no connection in either direction, the flow form's address in both. */
    static final Forms FORMS = new Forms(Settings.of(), Settings.of(ADDRESS),
            Map.of(Direction.IN, Forms.Reach.NO_CONNECTION, Direction.OUT, Forms.Reach.NO_CONNECTION));

    /**
     * What the adapter is: its title, its forms, a receive side whose inputs listen on their internal address and answer with
     * the flow's reply or take the message one way, a send side that calls the flow serving the step's address, and every
     * phrase it says.
     */
    static final Description DESCRIPTION = Description.of(TYPE, Adapter.API)
            .title("Direct call")
            .forms(FORMS)
            .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).internal(ADDRESS))
            .send(SendSide.of(Exchange.BOTH).internal(ADDRESS))
            .phrase("address-taken", "the direct address {address} is served by the flow {flow} already")
            .phrase("address-form", "flow '{flow}', step '{step}': the setting '{setting}' must be a path such as /orders, "
                    + "of at most 256 characters, was {address}")
            .phrase("depth-unreadable", "message {message}: the prop {prop} is not a whole number of calls from 0 to {max}, was {depth}")
            .phrase("too-deep", "message {message} would call {address} {depth} calls deep, more than the {max} a chain of calls may go")
            .phrase("deadline-passed", "deadline passed: message {message} not sent")
            .phrase("not-served", "no flow serves the direct address {address}")
            .phrase("call-cut", "deadline passed: the call was cut")
            .phrase("body-too-large", "a body of {size} bytes is above the {max} the flow {flow} takes")
            .phrase("callee-nacked", "message {message} of the called flow: {reason}")
            .phrase("callee-failed", "message {message} of the called flow failed: {failure}")
            .build();

    /** The input serving each address, with its flow. */
    private final Map<String, InputScope> served = new ConcurrentHashMap<>();

    @Override
    public Description describe() {
        return DESCRIPTION;
    }

    /**
     * The receive part of {@code input}: it claims the input's address at its start and releases it at its stop.
     *
     * @throws IllegalArgumentException when the address is not a path
     */
    @Override
    public Receive receive(InputScope input) {
        String address = input.get(ADDRESS);
        if (!ADDRESS_FORM.matcher(address).matches()) throw new IllegalArgumentException("flow '" + input.flow() + "': " + notAPath(address));
        return new Receive.Listener() {
            @Override
            public Future<Void> start() {
                InputScope holder = served.putIfAbsent(address, input);
                if (holder != null && holder != input) {
                    return Future.failedFuture(new AddressTaken(DESCRIPTION.say("address-taken",
                            "address", address, "flow", Ref.flow(holder.flow()))));
                }
                return Future.succeededFuture();
            }

            @Override
            public Future<Void> stop() {
                served.remove(address, input);
                return Future.succeededFuture();
            }
        };
    }

    /** The input serving {@code address} now: null when no started input serves it. */
    @Nullable InputScope serving(String address) {
        return served.get(address);
    }

    /** The one send part: each send calls the flow serving its step's {@code address}, cut on the adapter's timer. */
    @Override
    public Send send(ConnectionScope connection) {
        Timer timer = connection.adapter().timer();
        return (out, use, message) -> call(out, use, message, timer);
    }

    private static String notAPath(@Nullable Object address) {
        return "the setting 'address' must be a path such as /orders, of at most 256 characters, was " + address;
    }

    /** A call of the flow serving the address of {@code use}, cut once the time {@code message} has left runs out. */
    private Future<Envelope> call(Envelope out, Use use, Dispatch message, Timer timer) {
        String address = use.find(ADDRESS);
        if (address == null || !ADDRESS_FORM.matcher(address).matches()) {
            return Future.failedFuture(new CallFailed(Fault.Kind.INVALID, DESCRIPTION.say("address-form", "flow", Ref.flow(use.flow()), "step", use.step(),
                    "setting", Ref.setting(ADDRESS.name()), "address", String.valueOf(address)), null));
        }
        Object stamped = out.props().asMap().get(DEPTH);
        Integer depth = depth(stamped);
        if (depth == null) {
            return Future.failedFuture(new NackException(DESCRIPTION.say("depth-unreadable", "message", out.id(), "prop", DEPTH, "max", MAX_DEPTH, "depth", Phrase.quote(String.valueOf(stamped))), false));
        }
        if (depth > MAX_DEPTH) {
            return Future.failedFuture(new NackException(DESCRIPTION.say("too-deep", "message", out.id(), "address", address, "depth", depth, "max", MAX_DEPTH), false));
        }
        if (!message.deadline().remaining().isPositive()) {
            return Future.failedFuture(new NackException(DESCRIPTION.say("deadline-passed", "message", out.id()), true));
        }
        InputScope callee = served.get(address);
        if (callee == null) return notServed(address);
        String ref = out.key(REF).orElse(out.id());
        Promise<Envelope> outcome = Promise.promise();
        AtomicReference<Timer.@Nullable Cancellable> armed = new AtomicReference<>();
        cutAt(message, timer, outcome, armed);
        callee.arrive(LOCAL).onComplete(arrived -> {
            if (arrived.failed()) {
                settle(outcome, armed, refusal(address, arrived.cause()));
                return;
            }
            if (outcome.future().isComplete()) return;   // cut before the arrival: nothing is handed to the callee
            Arrival arrival = arrived.result();
            String calleeId = arrival.messageId();
            arrival.deliver(out.headers(), Props.empty().with(DEPTH_KEY, depth), Keys.empty().with(REF, ref), out.body()).onComplete(done -> {
                if (outcome.future().isComplete()) return;   // cut at the deadline: the late answer is dropped, nothing written
                Future<Envelope> answer;
                try {
                    answer = answered(out, ref, calleeId, done, message, callee);
                } catch (RuntimeException failed) {
                    answer = Future.failedFuture(failed);
                }
                settle(outcome, armed, answer);
            });
        });
        return outcome.future();
    }

    /** Completes {@code outcome} as {@code result} completes, unless it was cut meanwhile; the cut's timer cancelled. */
    private static void settle(Promise<Envelope> outcome, AtomicReference<Timer.@Nullable Cancellable> armed, Future<Envelope> result) {
        result.onComplete(settled -> {
            Timer.Cancellable cut = armed.get();
            if (cut != null) cut.cancel();
            if (settled.succeeded()) outcome.tryComplete(settled.result());
            else outcome.tryFail(settled.cause());
        });
    }

    /** The caller's failure for a refused arrival or delivery: a busy input is an address nobody serves. */
    private static Future<Envelope> refusal(String address, Throwable failure) {
        if (failure instanceof Refused refused && refused.reason() == Refused.Reason.BUSY) return notServed(address);
        return Future.failedFuture(failure);
    }

    private static Future<Envelope> notServed(String address) {
        return Future.failedFuture(new NackException(DESCRIPTION.say("not-served", "address", address), true));
    }

    /**
     * Cuts {@code outcome} with a retryable Nack once {@code message} has no time left: re-read now and each time the timer
     * fires, re-armed on the timer while time is left.
     */
    private static void cutAt(Dispatch message, Timer timer, Promise<Envelope> outcome, AtomicReference<Timer.@Nullable Cancellable> armed) {
        Runnable[] reread = new Runnable[1];
        reread[0] = () -> {
            if (outcome.future().isComplete()) return;
            Duration left = message.deadline().remaining();
            if (left.isPositive()) armed.set(timer.schedule(left, reread[0]));
            else outcome.tryFail(new NackException(DESCRIPTION.say("call-cut"), true));
        };
        reread[0].run();
    }

    /** What the caller of {@code out} gets for the callee's answer {@code done}. */
    private static Future<Envelope> answered(Envelope out, String ref, String calleeId, AsyncResult<Ack> done, Dispatch message, InputScope callee) {
        if (done.failed()) {
            Throwable failed = done.cause();
            if (failed instanceof BodyNotTaken notTaken && notTaken.getCause() instanceof BodyTooLargeException tooLarge) {
                return Future.failedFuture(new NackException(DESCRIPTION.say("body-too-large",
                        "size", tooLarge.size(), "max", callee.maxBodyBytes(), "flow", Ref.flow(callee.flow())), false));
            }
            if (failed instanceof Refused refused && refused.reason() == Refused.Reason.BUSY) return notServed(callee.get(ADDRESS));
            return Future.failedFuture(failure(calleeId, failed));
        }
        return switch (done.result()) {
            case Ack.Reply r -> message.reply(r.reply().headers(), out.props(), out.keys().with(REF, ref), r.reply().body().open());
            case Ack.Accepted a -> Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys().with(REF, ref)));
            case Ack.Nack n -> Future.failedFuture(new NackException(n.reason(), n.retryable()));
            case null -> Future.failedFuture(failure(calleeId, new IllegalStateException("the flow answered nothing")));
        };
    }

    /**
     * The caller's failure for {@code failed}, the failure of the callee's message {@code calleeId}: its text names that
     * message and the fault that decides, its cause is {@code failed}.
     */
    private static Throwable failure(String calleeId, Throwable failed) {
        if (failed instanceof Error || failed instanceof InterruptedException) return failed;
        Throwable decides = null;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = failed; t != null && seen.add(t); t = t.getCause()) {
            if (t instanceof Fault) {
                decides = t;
                break;
            }
        }
        if (decides instanceof NackException nack) {
            NackException rebuilt = new NackException(caused(DESCRIPTION.say("callee-nacked",
                    "message", calleeId, "reason", Phrase.quote(nack.reason())), nack), nack.retryable());
            rebuilt.initCause(failed);
            return rebuilt;
        }
        Fault.Kind kind = decides instanceof Fault f ? f.kind() : Fault.Kind.INTERNAL;
        Throwable what = decides == null ? failed : decides;
        return new CallFailed(kind, caused(DESCRIPTION.say("callee-failed",
                "message", calleeId, "failure", Phrase.quote(String.valueOf(what))), what), failed);
    }

    /** {@code phrase} with the phrase of {@code failure} as its cause, when it has one; never throws. */
    private static Phrase caused(Phrase phrase, Throwable failure) {
        try {
            Phrase own = failure instanceof Phrased phrased ? phrased.phrase() : null;
            return own == null ? phrase : phrase.because(own);
        } catch (RuntimeException unreadable) {   // a phrase() that throws leaves the phrase without a cause
            return phrase;
        }
    }

    /**
     * The depth of a call made by a message whose prop {@code rail8.depth} is {@code stamped}: one more than it, 1 when it is
     * absent; null when it is not a whole number from 0 to {@value #MAX_DEPTH} of any {@link Number} type, as a prop restored
     * from storage may be.
     */
    private static @Nullable Integer depth(@Nullable Object stamped) {
        if (stamped == null) return 1;
        if (!(stamped instanceof Number n)) return null;
        double d = n.doubleValue();
        return d >= 0 && d <= MAX_DEPTH && d == Math.rint(d) ? (int) d + 1 : null;
    }

    /** A callee's failure that is not a refusal, named by the callee's message, with the kind of its first fault. */
    private static final class CallFailed extends RuntimeException implements Fault, Phrased {
        private final Kind kind;
        private final transient @Nullable Phrase phrase;

        CallFailed(Kind kind, Phrase phrase, @Nullable Throwable cause) {
            super(phrase.english(), cause);
            this.kind = kind;
            this.phrase = phrase.malformed() ? null : phrase;
        }

        @Override public Kind kind() { return kind; }

        @Override public @Nullable Phrase phrase() { return phrase; }
    }

    /** A second input of an address fails its start: its message is its phrase's English. */
    private static final class AddressTaken extends IllegalStateException implements Phrased {
        private final transient @Nullable Phrase phrase;

        AddressTaken(Phrase phrase) {
            super(phrase.english());
            this.phrase = phrase.malformed() ? null : phrase;
        }

        @Override public @Nullable Phrase phrase() { return phrase; }
    }
}
