package dev.rail8.cli;

import dev.rail8.api.Ack;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.Presented;
import dev.rail8.api.Timer;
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
import dev.rail8.api.adapter.RetryCondition;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.adapter.Use;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.components.mock.Behaviour;
import dev.rail8.core.flow.StepUse;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.testkit.ChunkedReadStream;
import dev.rail8.testkit.InMemoryAdapter;
import dev.rail8.testkit.InMemoryPartner;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What stands in for an adapter in a case of {@code rail8 test}: the testkit's in-memory adapter keyed by flow and connection
 * ({@link InMemoryAdapter#byKey}), the mock that passes the adapter contract suite, under the adapter's description with a
 * connection form that describes nothing and no target, built as a component over the case's context ({@link #component}).
 *
 * <p>An input reads the queue its flow names: a case's send is handed to it as a caller who presented nothing would hand it
 * over, or, where the adapter receives in rounds, left there for the next round, as a feed's files are ({@link #ingest},
 * {@link #leave}). A connection sends to the partner its key names, the endpoint's id or the connection's key, which answers
 * per the case's {@link Behaviour} for that key ({@link #bind}): after the {@code delay} on the case's timer, it fails the
 * sends {@code fail} names with a {@link NackException} — retryable for a 5xx or 429 status, a {@code timeout} or a
 * {@code reset}, and for a retry condition of the adapter ({@code {on, code}}), which it carries as its cause for the send
 * step's {@code retryOn} to decide —, or replies with the {@code reply} fixture, its content type from the file's extension; without one, it
 * echoes the request: the message taken one way, or, where the adapter's sends only reply, the request's headers and body as
 * the reply. Every send that reached the adapter with time left on its deadline is recorded, in order, with the settings of
 * its step ({@link #sent}, {@link #sentTo}, {@link #settingsTo}); each list is read without a lock.
 */
final class AdapterMock implements Receives, Sends {

    /** What a case's caller presents: nothing, as a caller inside the node. */
    private static final Presented CALLER = new Presented.Nothing(Presented.Via.of("", true));

    private final InMemoryAdapter mock;
    private final AdapterComponent component;
    private final Timer timer;
    private final boolean rounds;
    private final boolean onlyReplies;
    private final List<Envelope> sent = new CopyOnWriteArrayList<>();
    private final Map<String, List<Envelope>> sentTo = new ConcurrentHashMap<>();
    private final Map<String, List<Map<String, Object>>> settingsTo = new ConcurrentHashMap<>();
    private final Set<String> bound = ConcurrentHashMap.newKeySet();

    /** The stand-in of the adapter {@code real} describes, begun over {@code context}, whose timer delays the answers. */
    AdapterMock(Description real, ComponentContext context) {
        Description described = described(real);
        this.mock = InMemoryAdapter.byKey(described);
        this.timer = context.timer();
        this.rounds = described.receive().map(side -> side.mode() == Mode.ROUNDS).orElse(false);
        this.onlyReplies = described.send().map(side -> side.exchange() == Exchange.REQUEST_REPLY).orElse(false);
        this.component = AdapterComponent.begun(this, context);
    }

    /**
     * {@code real} with a connection form that describes nothing, as a mock's: no connection values, no secrets; so its send
     * side names no target, and its receive side holds only the places of its flow form. Its title, phrases and the retry
     * conditions its send side offers are the adapter's.
     */
    static Description described(Description real) {
        Forms forms = real.forms();
        Description.Builder mock = Description.of(real.type(), real.api()).forms(new Forms(Settings.NONE, forms.flow(), forms.reach()));
        real.receive().ifPresent(side -> mock.receive(inFlowForm(side, forms.flow())));
        real.send().ifPresent(side -> mock.send(side.internalAddress().map(SendSide.of(side.exchange())::internal).orElse(SendSide.of(side.exchange()))
                .retryOn(side.retryConditions().toArray(RetryCondition[]::new))));
        real.title().ifPresent(mock::title);
        real.phrases().forEach(mock::phrase);
        return mock.build();
    }

    /** {@code side} holding only the places {@code flow} has. */
    private static ReceiveSide inFlowForm(ReceiveSide side, Settings flow) {
        ReceiveSide kept = ReceiveSide.of(side.mode(), side.exchange()).presents(side.presentedKinds().toArray(CredentialKind[]::new));
        if (side.isOnNodePort()) kept = kept.onNodePort();
        if (side.listenHost().isPresent() && side.listenPort().isPresent()) kept = kept.listensOn(side.listenHost().get(), side.listenPort().get());
        if (side.internalAddress().isPresent()) kept = kept.internal(side.internalAddress().get());
        return kept.place(side.placeFields().stream().filter(p -> flow.has(p.name())).toArray(Field<?>[]::new));
    }

    /** The adapter as a component of the case's node. */
    AdapterComponent component() {
        return component;
    }

    /** Whether the adapter receives in rounds. */
    boolean rounds() {
        return rounds;
    }

    /** From now on the partner of {@code key} answers per {@code behaviour}, its {@code n}-th send counted from 1. */
    void bind(String key, Behaviour behaviour) {
        bound.add(key);
        answer(key, behaviour);
    }

    private void answer(String key, Behaviour behaviour) {
        AtomicLong sends = new AtomicLong();
        mock.partner(key).answerWith(message -> {
            long n = sends.incrementAndGet();
            if (behaviour.delay().isZero()) return answer(key, behaviour, n, message);
            Promise<Optional<InMemoryPartner.Reply>> later = Promise.promise();
            timer.schedule(behaviour.delay(), () -> answer(key, behaviour, n, message).onComplete(later));
            return later.future();
        });
    }

    private Future<Optional<InMemoryPartner.Reply>> answer(String key, Behaviour behaviour, long n, InMemoryPartner.Received message) {
        if (behaviour.failsOn(n)) return Future.failedFuture(failure(key, behaviour.fail().orElseThrow()));
        if (behaviour.reply().isEmpty()) {
            return Future.succeededFuture(onlyReplies ? Optional.of(new InMemoryPartner.Reply(message.headers(), message.body())) : Optional.empty());
        }
        Path fixture = behaviour.reply().get();
        try {
            Buffer body = Buffer.buffer(Files.readAllBytes(fixture));
            return Future.succeededFuture(Optional.of(new InMemoryPartner.Reply(new Headers(Map.of(Envelope.H_CONTENT_TYPE, contentType(fixture))), body)));
        } catch (IOException unreadable) {
            return Future.failedFuture(new IllegalStateException("mock reply fixture cannot be read: " + fixture, unreadable));
        }
    }

    private static NackException failure(String key, Behaviour.Failure failure) {
        return switch (failure) {
            case Behaviour.Status s -> new NackException("mock " + key + " answered " + s.code(), s.retryable());
            case Behaviour.Fault f -> new NackException("mock " + key + " " + f.name().toLowerCase(Locale.ROOT), f.retryable());
            case Behaviour.Condition c -> c.failure("mock " + key + " met " + c);
        };
    }

    private static String contentType(Path fixture) {
        String name = fixture.getFileName().toString();
        if (name.endsWith(".xml")) return "application/xml";
        if (name.endsWith(".json")) return "application/json";
        if (name.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    /**
     * Hands {@code bytes} with {@code headers} to the input of the flow {@code flow}; its answer. Where the adapter receives in
     * rounds, the bytes are left for the next round instead, the headers dropped, and there is no answer: a succeeded null.
     */
    Future<Ack> ingest(String flow, Headers headers, Buffer bytes) {
        if (rounds) {
            leave(flow, bytes);
            return Future.succeededFuture();
        }
        return mock.send(flow, CALLER, headers, new ChunkedReadStream(List.of(bytes)));
    }

    /** Leaves one message, its body {@code body}, where the next round of the flow {@code flow} finds it. */
    void leave(String flow, Buffer body) {
        mock.leave(flow, body);
    }

    /** The id of each message handed to the flow {@code flow}, in order ({@link InMemoryAdapter#delivered}). */
    List<String> delivered(String flow) {
        return mock.delivered(flow);
    }

    /** How many messages wait for a round of the flow {@code flow}: none where the adapter listens ({@link InMemoryAdapter#waiting}). */
    int waiting(String flow) {
        return mock.waiting(flow);
    }

    /** Every send recorded, in order. */
    List<Envelope> sent() {
        return List.copyOf(sent);
    }

    /** The sends to the partner of {@code key}, in order. */
    List<Envelope> sentTo(String key) {
        return List.copyOf(sentTo.getOrDefault(key, List.of()));
    }

    /** The settings of each send's step to the partner of {@code key}, defaults filled in, in the order of {@link #sentTo}. */
    List<Map<String, Object>> settingsTo(String key) {
        return List.copyOf(settingsTo.getOrDefault(key, List.of()));
    }

    @Override
    public Description describe() {
        return mock.describe();
    }

    @Override
    public Receive receive(InputScope input) {
        return mock.receive(input);
    }

    /**
     * The in-memory adapter's send part, each send recorded once it has time left; the settings come from the node's use. A
     * partner no case's behaviour names echoes.
     */
    @Override
    public Send send(ConnectionScope connection) {
        Send part = mock.send(connection);
        String key = connection.key();
        if (bound.add(key)) answer(key, Behaviour.ECHO);
        return new Send() {
            @Override
            public Future<Envelope> send(Envelope out, Use use, Dispatch message) {
                if (message.deadline().remaining().isPositive()) {
                    settingsTo.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(use instanceof StepUse step ? step.settings() : Map.of());
                    sentTo.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(out);
                    sent.add(out);
                }
                return part.send(out, use, message);
            }

            @Override public Future<Void> prepare() { return part.prepare(); }

            @Override public Future<Void> close() { return part.close(); }
        };
    }
}
