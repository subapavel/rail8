package dev.rail8.cli;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.BlobStore;
import dev.rail8.api.Call;
import dev.rail8.api.Component;
import dev.rail8.api.Connection;
import dev.rail8.api.Consumer;
import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.IdGenerator;
import dev.rail8.api.Inbound;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * The {@code direct} component of a {@code rail8 test} node. A call between flows runs for real, on the direct adapter
 * built for the case: a call to an address a flow of the package or of a dependency serves runs that flow. An endpoint the case's mocks
 * name is the direct adapter's stand-in's instead ({@link AdapterMock}), in and out, as any other endpoint a case mocks. The forms,
 * the internal address and the health are the real component's, so the deploy checks the uses, the addresses and the cycles of
 * calls as a node does, whichever {@code schemaVersion} each flow has. Each use is keyed as the case's test names it
 * ({@link Endpoints}): in a test of {@code schemaVersion: 1}, a use of a flow of {@code schemaVersion: 1} by its endpoint's id;
 * any other use by {@code direct:<address>}, the address of its settings or of its call. A {@code direct:<address>} key names
 * both sides of a call, and the stand-in stands in for the flow called: a send to it is the stand-in's, built for a connection
 * of that key, and every consumer on it is the real component's. An endpoint's id names one side: a send through a mocked one
 * is the stand-in's, and a consumer on a mocked one is the stand-in's, built for a connection of that key.
 *
 * <p>What a real endpoint saw is recorded as the stand-in records it: every envelope sent on an out endpoint ({@link #sent},
 * {@link #sentTo}), retries included, and every envelope an in endpoint's handler was given ({@link #delivered}). The lists are
 * read without a lock.
 *
 * <p>{@link #ingest} sends a case's fixture to a flow fed by {@code direct} through a real producer, as a caller at depth 0 would.
 */
final class Calls implements Component, FlowTests.Door {

    /** The flow of the caller that sends a case's fixture: the test itself, named nowhere in the output. */
    static final String CALLER = "rail8-test";

    /** What the key of a use of a test of {@code schemaVersion: 2} starts with, before its address. */
    static final String BY_ADDRESS = "direct:";

    private final Component real;
    private final Endpoints endpoints;
    private final AdapterMock mock;
    private final Set<String> mocked;
    private final BlobStore blobs;
    private final IdGenerator ids;
    private final List<Envelope> sent = new CopyOnWriteArrayList<>();
    private final Map<String, List<Envelope>> sentTo = new ConcurrentHashMap<>();
    private final Map<String, List<Envelope>> delivered = new ConcurrentHashMap<>();
    private final Map<String, Inbound> served = new ConcurrentHashMap<>();   // by in endpoint name: what its consumer was built for

    /**
     * @param real the calls that run: the direct adapter as a component
     * @param endpoints the endpoints' ids that key the uses of flows of {@code schemaVersion: 1}; {@link Endpoints#NONE} for a
     *     test of {@code schemaVersion: 2}, which keys each use by its address
     * @param mock the {@code direct} adapter's stand-in, bound to the case's behaviours
     * @param mocked the endpoints the case's mocks name: the stand-in's
     * @param blobs where {@link #ingest} stores a fixture's bytes
     * @param ids the ids of the callers {@link #ingest} plays
     */
    Calls(Component real, Endpoints endpoints, AdapterMock mock, Set<String> mocked, BlobStore blobs, IdGenerator ids) {
        this.real = Objects.requireNonNull(real, "real");
        this.endpoints = Objects.requireNonNull(endpoints, "endpoints");
        this.mock = Objects.requireNonNull(mock, "mock");
        this.mocked = Set.copyOf(mocked);
        this.blobs = Objects.requireNonNull(blobs, "blobs");
        this.ids = Objects.requireNonNull(ids, "ids");
    }

    @Override public String scheme() { return real.scheme(); }

    @Override public Forms forms() { return real.forms(); }

    @Override
    public Optional<String> internalAddress(Direction direction, Map<String, Object> settings) { return real.internalAddress(direction, settings); }

    @Override public Future<Health> health() { return real.health(); }

    @Override
    public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) {
        Objects.requireNonNull(handler, "handler");
        String endpoint = endpoints.in(in.flow(), in.settings().get("address"));
        served.put(endpoint, in);
        if (mocksIn(endpoint)) return mock.component().consumer(new Inbound(in.flow(), Optional.of(keyed(endpoint)), in.settings(), in.maxBodyBytes()), handler);
        List<Envelope> given = delivered.computeIfAbsent(endpoint, k -> new CopyOnWriteArrayList<>());
        return real.consumer(in, e -> {
            given.add(e);   // recorded before the handler runs: whoever reads its answer finds it
            return handler.apply(e);
        });
    }

    /** Whether the consumers on {@code endpoint} are the stand-in's: an endpoint's id the case mocks. */
    private boolean mocksIn(String endpoint) {
        return !endpoint.startsWith(BY_ADDRESS) && mocked.contains(endpoint);
    }

    /** A connection of the key {@code key} that holds nothing: what the stand-in keys a send by. */
    private static Connection keyed(String key) {
        return new Connection(key, Map.of(), Map.of());
    }

    /**
     * A producer that names no connection, as the real component's forms reach none: each send is keyed by its flow and the
     * address of its call ({@link Endpoints#out}), and goes to the stand-in's producer of that key when the case mocks it, else
     * through the real component, recorded.
     */
    @Override
    public Producer producer(Outbound out) {
        Producer producer = real.producer(new Outbound(Optional.empty()));
        Map<String, Producer> mocks = new ConcurrentHashMap<>();
        return new Producer() {
            @Override public Future<Envelope> send(Envelope e, Call call) {
                String key = endpoints.out(call.flow(), call.settings().get("address"));
                if (mocked.contains(key)) return mocks.computeIfAbsent(key, k -> mock.component().producer(new Outbound(Optional.of(keyed(k))))).send(e, call);
                record(key, e);
                return producer.send(e, call);
            }

            @Override public Future<Envelope> send(Envelope e, Call call, Deadline d) {
                String key = endpoints.out(call.flow(), call.settings().get("address"));
                if (mocked.contains(key)) return mocks.computeIfAbsent(key, k -> mock.component().producer(new Outbound(Optional.of(keyed(k))))).send(e, call, d);
                record(key, e);
                return producer.send(e, call, d);
            }

            @Override public Future<Void> close() {
                return Future.all(mocks.values().stream().map(Producer::close).toList()).compose(closed -> producer.close());
            }

            private void record(String key, Envelope e) {
                sent.add(e);
                sentTo.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(e);
            }
        };
    }

    /** Every envelope sent on a real out endpoint, in order. */
    List<Envelope> sent() { return List.copyOf(sent); }

    /** The envelopes sent on the out endpoint named {@code endpoint}: the stand-in's sends when the case mocks it. */
    List<Envelope> sentTo(String endpoint) {
        if (mocked.contains(endpoint)) return mock.sentTo(endpoint);
        return List.copyOf(sentTo.getOrDefault(endpoint, List.of()));
    }

    /**
     * Sends {@code bytes} with {@code headers} to the flow served on the in endpoint named {@code endpoint} as a caller at depth 0
     * would: a message of a new id and of the flow {@value #CALLER}, its body stored under {@code BlobKey.body(id, 0)}, sent through
     * a real producer to the endpoint's address, the reply taken up to the flow's limit. On an endpoint's id the case mocks,
     * handed to the stand-in's input of the flow ({@link AdapterMock#ingest}).
     *
     * @return what the call gave the caller as a {@link Ack.Reply}; failed as the call failed
     * @throws IllegalStateException no consumer was built on {@code endpoint}
     */
    @Override
    public Future<Ack> ingest(String endpoint, Headers headers, Buffer bytes) {
        Inbound in = served.get(endpoint);
        if (in == null) throw new IllegalStateException("no consumer of direct runs on endpoint " + endpoint);
        if (mocksIn(endpoint)) return mock.ingest(in.flow(), headers, bytes);
        Producer caller = real.producer(new Outbound(Optional.empty()));
        Call call = new Call(CALLER, CALLER, in.settings(), in.maxBodyBytes(), Optional.empty());
        String id = ids.next();
        return blobs.write(BlobKey.body(id, 0), bytes, bytes.length())
                .compose(body -> caller.send(Envelope.ingress(id, CALLER, headers, body), call))
                .map(Ack.Reply::new);
    }

    @Override
    public List<String> delivered(String endpoint) {
        Inbound in = served.get(endpoint);
        if (mocksIn(endpoint)) return in == null ? List.of() : mock.delivered(in.flow());
        return delivered.getOrDefault(endpoint, List.of()).stream().map(Envelope::id).toList();
    }

    /** None: a direct endpoint, real or the stand-in's, listens and takes no file. */
    @Override
    public int undelivered(String endpoint) {
        return 0;
    }

    /** None: a direct endpoint, real or the stand-in's, listens and takes no file. */
    @Override
    public int remaining(String endpoint) {
        return 0;
    }

    /**
     * What keys a use of a flow of {@code schemaVersion: 1} in a case of a test of {@code schemaVersion: 1}: the id of the
     * {@code direct} endpoint the flow is fed by, and of each {@code direct} endpoint it sends through, by its address, each by
     * the flow's qualified id, {@code <package>/<flow>}. A use found in neither is keyed {@code direct:<address>}.
     *
     * @param fedBy the id of the endpoint each flow is fed by, by flow
     * @param sendsTo the ids of the endpoints each flow sends through, by address, by flow
     */
    record Endpoints(Map<String, String> fedBy, Map<String, Map<String, String>> sendsTo) {

        /** None: every use keyed {@code direct:<address>}, as in a test of {@code schemaVersion: 2}. */
        static final Endpoints NONE = new Endpoints(Map.of(), Map.of());

        Endpoints {
            fedBy = Map.copyOf(fedBy);
            sendsTo = Map.copyOf(sendsTo);
        }

        /** The key of the consumer of the flow {@code flow} on {@code address}. */
        String in(String flow, Object address) {
            String id = fedBy.get(flow);
            return id != null ? id : BY_ADDRESS + address;
        }

        /** The key of a send of the flow {@code flow} to {@code address}. */
        String out(String flow, Object address) {
            String id = sendsTo.getOrDefault(flow, Map.of()).get(String.valueOf(address));
            return id != null ? id : BY_ADDRESS + address;
        }
    }
}
