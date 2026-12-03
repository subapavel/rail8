package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.EndpointScope;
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

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An adapter of type {@code memory} whose partner is in memory: a caller hands a message to the endpoint that listens on a
 * queue ({@link #send}). It listens on every node, receives a request and answers it or takes a message one way, and presents
 * the kinds it was built with. Its part listens on its queue from its start until its stop; a message sent to a queue nothing
 * listens on fails. It shows the smallest receive side, and the tests of the platform run the contract suite over it.
 *
 * @since 0.5
 */
public final class InMemoryAdapter implements Receives {

    /** The queue an endpoint listens on: a flow-form field serving in. */
    public static final Field<String> QUEUE = Field.text("queue", "Queue", "The in-memory queue the endpoint listens on.").required().in();

    private static final Forms FORMS = new Forms(Settings.NONE, Settings.of(QUEUE), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION));

    private final Description description;
    private final Map<String, EndpointScope> listening = new ConcurrentHashMap<>();

    /** An in-memory adapter whose callers present {@code kinds}. */
    public InMemoryAdapter(CredentialKind... kinds) {
        this.description = Description.of("memory", Adapter.API).forms(FORMS)
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).presents(kinds)).build();
    }

    @Override
    public Description describe() {
        return description;
    }

    @Override
    public Receive receive(EndpointScope endpoint) {
        String queue = endpoint.get(QUEUE);
        return new Receive.Listener() {
            @Override
            public Future<Void> start() {
                if (listening.putIfAbsent(queue, endpoint) != null) return Future.failedFuture(new IllegalStateException("queue " + queue + " is taken"));
                return Future.succeededFuture();
            }

            @Override
            public Future<Void> stop() {
                listening.remove(queue, endpoint);
                return Future.succeededFuture();
            }
        };
    }

    /**
     * One message from a caller who presented {@code presented}: handed to the endpoint listening on {@code queue}, which
     * completes with the flow's {@link Ack}; it fails as the arrival or the delivery failed, and when nothing listens there.
     * {@code body} is handed over paused.
     */
    public Future<Ack> send(String queue, Presented presented, Headers headers, ReadStream<Buffer> body) {
        Objects.requireNonNull(presented, "presented");
        Objects.requireNonNull(headers, "headers");
        EndpointScope endpoint = listening.get(queue);
        if (endpoint == null) return Future.failedFuture(new IllegalStateException("nothing listens on queue " + queue));
        body.pause();
        return endpoint.arrive(presented).compose(arrival -> arrival.deliver(headers, Props.empty(), body));
    }
}
