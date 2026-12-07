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
import dev.rail8.api.settings.Settings;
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
 * name is the direct adapter's stand-in's instead ({@link AdapterMock}), in and out, as any other endpoint a case mocks. The flow form, the internal address and the health are the
 * real component's, so the deploy checks the addresses and the cycles of calls as a node does. For a test of
 * {@code schemaVersion: 1}, its forms reach a connection both ways, one that describes nothing, so every consumer and producer
 * is built for a connection whose key is the endpoint's id: the stand-in's get it as it is, the real component's without it, as a
 * node builds them. For a test of {@code schemaVersion: 2}, its forms are the real component's, which reach no connection,
 * and each use is keyed {@code direct:<address>}, by the address of its settings or of its call. A key names both sides of a
 * call there, and the stand-in stands in for the flow called: a send to it is the stand-in's, built for a connection of that
 * key, and every consumer is the real component's.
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
    private final boolean byAddress;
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
     * @param byAddress whether the case is of a test of {@code schemaVersion: 2}: each use keyed by its address
     * @param mock the {@code direct} adapter's stand-in, bound to the case's behaviours
     * @param mocked the endpoints the case's mocks name: the stand-in's
     * @param blobs where {@link #ingest} stores a fixture's bytes
     * @param ids the ids of the callers {@link #ingest} plays
     */
    Calls(Component real, boolean byAddress, AdapterMock mock, Set<String> mocked, BlobStore blobs, IdGenerator ids) {
        this.real = Objects.requireNonNull(real, "real");
        this.byAddress = byAddress;
        this.mock = Objects.requireNonNull(mock, "mock");
        this.mocked = Set.copyOf(mocked);
        this.blobs = Objects.requireNonNull(blobs, "blobs");
        this.ids = Objects.requireNonNull(ids, "ids");
    }

    @Override public String scheme() { return real.scheme(); }

    /** The real component's flow form, its directions reaching a connection that describes nothing: the endpoint's id as its key. */
    @Override
    public Forms forms() {
        if (byAddress) return real.forms();
        Map<Direction, Forms.Reach> reach = new java.util.EnumMap<>(Direction.class);
        for (Direction d : Direction.values()) if (real.forms().serves(d)) reach.put(d, Forms.Reach.CONNECTION);
        return new Forms(Settings.NONE, real.forms().flow(), reach);
    }

    @Override
    public Optional<String> internalAddress(Direction direction, Map<String, Object> settings) { return real.internalAddress(direction, settings); }

    @Override public Future<Health> health() { return real.health(); }

    @Override
    public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) {
        Objects.requireNonNull(handler, "handler");
        String endpoint = byAddress ? BY_ADDRESS + in.settings().get("address") : endpoint(in.connection());
        if (mocksIn(endpoint)) {
            served.put(endpoint, in);
            return mock.component().consumer(in, handler);
        }
        List<Envelope> given = delivered.computeIfAbsent(endpoint, k -> new CopyOnWriteArrayList<>());
        Inbound unconnected = new Inbound(in.flow(), Optional.empty(), in.settings(), in.maxBodyBytes());
        Consumer consumer = real.consumer(unconnected, e -> {
            given.add(e);   // recorded before the handler runs: whoever reads its answer finds it
            return handler.apply(e);
        });
        served.put(endpoint, unconnected);
        return consumer;
    }

    /** The endpoint a connection stands for: its key, the endpoint's id. */
    private static String endpoint(Optional<Connection> connection) {
        return connection.orElseThrow(() -> new IllegalArgumentException("a direct endpoint of a test reaches a connection")).key();
    }

    /** Whether the consumers on {@code endpoint} are the stand-in's: an endpoint the case mocks, in a test of {@code schemaVersion: 1}. */
    private boolean mocksIn(String endpoint) {
        return !byAddress && mocked.contains(endpoint);
    }

    /** A connection of the key {@code key} that holds nothing: what the stand-in keys a send by. */
    private static Connection keyed(String key) {
        return new Connection(key, Map.of(), Map.of());
    }

    @Override
    public Producer producer(Outbound out) {
        if (byAddress) return byAddress();
        String endpoint = endpoint(out.connection());
        if (mocked.contains(endpoint)) return mock.component().producer(out);
        Producer producer = real.producer(new Outbound(Optional.empty()));
        List<Envelope> mine = sentTo.computeIfAbsent(endpoint, k -> new CopyOnWriteArrayList<>());
        return new Producer() {
            @Override public Future<Envelope> send(Envelope e, Call call) {
                record(e);
                return producer.send(e, call);
            }

            @Override public Future<Envelope> send(Envelope e, Call call, Deadline d) {
                record(e);
                return producer.send(e, call, d);
            }

            @Override public Future<Void> close() { return producer.close(); }

            private void record(Envelope e) {
                sent.add(e);
                mine.add(e);
            }
        };
    }

    /**
     * The producer of a use of a test of {@code schemaVersion: 2}, which names no connection: each send goes by the address of
     * its call, to the stand-in's producer of that key when the case mocks it, else through the real component, recorded.
     */
    private Producer byAddress() {
        Producer producer = real.producer(new Outbound(Optional.empty()));
        Map<String, Producer> mocks = new ConcurrentHashMap<>();
        return new Producer() {
            @Override public Future<Envelope> send(Envelope e, Call call) {
                String key = BY_ADDRESS + call.settings().get("address");
                if (mocked.contains(key)) return mocks.computeIfAbsent(key, k -> mock.component().producer(new Outbound(Optional.of(keyed(k))))).send(e, call);
                record(key, e);
                return producer.send(e, call);
            }

            @Override public Future<Envelope> send(Envelope e, Call call, Deadline d) {
                String key = BY_ADDRESS + call.settings().get("address");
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
     * a real producer to the endpoint's address, the reply taken up to the flow's limit. On an endpoint the case mocks, in a
     * test of {@code schemaVersion: 1}, handed to the stand-in's input of the flow ({@link AdapterMock#ingest}).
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
}
