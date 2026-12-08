package dev.rail8.components.mock;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobStore;
import dev.rail8.api.Body;
import dev.rail8.api.Call;
import dev.rail8.api.Component;
import dev.rail8.api.Connection;
import dev.rail8.api.Consumer;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Deadline;
import dev.rail8.api.Entry;
import dev.rail8.api.Envelope;
import dev.rail8.api.BlobKey;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.IdGenerator;
import dev.rail8.api.Inbound;
import dev.rail8.api.Key;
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
import io.vertx.core.buffer.Buffer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * The in-process mock of any scheme: it records what it was sent and replies from fixtures. It is bound to the scheme it
 * stands in for, so the flow file stays byte-identical, with one
 * {@link Behaviour} per endpoint from the flow's {@code *.test.yaml}. Its forms describe nothing and both directions reach
 * a connection, unless it is built with the forms of the adapter it stands in for; the mock keys everything by the use's
 * connection key: for an endpoint file, the endpoint's id, called the endpoint below. A consumer without a connection is
 * keyed by its flow's qualified id, and a producer without one is refused. A producer records every envelope per endpoint and
 * answers with the reply of the consumer running on that same endpoint when there is one, else per behaviour: the fixture as
 * the next body (or the request echoed; a fixture above the call's {@code maxReplyBytes} fails the send with the store's
 * {@code BodyTooLargeException}), after the delay through the injected timer, or a failure — a status or fault
 * as {@link NackException}, retryable as HTTP would be. Each delivery calls a consumer's handler on a virtual thread of its
 * own, with the envelope's {@link Envelope#H_MESSAGE_ID} ({@link Envelope#withOutboundId()}); {@link #sent} records
 * the envelope as it was given. A bounded send ({@code send(e, call, d)}) with no time left fails with a retryable
 * {@link NackException} and is neither recorded nor counted; one still unanswered (a delay, a held handler) is cut on the
 * injected timer — the same failure — once its deadline, re-read at each firing, has run out. Standing in for a polling component such as {@code sftp}, a consumer also polls: every second on the
 * injected timer it delivers the files {@link #drop dropped} on its endpoint — and the behaviour's {@code files} fixtures,
 * fed at its start in name order — oldest first, one at a time, by the rules of the real one: Accepted or Reply removes
 * the file, a retryable Nack or a failed answer keeps it and ends the round, a final Nack (or a body above the endpoint's
 * {@link Inbound#maxBodyBytes}) keeps it and never delivers it again to that consumer; {@link #undelivered} names the files still
 * pending. While {@link #partnerDown} plays the partner of an endpoint down, a round there breaks its consumer
 * ({@link Consumer#broken()}), which polls no more; the files stay. {@link #ingest} hands a running consumer a message as the real one would take it from its sender
 * ({@code rail8 test}'s {@code send}); {@link #delivered} records what each consumer's handler was given, whoever gave
 * it. Standing in for {@code http}, a consumer keeps a caller's proof and the cookies of the node's UI out of a flow as the
 * node's HTTP port does: the {@link HttpIngress#PROOF_HEADERS} removed from a delivery and those cookies cut from its
 * {@code cookie} before its handler and {@link #delivered} see it, and a reply's {@code set-cookie} of one of them
 * dropped, and it reads the credentials the real one reads ({@link #reads()}): each message is entered through the entry it
 * was built with ({@link #consumer(Inbound, Entry)}) with what its headers present, before any byte of it is stored, and a
 * refused one fails its sender's send. Development and CI only: a deployed node refuses a mock binding by its scheme and by this package (the node's start).
 *
 * @since 0.1
 */
public final class MockComponent implements Component {

    /** Forms that describe nothing: the real adapter's settings are not the mock's business. Both directions connect. */
    static final Forms FORMS = new Forms(Settings.NONE, Settings.NONE, Map.of(Direction.IN, Forms.Reach.CONNECTION, Direction.OUT, Forms.Reach.CONNECTION));
    /** How often a consumer polls the files dropped on its endpoint. */
    static final Duration ROUND = Duration.ofSeconds(1);
    /** The props an http input sets on what it takes in (HttpAdapter.METHOD / PATH): the mock depends on the api only. */
    private static final Key<String> HTTP_METHOD = new Key<>("http.method");
    private static final Key<String> HTTP_PATH = new Key<>("http.path");
    /** The http adapter's prefix on the node's HTTP port (HttpAdapter.PREFIX): an http input's path is it and the address. */
    private static final String HTTP_PREFIX = "/http";
    /** The cookies of the node's UI, which an http mock's consumer keeps out of a flow as the node's HTTP port does. */
    static final Set<String> PLATFORM_COOKIES = HttpIngress.PLATFORM_COOKIES;

    private final String scheme;
    private final Forms forms;
    private final BlobStore blobs;
    private final Timer timer;
    private final IdGenerator ids;
    private final Map<String, Inbox> inboxes = new ConcurrentHashMap<>();
    /** By endpoint name: the files the consumer started last on it refused finally (its poller's own set). */
    private final Map<String, Set<Dropped>> refusedOn = new ConcurrentHashMap<>();
    private final Map<String, Behaviour> behaviours = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> sends = new ConcurrentHashMap<>();
    private final List<Envelope> sent = new CopyOnWriteArrayList<>();
    private final Map<String, List<Envelope>> sentTo = new ConcurrentHashMap<>();
    private final Map<String, List<Call>> callsTo = new ConcurrentHashMap<>();
    private final Map<String, Running> handlers = new ConcurrentHashMap<>();   // by endpoint name: a consumer answers its own endpoint only
    private final Map<String, List<Envelope>> delivered = new ConcurrentHashMap<>();
    private final Set<String> down = ConcurrentHashMap.newKeySet();   // the endpoints whose partner is down

    /** A mock whose consumers number their deliveries with ids of a random prefix of its own. */
    public MockComponent(String scheme, BlobStore blobs, Timer timer) {
        this(scheme, blobs, timer, counting("mock-" + UUID.randomUUID() + "-"));
    }

    /** A mock whose consumers take the ids of the deliveries they poll from {@code ids} (the runtime's). */
    public MockComponent(String scheme, BlobStore blobs, Timer timer, IdGenerator ids) {
        this(scheme, blobs, timer, ids, FORMS);
    }

    /**
     * A mock as {@link #MockComponent(String, BlobStore, Timer, IdGenerator)}, with {@code forms}: those of the adapter it stands
     * in for, so a deploy checks the settings and the connections of each use as a node does.
     */
    public MockComponent(String scheme, BlobStore blobs, Timer timer, IdGenerator ids, Forms forms) {
        this.scheme = Objects.requireNonNull(scheme, "scheme");
        this.forms = Objects.requireNonNull(forms, "forms");
        this.blobs = Objects.requireNonNull(blobs, "blobs");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.ids = Objects.requireNonNull(ids, "ids");
    }

    private static IdGenerator counting(String prefix) {
        AtomicLong n = new AtomicLong();
        return () -> prefix + n.incrementAndGet();
    }

    /**
     * Places a file named {@code name} holding {@code bytes} on the endpoint named {@code endpoint}, younger than every file
     * there; a file of that name is replaced. A consumer of that endpoint delivers it in its next round.
     */
    public void drop(String endpoint, String name, Buffer bytes) {
        inbox(endpoint).drop(new Dropped(Objects.requireNonNull(name, "name"), bytes.copy()));
    }

    /**
     * Plays the partner of the endpoint named {@code endpoint} down ({@code true}) or back ({@code false}). While it is down, a
     * round of a consumer there cannot list it: that consumer breaks and polls no more. The files dropped there stay.
     */
    public void partnerDown(String endpoint, boolean isDown) {
        if (isDown) down.add(Objects.requireNonNull(endpoint, "endpoint"));
        else down.remove(endpoint);
    }

    /**
     * The names of the files still on the endpoint named {@code endpoint}, oldest first. Takes no lock (a sampler of a world in
     * which virtual threads take the inbox's monitor must hold none): a read of the inbox map and of the inbox's current
     * list, which a drop or a removal replaces whole.
     */
    public Collection<String> remaining(String endpoint) {
        return existing(endpoint).files().stream().map(Dropped::name).toList();
    }

    /**
     * The names of the files on the endpoint named {@code endpoint} still to be delivered, oldest first: those
     * {@linkplain #remaining remaining} minus those the consumer started last on it refused finally — a final Nack, a body above
     * its {@code maxBodyBytes} — which it never delivers again: settled, not pending ({@code rail8 test}'s feed cases).
     * A file dropped again under a refused one's name is a new file, pending. Takes no lock, as {@link #remaining} takes none.
     */
    public Collection<String> undelivered(String endpoint) {
        List<Dropped> files = existing(endpoint).files();
        Set<Dropped> refused = refusedOn.getOrDefault(endpoint, Set.of());
        return files.stream().filter(f -> !refused.contains(f)).map(Dropped::name).toList();
    }

    /** The endpoint's inbox, or an empty one when nothing was ever dropped on it: a read of the map only, never an insert. */
    private Inbox existing(String endpoint) {
        return inboxes.getOrDefault(Objects.requireNonNull(endpoint, "endpoint"), Inbox.NONE);
    }

    private Inbox inbox(String endpoint) {
        return inboxes.computeIfAbsent(Objects.requireNonNull(endpoint, "endpoint"), k -> new Inbox());
    }

    /** Binds {@code behaviour} to the endpoint named {@code endpoint}; an unbound endpoint echoes. */
    public MockComponent bind(String endpoint, Behaviour behaviour) {
        behaviours.put(Objects.requireNonNull(endpoint, "endpoint"), Objects.requireNonNull(behaviour, "behaviour"));
        return this;
    }

    /** Binds every entry of a {@code mocks} section ({@code endpoint → behaviour}), fixture paths against {@code baseDir} (the package root). */
    public MockComponent bindAll(Map<String, Object> mocks, Path baseDir) {
        mocks.forEach((endpoint, node) -> {
            if (!(node instanceof Map<?, ?> m)) throw new IllegalArgumentException("mocks." + endpoint + " must be an object");
            Map<String, Object> copy = new java.util.LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
            bind(endpoint, Behaviour.from(copy, baseDir));
        });
        return this;
    }

    public List<Envelope> sent() { return List.copyOf(sent); }

    public List<Envelope> sentTo(String endpoint) { return List.copyOf(sentTo.getOrDefault(endpoint, List.of())); }

    /** The call of each send on {@code endpoint}, in the order of {@link #sentTo}: its settings among them. */
    public List<Call> callsTo(String endpoint) { return List.copyOf(callsTo.getOrDefault(endpoint, List.of())); }

    /**
     * Hands {@code bytes} with {@code headers} to the consumer running on the endpoint named {@code endpoint} as that consumer
     * takes in what its sender sends: stored under {@code BlobKey.body(id, 0)} within the consumer's
     * {@link Inbound#maxBodyBytes}, an id from this mock's generator and the consumer's flow ({@code Envelope.ingress}); an
     * http mock's envelope carries the props {@code http.method} {@code POST} and {@code http.path} the path the http
     * component serves the endpoint at ({@code /http} and the setting {@code address}). It goes
     * through the consumer's own handler — on a virtual thread of its own, counted for the consumer's stop — and
     * is {@link #delivered}, never {@link #sent}.
     *
     * @return the handler's answer; failed with {@code BodyTooLargeException} when the bytes are above the consumer's
     *         {@link Inbound#maxBodyBytes} — the handler is never called
     * @throws IllegalStateException no consumer of this mock runs on {@code endpoint}
     */
    public Future<Ack> ingest(String endpoint, Headers headers, Buffer bytes) {
        Running running = handlers.get(Objects.requireNonNull(endpoint, "endpoint"));
        if (running == null) throw new IllegalStateException("no consumer of the " + scheme + " mock runs on endpoint " + endpoint);
        return running.enter().apply(headers).compose(handler -> {   // entered before any byte is stored
            String id = ids.next();
            return blobs.write(BlobKey.body(id, 0), bytes, running.maxBodyBytes()).compose(body -> {
                Envelope in = Envelope.ingress(id, running.flow(), "http".equals(scheme) ? head(headers) : headers, body);
                return handler.apply("http".equals(scheme) ? in.with(HTTP_METHOD, "POST").with(HTTP_PATH, running.path()) : in);
            });
        });
    }

    /** What the handlers of the consumers on the endpoint named {@code endpoint} were given, in order: polled, sent on or ingested. */
    public List<Envelope> delivered(String endpoint) { return List.copyOf(delivered.getOrDefault(endpoint, List.of())); }

    /**
     * A consumer running on its endpoint: its {@link Inbound}'s flow and body limit, the path an http consumer takes requests
     * at (its prefix and the setting {@code address}; the prefix alone without one) and its entry: given the headers a message
     * arrives with, the tracked handler of that one message, or a failure that refuses it.
     */
    private record Running(String flow, long maxBodyBytes, String path, Function<Headers, Future<Function<Envelope, Future<Ack>>>> enter) {
        Running(Inbound in, Function<Headers, Future<Function<Envelope, Future<Ack>>>> enter) {
            this(in.flow(), in.maxBodyBytes(), HTTP_PREFIX + (setting(in, "address") instanceof String a ? a : ""), enter);
        }
    }

    /**
     * What the caller of a message that arrives with {@code headers} presented, as the node's HTTP port reads a request's
     * head, a name in any case: {@code authorization} ({@code Basic} or {@code Bearer}), then {@code x-api-key}; nothing for a
     * mock of any other scheme than {@code http}. A value it cannot read, or a name given more than once, presents an empty
     * user and password, or an empty token or key. The sender choice is the one {@code rail8-sender}, none when there are more.
     */
    private Presented presented(Headers headers) {
        if (!"http".equals(scheme)) return new Presented.Nothing(Presented.Via.of("", true));
        List<String> sender = header(headers, "rail8-sender");
        Presented.Via via = new Presented.Via("", true, false, sender.size() == 1 ? Optional.of(sender.getFirst().strip()) : Optional.empty());
        List<String> authorizations = header(headers, "authorization");
        if (authorizations.size() > 1) return new Presented.Basic("", "", via);
        if (authorizations.size() == 1) {
            String v = authorizations.getFirst().strip();
            int space = v.indexOf(' ');
            String kind = (space < 0 ? v : v.substring(0, space)).toLowerCase(java.util.Locale.ROOT);
            String rest = space < 0 ? "" : v.substring(space + 1).strip();
            if (kind.equals("bearer")) return new Presented.Bearer(rest, via);
            if (!kind.equals("basic")) return new Presented.Bearer("", via);
            try {
                String decoded = new String(java.util.Base64.getDecoder().decode(rest), java.nio.charset.StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                return colon < 0 ? new Presented.Basic("", "", via) : new Presented.Basic(decoded.substring(0, colon), decoded.substring(colon + 1), via);
            } catch (IllegalArgumentException notBase64) {
                return new Presented.Basic("", "", via);
            }
        }
        List<String> keys = header(headers, "x-api-key");
        if (keys.isEmpty()) return new Presented.Nothing(via);
        return new Presented.ApiKey(keys.size() == 1 ? keys.getFirst().strip() : "", via);
    }

    /** The values of the header {@code name}, in any case: one for each name it is given under. */
    private static List<String> header(Headers headers, String name) {
        List<String> values = new ArrayList<>();
        for (Map.Entry<String, String> h : headers.asMap().entrySet()) if (h.getKey().equalsIgnoreCase(name)) values.add(h.getValue());
        return values;
    }

    /**
     * {@code headers} as the node's HTTP port hands a request's head on: without the {@link HttpIngress#PROOF_HEADERS}, in any
     * case, and with each cookie {@link HttpIngress#platformCookie} finds cut from its {@code cookie} headers, in any case. The
     * other cookies are kept, each without the spaces and tabs around it, joined with {@code "; "} into one {@code cookie}
     * (under the one name given, else {@code cookie}), and none is left when none is kept; one {@code cookie} without such a
     * cookie is left as written. Headers without any of them are returned as they are.
     */
    private static Headers head(Headers headers) {
        Map<String, String> m = new java.util.HashMap<>(headers.asMap());
        boolean changed = m.keySet().removeIf(name -> HttpIngress.PROOF_HEADERS.contains(name.toLowerCase(java.util.Locale.ROOT)));
        List<String> cookies = m.keySet().stream().filter(name -> name.equalsIgnoreCase("cookie")).sorted().toList();
        List<String> kept = new ArrayList<>();
        boolean cut = false;
        for (String name : cookies) {
            for (String pair : m.get(name).split(";")) {
                String one = spaced(pair);
                if (HttpIngress.platformCookie(pair)) cut = true;
                else if (!one.isEmpty()) kept.add(one);
            }
        }
        if (cut || cookies.size() > 1) {
            changed = true;
            cookies.forEach(m::remove);
            if (!kept.isEmpty()) m.put(cookies.size() == 1 ? cookies.getFirst() : "cookie", String.join("; ", kept));
        }
        return changed ? new Headers(m) : headers;
    }

    /** {@code pair} without the spaces and tabs at its ends, which the UI's reading of a cookie's name also removes. */
    private static String spaced(String pair) {
        return pair.replaceAll("^[ \\t]+|[ \\t]+$", "");
    }

    /** What an http mock's consumer hands its handler, as the node's HTTP port hands a request on ({@link #head}); any other scheme's: {@code e} as it is. */
    private Envelope entering(Envelope e) {
        if (!"http".equals(scheme)) return e;
        Headers head = head(e.headers());
        return head == e.headers() ? e : withHeaders(e, head.asMap());
    }

    /** What an http mock's consumer answers with: a reply without a {@code set-cookie}, in any case, of the {@link #PLATFORM_COOKIES}. */
    private Ack leaving(Ack ack) {
        if (!"http".equals(scheme) || !(ack instanceof Ack.Reply(Envelope reply))) return ack;
        Map<String, String> m = new java.util.HashMap<>(reply.headers().asMap());
        if (!m.entrySet().removeIf(h -> "set-cookie".equalsIgnoreCase(h.getKey()) && HttpIngress.platformCookie(h.getValue()))) return ack;
        return new Ack.Reply(withHeaders(reply, m));
    }

    private static Envelope withHeaders(Envelope e, Map<String, String> headers) {
        return new Envelope(e.id(), e.flow(), e.step(), new Headers(headers), e.props(), e.keys(), e.body(), e.attachments(), e.views());
    }

    /** The value {@code name} of {@code in}: the flow's setting, else the connection's value (an undescribed form takes it). */
    private static Object setting(Inbound in, String name) {
        Object v = in.settings().get(name);
        return v != null ? v : in.connection().map(c -> c.values().get(name)).orElse(null);
    }

    /** The key of the connection {@code connection}, by which the mock keys a producer; a producer without one is refused. */
    private String key(Optional<Connection> connection) {
        return connection.map(Connection::key).orElseThrow(() -> new IllegalArgumentException(
                "the " + scheme + " mock keys each use by its connection, and this one names none"));
    }

    @Override public String scheme() { return scheme; }

    @Override public Forms forms() { return forms; }

    /** An http mock's: {@link HttpIngress#READS}, as the http component's; none for any other scheme. */
    @Override
    public Set<CredentialKind> reads() {
        return "http".equals(scheme) ? HttpIngress.READS : Set.of();
    }

    /** A consumer whose every message reaches {@code h}, whoever its caller. */
    @Override
    public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> h) {
        Objects.requireNonNull(h, "handler");
        return consumer(in, Entry.of(presented -> Future.succeededFuture(h)));
    }

    /**
     * A consumer whose every message is entered through {@code entry} first, before any byte of it is stored, with what its
     * caller presented ({@link #presented}). A refused message fails its sender's send with a {@link NackException} that
     * carries the refusal's code and text, retryable when the refusal waits ({@code too-many}, {@code busy}).
     */
    @Override
    public Consumer consumer(Inbound in, Entry entry) {
        Objects.requireNonNull(entry, "entry");
        Objects.requireNonNull(in, "in");
        String endpoint = in.connection().map(Connection::key).orElse(in.flow());
        Drain drain = new Drain();
        List<Envelope> given = delivered.computeIfAbsent(endpoint, k -> new CopyOnWriteArrayList<>());
        Function<Function<Envelope, Future<Ack>>, Function<Envelope, Future<Ack>>> track = h -> e -> {
            Envelope entered = entering(e);
            given.add(entered);   // recorded before the handler runs: whoever reads its answer finds it
            return drain.deliver(h, entered).map(this::leaving);
        };
        Running running = new Running(in, headers -> entry.enter(presented(headers)).transform(entered -> {
            if (entered.succeeded()) return Future.succeededFuture(track.apply(entered.result()));
            if (entered.cause() instanceof Refused r) {
                return Future.failedFuture(new NackException(r.code() + ": " + r.getMessage(), r.retryAfter().isPresent()));
            }
            return Future.failedFuture(entered.cause());
        }));
        Poller poller = new Poller(endpoint, running, drain);
        return new Consumer() {
            /** Registers the handler, feeds the behaviour's {@code files} and schedules round 0; fails when a fixture cannot be read. */
            @Override public Future<Void> start() {
                try {
                    poller.feed(behaviours.getOrDefault(endpoint, Behaviour.ECHO).files());
                } catch (IOException unreadable) {
                    return Future.failedFuture(new IllegalStateException("mock files fixtures cannot be read for endpoint " + endpoint, unreadable));
                }
                handlers.put(endpoint, running);
                refusedOn.put(endpoint, poller.refused);
                poller.start();
                return Future.succeededFuture();
            }
            /**
             * Unregisters the handler and cancels the next round at once; completes once every answer it handed out has
             * completed and the round in flight has removed its file.
             */
            @Override public Future<Void> stop() { handlers.remove(endpoint, running); poller.stop(); return drain.stop(); }
            /** Fails once a round found the partner down before a stop. */
            @Override public Future<Void> broken() { return poller.broken.future(); }
        };
    }

    /** A dropped file; equal only to itself, so a file dropped again under the same name is a new one. */
    private static final class Dropped {
        private final String name;
        private final Buffer bytes;

        Dropped(String name, Buffer bytes) {
            this.name = name;
            this.bytes = bytes;
        }

        String name() { return name; }

        Buffer bytes() { return bytes; }
    }

    /**
     * The files dropped on one endpoint, oldest first: an immutable list that a drop or a removal replaces whole under this
     * inbox's monitor, and that a reader takes without it.
     */
    private static final class Inbox {
        /** The inbox of an endpoint nothing was dropped on: read, never written. */
        static final Inbox NONE = new Inbox();

        private volatile List<Dropped> files = List.of();   // replaced under this, read without it

        synchronized void drop(Dropped file) {
            List<Dropped> next = new ArrayList<>(files);
            next.removeIf(f -> f.name().equals(file.name()));
            next.add(file);
            files = List.copyOf(next);
        }

        List<Dropped> files() { return files; }

        synchronized void remove(Dropped file) {
            List<Dropped> next = new ArrayList<>(files);
            next.remove(file);
            files = List.copyOf(next);
        }
    }

    /** A consumer's rounds: every {@link #ROUND} on the injected timer, each on a virtual thread of its own. */
    private final class Poller {
        private final String endpoint;
        private final Running running;
        private final Drain drain;
        private final Set<Dropped> refused = ConcurrentHashMap.newKeySet();
        private final Promise<Void> broken = Promise.promise();
        private Timer.Cancellable next;   // guarded by this
        private boolean stopped;          // guarded by this

        Poller(String endpoint, Running running, Drain drain) {
            this.endpoint = endpoint;
            this.running = running;
            this.drain = drain;
        }

        /** Drops the fixtures {@code glob} matches, in name order: regular files of its directory whose name matches its last segment. */
        void feed(Optional<Path> glob) throws IOException {
            if (glob.isEmpty()) return;
            Path dir = glob.get().getParent();
            PathMatcher matcher = dir.getFileSystem().getPathMatcher("glob:" + glob.get().getFileName());
            List<Path> fixtures;
            try (Stream<Path> listed = Files.list(dir)) {
                fixtures = listed.filter(p -> Files.isRegularFile(p) && matcher.matches(p.getFileName())).sorted().toList();
            }
            for (Path fixture : fixtures) drop(endpoint, fixture.getFileName().toString(), Buffer.buffer(Files.readAllBytes(fixture)));
        }

        synchronized void start() { next = timer.schedule(Duration.ZERO, this::fire); }

        synchronized void stop() {
            stopped = true;
            if (next != null) next.cancel();
        }

        private synchronized void schedule() {
            if (!stopped) next = timer.schedule(ROUND, this::fire);
        }

        /**
         * The timer's task: the round runs on a virtual thread, held by the drain so a stop waits for its removal. A round
         * fired as it was cancelled takes no file: it sees the stop before its first.
         */
        private void fire() {
            drain.hold();
            Thread.ofVirtual().name("mock-round").start(this::round);
        }

        private synchronized boolean stopped() { return stopped; }

        private void round() {
            try {
                if (down.contains(endpoint)) {
                    if (!stopped()) broken.tryFail(new IllegalStateException("the partner of endpoint '" + endpoint + "' is down"));
                    return;
                }
                for (Dropped file : inbox(endpoint).files()) {
                    if (stopped()) break;   // stop takes no new file
                    if (refused.contains(file)) continue;
                    if (!take(file)) break;
                }
            } finally {
                drain.release();
                if (!broken.future().isComplete()) schedule();   // a broken consumer polls no more
            }
        }

        /** Delivers one file; whether the round goes on. */
        private boolean take(Dropped file) {
            Function<Envelope, Future<Ack>> handler = running.enter().apply(Headers.empty()).otherwiseEmpty().await();
            if (handler == null) return false;   // not entered: kept, the round ends
            String id = ids.next();
            Future<Body> written = blobs.write(BlobKey.body(id, 0), file.bytes(), running.maxBodyBytes());
            written.otherwiseEmpty().await();
            if (written.failed()) return refuse(file);   // above the flow's maxBodyBytes: refused finally, as the real one does
            Ack ack = handler.apply(Envelope.ingress(id, running.flow(), Headers.empty(), written.result())).otherwiseEmpty().await();
            return switch (ack) {
                case Ack.Accepted a -> removed(file);
                case Ack.Reply r -> removed(file);
                case Ack.Nack n when n.retryable() -> false;
                case Ack.Nack n -> refuse(file);
                case null -> false;   // the handler threw, answered null or its answer failed: kept, the round ends
            };
        }

        /** A final refusal: kept, never delivered again to this consumer. */
        private boolean refuse(Dropped file) {
            refused.add(file);
            return true;
        }

        private boolean removed(Dropped file) {
            inbox(endpoint).remove(file);
            return true;
        }
    }

    @Override
    public Producer producer(Outbound out) {
        Objects.requireNonNull(out, "out");
        String name = key(out.connection());
        List<Envelope> mine = sentTo.computeIfAbsent(name, k -> new CopyOnWriteArrayList<>());
        List<Call> called = callsTo.computeIfAbsent(name, k -> new CopyOnWriteArrayList<>());
        AtomicLong count = sends.computeIfAbsent(name, k -> new AtomicLong());
        return new Producer() {
            @Override public Future<Envelope> send(Envelope e, Call call, Deadline d) {
                Duration left = d.remaining();
                if (!left.isPositive()) return Future.failedFuture(new NackException("deadline passed: mock " + name + " did not send message " + e.id(), true));
                return cutAt(d, left, () -> send(e, call));
            }

            @Override public Future<Envelope> send(Envelope e, Call call) {
                Objects.requireNonNull(call, "call");
                sent.add(e);
                called.add(call);   // before the envelope: whoever finds the send finds its call
                mine.add(e);
                Behaviour b = behaviours.getOrDefault(name, Behaviour.ECHO);
                long n = count.incrementAndGet();
                return after(b.delay(), () -> {
                    if (b.failsOn(n)) return Future.failedFuture(failure(name, b.fail().orElseThrow()));
                    Running running = handlers.get(name);
                    if (running != null) return running.enter().apply(e.headers()).compose(handler -> deliver(handler, e));
                    return b.reply().map(fixture -> reply(e, fixture, call.maxReplyBytes())).orElse(Future.succeededFuture(e));
                });
            }
            @Override public Future<Void> close() { return Future.succeededFuture(); }
        };
    }

    @Override
    public Future<Health> health() {
        return Future.succeededFuture(handlers.isEmpty() ? Health.down("no consumer running") : Health.up());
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
            Thread.ofVirtual().name("mock-handler").start(() -> Future.<Ack>future(p -> handler.apply(e).onComplete(p)).onComplete(answer));
            return answer.future();
        }

        /** Holds the drain for a round: a stop completes only after the round's {@link #release}. */
        synchronized void hold() { open++; }

        void release() {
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

    /**
     * {@code send}'s outcome, unless {@code d} — {@code left} at the start, re-read each time the timer fires, re-armed while
     * time is left — runs out first: then a retryable Nack. Armed before {@code send} runs, cancelled once its future settles.
     */
    private Future<Envelope> cutAt(Deadline d, Duration left, java.util.function.Supplier<Future<Envelope>> send) {
        Promise<Envelope> out = Promise.promise();
        AtomicReference<Timer.Cancellable> armed = new AtomicReference<>();
        Runnable[] reread = new Runnable[1];
        reread[0] = () -> {
            if (out.future().isComplete()) return;
            Duration now = d.remaining();
            if (now.isPositive()) armed.set(timer.schedule(now, reread[0]));
            else out.tryFail(new NackException("deadline passed: the mock's send was cut", true));
        };
        armed.set(timer.schedule(left, reread[0]));
        send.get().onComplete(settled -> {
            armed.get().cancel();
            if (settled.succeeded()) out.tryComplete(settled.result());
            else out.tryFail(settled.cause());
        });
        return out.future();
    }

    private <T> Future<T> after(java.time.Duration delay, java.util.function.Supplier<Future<T>> then) {
        if (delay.isZero()) return then.get();
        Promise<T> p = Promise.promise();
        timer.schedule(delay, () -> then.get().onComplete(p));
        return p.future();
    }

    /** The handler's answer to {@code e} as the partner receives it, its message id carried; an Accepted answers {@code e} as given. */
    private static Future<Envelope> deliver(Function<Envelope, Future<Ack>> handler, Envelope e) {
        return handler.apply(e.withOutboundId()).compose(ack -> switch (ack) {
            case Ack.Reply r -> Future.succeededFuture(r.reply());
            case Ack.Accepted a -> Future.succeededFuture(e);
            case Ack.Nack n -> Future.failedFuture(new NackException(n.reason(), n.retryable()));
        });
    }

    /**
     * The fixture as the next step's body, under {@link Envelope#nextKey()} (the run's own from its second attempt on), at most
     * {@code maxReplyBytes}; the content type from the file's extension.
     */
    private Future<Envelope> reply(Envelope e, Path fixture, long maxReplyBytes) {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(fixture);
        } catch (IOException x) {
            return Future.failedFuture(new IllegalStateException("mock reply fixture cannot be read: " + fixture, x));
        }
        return blobs.write(e.nextKey(), Buffer.buffer(bytes), maxReplyBytes)
                .map(body -> e.next(body).withHeader(Envelope.H_CONTENT_TYPE, contentType(fixture)));
    }

    static String contentType(Path fixture) {
        String name = fixture.getFileName().toString();
        if (name.endsWith(".xml")) return "application/xml";
        if (name.endsWith(".json")) return "application/json";
        if (name.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    static NackException failure(String endpoint, Behaviour.Failure failure) {
        return switch (failure) {
            case Behaviour.Status s -> new NackException("mock " + endpoint + " answered " + s.code(), s.retryable());
            case Behaviour.Fault f -> new NackException("mock " + endpoint + " " + f.name().toLowerCase(java.util.Locale.ROOT), f.retryable());
            case Behaviour.Condition c -> c.failure("mock " + endpoint + " met " + c);
        };
    }
}
