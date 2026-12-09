package dev.rail8.components.http;

import dev.rail8.api.Ack;
import dev.rail8.api.Body;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Envelope;
import dev.rail8.api.Fault;
import dev.rail8.api.Headers;
import dev.rail8.api.Key;
import dev.rail8.api.NackException;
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
import dev.rail8.api.adapter.RetryCondition;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.adapter.Use;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Escape;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import dev.rail8.api.text.Ref;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpClosedException;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import org.jspecify.annotations.Nullable;

import java.net.SocketException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/**
 * The {@code http} adapter: its inputs take requests on the node's HTTP port, its connections send over the Vert.x client.
 *
 * <p><b>Input</b> (the flow form's {@code address}; no connection): it takes requests on the node's HTTP port
 * ({@link HttpIngress}) under the prefix {@value #PREFIX}, at {@code /http} followed by its {@code address}, such as
 * {@code /http/orders}; the port's verticle owns the socket and the input never runs a pipeline on its event loop. A request
 * at the path is paused and arrives first ({@link InputScope#arrive}) with what the port read from its head
 * ({@link HttpIngress#presented}), before any byte of its body is read: a {@link Refused} caller gets the refusal's answer
 * ({@link HttpIngress#refuse}) and nothing is stored, any other failure of the arrival is 500 with a fixed text. An arrived
 * request is answered 405 for a method other than POST and PUT, 413 when it declares a body above the input's largest, and is
 * otherwise delivered: the node streams its body into the blob store (413 above the largest body; a store that fails otherwise
 * is 500 with a fixed text, its failure logged at WARNING), builds the envelope (the request headers, {@link #METHOD} /
 * {@link #PATH} props) and runs the flow on a virtual thread of its own. The answer follows the {@link Ack}: {@code Reply} →
 * its {@link #STATUS} prop or 200, with the reply's headers and its body streamed, {@code Accepted} → 202 with
 * {@code x-message-id}, a retryable {@code Nack} → 503 + {@code Retry-After}, a final one → 400. A failed flow (a sync flow's
 * error reaches the caller) is answered by the failure's {@link Fault.Kind}: {@code MALFORMED} 400, {@code INVALID} 422,
 * {@code DOWNSTREAM} 503 + {@code Retry-After} when retryable ({@link NackException}, {@link HttpStatusException}) else 502,
 * {@code INTERNAL} and any failure that is no {@link Fault} 500 — with {@code x-message-id} and, as {@code text/plain}, a
 * fixed text per status that says what kind of fault it was and nothing of the failure. The failure itself is logged with
 * the message's id and flow (INFO for a 4xx, WARNING with its stack for a 5xx) and is in the message's history. The node's
 * HTTP port has removed the headers that carry a caller's proof ({@link HttpIngress#PROOF_HEADERS}) and cut the platform's
 * own cookies ({@link #PLATFORM_COOKIES}) from the request's {@code cookie} before the input gets it, and a reply's
 * {@code set-cookie} of one of those cookies is never sent; other cookies pass. A request the node no longer hands to the
 * flow, as the input stops, gets the answer of a busy refusal. Its stop closes its mount: no request reaches it from then on,
 * and the stop completes once the requests it took have answered their senders, or at the node's stop deadline.
 *
 * <p><b>Connection</b> (the connection's {@code url}, {@code timeoutMs} and {@code poolSize}; each send step's {@code path},
 * and the step's largest reply): one client per connection with its connection pool, shared by every flow that sends through
 * it. A send without {@code path} goes to {@code url} as it is. A send with one goes to {@code url} with the path joined to the
 * url's own path, the url's query kept: {@code https://h/api?k=1} and {@code /orders} give {@code https://h/api/orders?k=1}.
 * The joined URI is parsed once and the request is built from its parts (host, port, path and query, TLS for https); a path
 * that is not a path from {@code /}, holds a query or a fragment, does not parse, or once its dot segments are resolved
 * ({@code %2e} read as {@code .}) leaves the url's path, host, port or scheme fails the send with a {@link Fault} of kind
 * {@link Fault.Kind#INVALID}, nothing sent; its message never quotes the url. The url's user info is never sent, with a path
 * or without, as Vert.x never sends it. A send POSTs the envelope's body — streamed from {@link Body#open()}, so a retry
 * re-opens it — with the envelope's headers (hop-by-hop ones aside), among them its message id as {@code x-message-id}. It is
 * cut at the message's deadline on the node's {@link Timer} — the request reset — and a {@code timeoutMs} expiry fails as a
 * cut does, a retryable {@link NackException}: it covers the wait for a connection as well as the answer, so a send can time
 * out before its request was written. The wait for a pooled connection is bounded by {@code timeoutMs} and by the cut only, so
 * a deadline that grows meanwhile (a renewed fence) keeps the send waiting, and a wait that reaches the deadline is cut, not
 * timed out. A 2xx response is the reply ({@link Dispatch#reply}: its body the next step's,
 * with the response headers and the {@link #STATUS} prop), 503 and 429 fail with a retryable {@link NackException}, any other
 * non-2xx with {@link HttpStatusException}. Either failure names the status and the connection only; the response body is
 * read to its end and dropped. A connection that is refused, reset or closed before the answer, or whose host is unknown,
 * fails the send with the client's own failure, carried so that it meets the {@code connection} condition: no Nack and no
 * {@link dev.rail8.api.Fault}, so a step that lists no retry conditions answers and records it as before.
 *
 * <p><b>Retry conditions</b> a send step may list in its {@code retryOn}: {@code connection}, {@code timeout} and
 * {@code status}, which takes the status codes from 100 to 599; by default all three, {@code status} with
 * {@code 429,500-599}. Every non-2xx answer meets {@code status} with its code ({@link HttpStatusException}, which a 503 or
 * 429 Nack carries as its cause); a {@code timeoutMs} or connect-timeout expiry meets {@code timeout}; a refused, reset or
 * closed connection, or an unknown host, meets {@code connection}. The cut at the message's deadline meets none, also when
 * the send still waited for a connection: it is the run's own time limit.
 *
 * @since 0.5
 */
public final class HttpAdapter implements Receives, Sends {

    /** The adapter's type, as an endpoint names it. */
    public static final String TYPE = "http";
    /** The request's method on an ingress envelope. */
    public static final Key<String> METHOD = new Key<>("http.method");
    /** The request's path on an ingress envelope: the prefix and the address, such as {@code /http/orders}. */
    public static final Key<String> PATH = new Key<>("http.path");
    /** The adapter's prefix on the node's HTTP port. */
    public static final String PREFIX = "/" + TYPE;
    /** The response status on a reply envelope. */
    public static final Key<Integer> STATUS = new Key<>("http.status");
    /** The header carrying the message id on a 202, and on every request a connection sends ({@link Envelope#H_MESSAGE_ID}). */
    public static final String H_MESSAGE_ID = Envelope.H_MESSAGE_ID;
    /**
     * The names of the cookies of the node's own UI ({@link HttpIngress#PLATFORM_COOKIES}): the port cuts them from a
     * request's {@code cookie}, and an input never sends a reply's {@code set-cookie} of one of them.
     */
    public static final Set<String> PLATFORM_COOKIES = HttpIngress.PLATFORM_COOKIES;
    /** The text of the 500 an input answers when the request's body could not be stored. */
    static final String NOT_STORED = "the message could not be stored";

    private static final System.Logger LOG = System.getLogger(HttpAdapter.class.getName());

    private static final Set<String> HOP_BY_HOP = Set.of("content-length", "transfer-encoding", "connection", "host", "keep-alive", "upgrade", "expect", "te", "trailer", "proxy-authorization", "proxy-authenticate");
    /** A URL without user info: no {@code @} between {@code //} and the path, query or fragment. */
    static final String NO_USER_INFO = "[A-Za-z][A-Za-z0-9+.-]*://[^/?#@]+([/?#].*)?";

    /** Where the partner is. Required, so a connection reads it with {@code get}. */
    static final Field<String> URL = Field.text("url", "URL", "The http or https URL requests are posted to: scheme, host, port and a path prefix, "
            + "such as https://partner.example/api. No user name or password in it.").required().pattern(NO_USER_INFO).out().server();
    /** How long a request may take. It has a default, so it is always set. */
    static final Field<Long> TIMEOUT_MS = Field.integer("timeoutMs", "Timeout (ms)", "How long a request may take, in milliseconds, waiting for a connection included.")
            .range(1, Integer.MAX_VALUE).byDefault(30_000).out();
    /** How many connections the client keeps open to the partner. It has a default, so it is always set. */
    static final Field<Long> POOL_SIZE = Field.integer("poolSize", "Pool size", "How many connections to the party are kept open at most.")
            .range(1, Integer.MAX_VALUE).byDefault(8).out();
    /** A send step's path under the connection's url. Optional, so a send reads it with {@code find}. */
    static final Field<String> SEND_PATH = Field.text("path", "Path", "The path a send goes to, joined to the path of the connection's URL, such as /orders. "
            + "None: the URL as it is.").pattern("/.*").expression(Escape.PATH).out();

    /**
     * The forms: the connection says where the partner is (url, timeout, pool), the flow says the input's address and the
     * path of a send. A caller reaches no connection; a send always does.
     */
    static final Forms FORMS = new Forms(
            Settings.of(URL, TIMEOUT_MS, POOL_SIZE),
            Settings.of(HttpIngress.ADDRESS, SEND_PATH),
            Map.of(Direction.IN, Forms.Reach.NO_CONNECTION, Direction.OUT, Forms.Reach.CONNECTION));

    /** The retry condition every non-2xx answer meets, with its status as the code. */
    static final String STATUS_CONDITION = "status";
    /** The retry condition a {@code timeoutMs} or connect-timeout expiry meets. */
    static final String TIMEOUT_CONDITION = "timeout";
    /** The retry condition a refused, reset or closed connection, or an unknown host, meets. */
    static final String CONNECTION_CONDITION = "connection";

    /** The start of every phrase that refuses a send for one of its settings, naming the connection, flow, step and setting. */
    static final String REFUSED_SETTING = "connection '{connection}', flow '{flow}', step '{step}': the setting '{setting}' ";

    /**
     * What the adapter is: its title; its forms; a receive side that listens on the node's HTTP port, answers a message with a
     * 202 or the flow's reply, and is handed every kind of credential the port reads; a send side whose every send ends with the
     * partner's reply, limited per partner by the connection's url, and which offers the retry conditions {@code connection},
     * {@code timeout} and {@code status}; and every phrase it says.
     */
    static final Description DESCRIPTION = Description.of(TYPE, Adapter.API)
            .title("HTTP")
            .forms(FORMS)
            .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).onNodePort().presents(HttpIngress.READS.toArray(CredentialKind[]::new)))
            .send(SendSide.of(Exchange.REQUEST_REPLY).target(URL).retryOn(
                    RetryCondition.of(CONNECTION_CONDITION, "Connection failed").byDefault(),
                    RetryCondition.of(TIMEOUT_CONDITION, "Timed out").byDefault(),
                    RetryCondition.coded(STATUS_CONDITION, "Status code", 100, 599).byDefault("429,500-599")))
            .phrase("deadline-passed", "deadline passed: message {message} not sent to {connection}")
            .phrase("path-form", REFUSED_SETTING + "must be a path from /, without a query or fragment")
            .phrase("url-without-host", REFUSED_SETTING + "takes no path: it does not parse as a URI with a host")
            .phrase("url-not-http", REFUSED_SETTING + "is no http(s) URL")
            .phrase("path-unparsable", REFUSED_SETTING + "does not parse joined to the url: {path}")
            .phrase("path-leaves-url", REFUSED_SETTING + "leaves the url's path: {path}")
            .phrase("request-timed-out", "HTTP request to {connection} timed out")
            .phrase("request-cut", "deadline passed: the HTTP request to {connection} was cut")
            .phrase("status", HttpStatusException.STATUS)
            .phrase("status-from", HttpStatusException.STATUS_FROM)
            .build();

    @Override
    public Description describe() {
        return DESCRIPTION;
    }

    /** The receive part of one input. It opens nothing until the node starts it. */
    @Override
    public Receive receive(InputScope input) {
        return new Input(input);
    }

    /**
     * The send part of one connection, shared by every flow that sends through it.
     *
     * @throws IllegalArgumentException for a url the client cannot send to (a scheme other than http and https, none, a port
     *                                  that is no number), naming the connection and its setting {@code url}, never the url,
     *                                  which may carry a password, and with no cause
     */
    @Override
    public Send send(ConnectionScope connection) {
        return new Connection(connection);
    }

    /** The request's headers as the envelope's, names lower-cased; hop-by-hop ones left out. */
    static Headers headers(MultiMap raw) {
        Map<String, String> m = new HashMap<>();
        raw.forEach((k, v) -> { String name = k.toLowerCase(Locale.ROOT); if (!HOP_BY_HOP.contains(name)) m.put(name, v); });
        return new Headers(m);
    }

    /** Whether the reply header {@code name}: {@code value} sets one of the {@link #PLATFORM_COOKIES} ({@link HttpIngress#platformCookie}). */
    static boolean setsAPlatformCookie(String name, String value) {
        return "set-cookie".equalsIgnoreCase(name) && HttpIngress.platformCookie(value);
    }

    /**
     * The text a failed flow's answer carries, by its {@link #status}: the kind of fault, never the failure's own message,
     * which may name the flow's steps, its partners or its data.
     */
    static String failedText(int status) {
        return switch (status) {
            case 400 -> "the message cannot be read";
            case 422 -> "the message is invalid";
            case 502 -> "the receiver refused the message";
            case 503 -> "the receiver cannot be reached now";
            default -> "the flow failed";
        };
    }

    /**
     * The status an input answers its sender with, also {@code rail8 test}'s {@code expect.status}: a flow that failed by its
     * failure's {@link Fault.Kind} — {@code MALFORMED} 400, {@code INVALID} 422, {@code DOWNSTREAM} 503 when the failure says
     * the sender may try again ({@link NackException}, {@link HttpStatusException}) else 502, {@code INTERNAL} and a failure
     * that is no {@link Fault} 500; else its {@link Ack}: {@code Accepted} 202, a retryable {@code Nack} 503, a final one 400,
     * a {@code Reply} its {@link #STATUS} prop or 200.
     *
     * @param ack     the flow's answer; read only when {@code failure} is null
     * @param failure what the flow failed with; null when it answered {@code ack}
     */
    public static int status(@Nullable Ack ack, @Nullable Throwable failure) {
        if (failure != null) {
            // a downstream failure says itself whether the sender may try again
            boolean retryable = failure instanceof NackException nack ? nack.retryable() : failure instanceof HttpStatusException partner && partner.retryable();
            return !(failure instanceof Fault fault) ? 500 : switch (fault.kind()) {
                case MALFORMED -> 400;
                case INVALID -> 422;
                case DOWNSTREAM -> retryable ? 503 : 502;
                case INTERNAL -> 500;
            };
        }
        return switch (java.util.Objects.requireNonNull(ack, "ack")) {
            case Ack.Accepted a -> 202;
            case Ack.Nack n -> n.retryable() ? 503 : 400;
            case Ack.Reply r -> r.reply().get(STATUS).orElse(200);
        };
    }

    // --- input

    /** The receive part of one input: its callers' requests, mounted on the node's HTTP port. */
    static final class Input implements Receive.Listener {
        private final InputScope input;
        private final HttpIngress http;
        private final long maxBodyBytes;
        private volatile HttpIngress.@Nullable Mount mount;

        Input(InputScope input) {
            this.input = input;
            this.http = input.adapter().http();
            this.maxBodyBytes = input.maxBodyBytes();
        }

        /** Mounts the input on the node's HTTP port; fails as the mount fails (the path is held, no port is open). */
        @Override
        public Future<Void> start() {
            return http.mount(input, this::handle).map(mounted -> {
                mount = mounted;
                return null;
            });
        }

        /** Takes no new request, and completes once the requests it took have answered their senders, or at the node's stop deadline. */
        @Override
        public Future<Void> stop() {
            HttpIngress.Mount m = mount;
            mount = null;
            return m == null ? Future.succeededFuture() : m.close();
        }

        /** On the event loop, before any of the body is read: the request stays paused until its arrival is decided. */
        private void handle(HttpServerRequest req) {
            req.pause();
            Future<Arrival> arrived;
            try {
                arrived = input.arrive(http.presented(req));
            } catch (RuntimeException failed) {
                arrived = Future.failedFuture(failed);
            }
            arrived.onComplete(decided -> {
                if (decided.succeeded()) {
                    try {
                        take(req, decided.result());
                    } catch (RuntimeException thrown) {   // no port is left to answer for a callback: this does
                        LOG.log(System.Logger.Level.WARNING, "a request of flow " + input.flow() + " failed before its body was stored", thrown);
                        if (!req.response().headWritten()) req.response().setStatusCode(500).putHeader("content-type", "text/plain").end(failedText(500));
                        else req.response().reset();
                    }
                } else if (decided.cause() instanceof Refused refused) {
                    http.refuse(req, refused);
                } else {
                    LOG.log(System.Logger.Level.WARNING, "the arrival of a message of flow " + input.flow() + " failed", decided.cause());
                    req.response().setStatusCode(500).putHeader("content-type", "text/plain").end(failedText(500));
                }
            });
        }

        /** An arrived request, still paused: refused by its method or declared size, else delivered and answered by its outcome. */
        private void take(HttpServerRequest req, Arrival arrival) {
            HttpServerResponse res = req.response();
            if (req.method() != HttpMethod.POST && req.method() != HttpMethod.PUT) {
                res.setStatusCode(405).putHeader("allow", "POST, PUT").end();
                req.resume();   // its body, if any, is read and dropped; the arrival is never delivered and lapses
                return;
            }
            String declared = req.getHeader("content-length");
            if (declared != null && Long.parseLong(declared) > maxBodyBytes) {
                res.setStatusCode(413).end("body above " + maxBodyBytes + " bytes");
                req.resume();
                return;
            }
            Props props = new Props(Map.of(METHOD.name(), req.method().name(), PATH.name(), req.path()));
            arrival.deliver(headers(req.headers()), props, req).onComplete(done -> answer(req, arrival, done));
        }

        /** The outcome of one delivery, as the answer to its sender. */
        private void answer(HttpServerRequest req, Arrival arrival, AsyncResult<Ack> done) {
            HttpServerResponse res = req.response();
            if (done.failed()) {
                switch (done.cause()) {
                    case Refused refused -> http.refuse(req, refused);   // the input began to stop before the flow got the message
                    case BodyNotTaken notTaken when notTaken.getCause() instanceof BodyTooLargeException ->
                            res.setStatusCode(413).end("body above " + maxBodyBytes + " bytes");
                    case BodyNotTaken notTaken -> {
                        LOG.log(System.Logger.Level.WARNING, "message " + arrival.messageId() + " of flow " + input.flow() + ": its body could not be stored",
                                notTaken.getCause());
                        res.setStatusCode(500).putHeader("content-type", "text/plain").end(NOT_STORED);
                    }
                    default -> failed(res, arrival.messageId(), done.cause());
                }
                return;
            }
            Ack ack = done.result();
            int status = status(ack, null);
            switch (ack) {
                case Ack.Accepted a -> res.setStatusCode(status).putHeader(H_MESSAGE_ID, a.messageId()).end();
                case Ack.Nack n -> {
                    if (n.retryable()) res.putHeader("retry-after", "1");
                    res.setStatusCode(status).end(n.reason());
                }
                case Ack.Reply r -> {
                    Envelope reply = r.reply();
                    res.setStatusCode(status);
                    reply.headers().asMap().forEach((k, v) -> { if (!HOP_BY_HOP.contains(k) && !setsAPlatformCookie(k, v)) res.putHeader(k, v); });
                    res.putHeader("content-length", String.valueOf(reply.body().size()));
                    reply.body().open().pipeTo(res);
                }
            }
        }

        /** A flow that failed: its status and fixed text, with the message's id; the failure logged. */
        private void failed(HttpServerResponse res, String id, Throwable failure) {
            int status = status(null, failure);
            String what = "message " + id + " of flow " + input.flow() + " answered " + status + ": " + failure;
            if (status < 500) LOG.log(System.Logger.Level.INFO, what);
            else LOG.log(System.Logger.Level.WARNING, what, failure);
            if (status == 503) res.putHeader("retry-after", "1");
            res.setStatusCode(status).putHeader(H_MESSAGE_ID, id).putHeader("content-type", "text/plain").end(failedText(status));
        }
    }

    // --- connection

    /** The send part of one connection: an HTTP client with a connection pool of its own. */
    static final class Connection implements Send {
        private final String name;
        private final String url;
        private final @Nullable URI base;   // the url parsed once; null when java.net.URI reads no host from it: a send with a path fails
        private final long timeoutMs;
        private final Timer timer;
        private final HttpClientAgent client;

        Connection(ConnectionScope connection) {
            this.name = connection.key();
            this.url = connection.get(URL);
            try {
                new RequestOptions().setAbsoluteURI(url);
            } catch (RuntimeException unparsable) {   // VertxException "Invalid url: <url>" or a bare IAE: both would leak or say nothing
                throw new IllegalArgumentException("connection '" + name + "': the setting 'url' is no http(s) URL the producer can send to");
            }
            this.base = parsed(url);
            this.timeoutMs = connection.get(TIMEOUT_MS);
            this.timer = connection.adapter().timer();
            this.client = connection.adapter().vertx().createHttpClient(new HttpClientOptions(),
                    new PoolOptions().setHttp1MaxSize(Math.toIntExact(connection.get(POOL_SIZE))));
        }

        private static @Nullable URI parsed(String url) {
            try {
                URI u = new URI(url);
                return u.getHost() == null ? null : u;
            } catch (URISyntaxException unparsable) {
                return null;
            }
        }

        /**
         * One send, bounded by the message's deadline: a path refused fails it before the deadline is read; no time left — no
         * request, a retryable Nack; else the request's connect timeout, which bounds the wait for a pooled connection, is
         * {@code timeoutMs}, and a timer at what is left re-reads the deadline: time left again (it grew), it is re-armed; none, the send is cut — the
         * request reset (one not yet obtained is reset unsent), no reply stored once the cut fires while the reply is still
         * streaming (a reply already received whole may still be stored: a race), the send failed with the same retryable Nack
         * as a {@code timeoutMs} one. A timer that refuses the cut fails the send with its own exception, nothing sent. The timer
         * is cancelled once the send settles.
         */
        @Override
        public Future<Envelope> send(Envelope out, Use use, Dispatch message) {
            RequestOptions options;
            try {
                options = target(use);
            } catch (PathRefused refused) {
                return Future.failedFuture(refused);
            }
            Duration left = message.deadline().remaining();
            if (!left.isPositive()) return Future.failedFuture(new NackException(DESCRIPTION.say("deadline-passed",
                    "message", out.id(), "connection", Ref.connection(name)), true));
            Cut cut = new Cut(message);
            try {
                cut.arm(left);   // before the request exists: a cut that comes first resets it unsent
            } catch (RuntimeException refused) {   // the timer refused it: a refusal is a failed future, nothing sent
                return Future.failedFuture(refused);
            }
            options.setConnectTimeout(timeoutMs).setIdleTimeout(timeoutMs);
            Future<Envelope> sent = request(out, options, message, cut).recover(failure -> Future.failedFuture(classified(failure)));
            return cut.watch(sent);
        }

        /**
         * A refusal of {@code use}'s send for the setting {@code field}: the phrase {@code code} says what is wrong with it, and
         * {@code more} gives the arguments of its own placeholders, as pairs.
         */
        private PathRefused refused(Use use, String code, Field<String> field, Object... more) {
            Object[] whose = {"connection", Ref.connection(name), "flow", Ref.flow(use.flow()), "step", use.step(), "setting", Ref.setting(field.name())};
            Object[] args = Arrays.copyOf(whose, whose.length + more.length);
            System.arraycopy(more, 0, args, whose.length, more.length);
            return new PathRefused(DESCRIPTION.say(code, args));
        }

        /**
         * The POST of a send: to {@code url} as it is without a {@code path}; with one, to the url with the path joined to the
         * url's path and its query kept, built from the parts of the one joined URI.
         *
         * @throws PathRefused when the path is not a path from {@code /}, holds a query or fragment, does not parse, or the
         *                     joined URI leaves the url's scheme, host, port or path
         */
        private RequestOptions target(Use use) {
            String path = use.find(SEND_PATH);
            RequestOptions options = new RequestOptions().setMethod(HttpMethod.POST);
            if (path == null) return options.setAbsoluteURI(url);
            if (!path.startsWith("/") || path.indexOf('?') >= 0 || path.indexOf('#') >= 0) {
                throw refused(use, "path-form", SEND_PATH);
            }
            URI base = this.base;
            if (base == null) throw refused(use, "url-without-host", URL);
            String scheme = base.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) throw refused(use, "url-not-http", URL);
            String prefix = Optional.ofNullable(base.getRawPath()).orElse("");
            if (prefix.endsWith("/")) prefix = prefix.substring(0, prefix.length() - 1);
            URI joined;
            try {
                // %2e is an encoded dot: read as one, so a dot segment cannot pass encoded
                String dotted = path.replace("%2e", ".").replace("%2E", ".");
                joined = new URI(base.getScheme() + "://" + base.getRawAuthority() + prefix + dotted
                        + (base.getRawQuery() == null ? "" : "?" + base.getRawQuery())).normalize();
            } catch (URISyntaxException unparsable) {
                throw refused(use, "path-unparsable", SEND_PATH, "path", path);
            }
            int port = port(base);
            if (!scheme.equalsIgnoreCase(joined.getScheme()) || !base.getHost().equalsIgnoreCase(String.valueOf(joined.getHost()))
                    || port != port(joined) || !joined.getRawPath().startsWith(prefix + "/")
                    || joined.getRawPath().equals("/..") || joined.getRawPath().startsWith("/../")) {   // a dot segment normalize() keeps above the root
                throw refused(use, "path-leaves-url", SEND_PATH, "path", path);
            }
            return options.setSsl(scheme.equals("https")).setHost(joined.getHost()).setPort(port)
                    .setURI(joined.getRawPath() + (joined.getRawQuery() == null ? "" : "?" + joined.getRawQuery()));
        }

        /** The port of {@code u}, its scheme's default (443 for https, else 80) when it names none. */
        private static int port(URI u) {
            return u.getPort() != -1 ? u.getPort() : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
        }

        /** POSTs {@code out} under {@code options}; a request obtained after the cut is reset unsent. */
        private Future<Envelope> request(Envelope out, RequestOptions options, Dispatch message, Cut cut) {
            return client.request(options).compose(req -> {
                if (!cut.obtained(req)) return Future.failedFuture(cut.failure());   // cut before it was obtained: reset unsent
                out.headers().asMap().forEach((k, v) -> { if (!HOP_BY_HOP.contains(k)) req.putHeader(k, v); });
                req.putHeader("content-length", String.valueOf(out.body().size()));
                // Registered before the send, so it runs in the event-loop callback that delivers the response: nothing flows
                // until reply() attached its handlers (the store resumes a 2xx reply, drain() any other), which runs a deferred
                // task later; otherwise a small reply could end unheard in between ("Response already ended") and be sent again by a retry.
                req.response().onSuccess(HttpClientResponse::pause);
                return req.send(out.body().open());
            }).compose(res -> reply(out, message, res));   // a cut resets the request: a reply still streaming fails its store write
        }

        /**
         * A {@code timeoutMs} (or connect timeout) expiry is the same retryable Nack as a cut send, naming the connection only,
         * its cause the {@code timeout} condition met, which keeps nothing of the client's failure: that names the request's
         * path and query. A refused, reset or closed connection or an unknown host is the client's failure as it reads, carried
         * as the {@code connection} condition met ({@link ConnectionFailed}). Any other failure as it is.
         */
        private Throwable classified(Throwable failure) {
            if (failure instanceof TimeoutException || failure instanceof io.netty.channel.ConnectTimeoutException) {
                return met(DESCRIPTION.say("request-timed-out", "connection", Ref.connection(name)), TIMEOUT_CONDITION);
            }
            if (failure instanceof SocketException || failure instanceof UnknownHostException || failure instanceof HttpClosedException) {
                return new ConnectionFailed(failure);
            }
            return failure;
        }

        /** A retryable Nack of {@code reason}, its cause the condition {@code condition} met. */
        private static NackException met(Phrase reason, String condition) {
            NackException nack = new NackException(reason, true);
            nack.initCause(new ConditionMet(condition));
            return nack;
        }

        private Future<Envelope> reply(Envelope out, Dispatch message, HttpClientResponse res) {
            int status = res.statusCode();
            if (status / 100 == 2) return message.reply(headers(res.headers()), out.props().with(STATUS, status), out.keys(), res);
            return drain(res).compose(drained -> {
                if (status == 503 || status == 429) {
                    NackException nack = new NackException(HttpStatusException.phrase(status, name), true);
                    nack.initCause(new HttpStatusException(status, name));
                    return Future.failedFuture(nack);
                }
                return Future.failedFuture(new HttpStatusException(status, name));
            });
        }

        /** Reads the response body to its end, or its failure, and drops every byte. */
        private static Future<Void> drain(HttpClientResponse res) {
            Promise<Void> done = Promise.promise();
            res.exceptionHandler(x -> done.tryComplete());
            res.endHandler(v -> done.tryComplete());
            res.handler(chunk -> {});
            res.resume();
            return done.future();
        }

        @Override
        public Future<Void> close() {
            return client.close();
        }

        /**
         * One send's cut: a timer at what its deadline has left re-reads it — re-armed while time is left, else the send is cut:
         * the request reset (or, not yet obtained, reset when it is) and the send failed with a retryable Nack.
         */
        private final class Cut {
            private final Dispatch message;
            private final Promise<Envelope> out = Promise.promise();
            private Timer.@Nullable Cancellable armed;    // guarded by this
            private @Nullable HttpClientRequest request;  // guarded by this: once obtained
            private boolean cut;                          // guarded by this

            Cut(Dispatch message) {
                this.message = message;
            }

            void arm(Duration left) {
                Timer.Cancellable next = timer.schedule(left, this::reread);
                synchronized (this) {
                    armed = next;
                }
            }

            private void reread() {
                if (out.future().isComplete()) return;   // settled meanwhile: its cancel came too late for this one
                Duration left = message.deadline().remaining();
                if (left.isPositive()) {
                    arm(left);
                    return;
                }
                HttpClientRequest obtained;
                synchronized (this) {
                    cut = true;
                    obtained = request;
                }
                out.tryFail(failure());
                if (obtained != null) obtained.reset();
            }

            /** The request obtained: kept for a cut to reset; false — and reset at once — when the send was cut already. */
            boolean obtained(HttpClientRequest req) {
                synchronized (this) {
                    if (!cut) {
                        request = req;
                        return true;
                    }
                }
                req.reset();
                return false;
            }

            NackException failure() {
                return new NackException(DESCRIPTION.say("request-cut",
                        "connection", Ref.connection(name)), true);
            }

            Future<Envelope> watch(Future<Envelope> sent) {
                sent.onComplete(settled -> {
                    Timer.Cancellable pending;
                    synchronized (this) {
                        pending = armed;
                    }
                    if (pending != null) pending.cancel();
                    if (settled.succeeded()) out.tryComplete(settled.result());
                    else out.tryFail(settled.cause());
                });
                return out.future();
            }
        }
    }

    /**
     * The retry condition a send's transport failure met, {@code timeout} or {@code connection}: the cause of the Nack the send
     * fails with, its own cause the transport's failure where it is kept.
     */
    static final class ConditionMet extends RuntimeException implements RetryCondition.Met {
        private static final long serialVersionUID = 1L;
        private final String condition;

        ConditionMet(String condition) {
            super("the retry condition '" + condition + "' was met");
            this.condition = condition;
        }

        @Override public String condition() { return condition; }
    }

    /**
     * A connection that failed before the answer: the client's failure, its cause, as it reads (the same message and text,
     * naming the host and port only), and the {@code connection} condition met. It is no Nack and no
     * {@link dev.rail8.api.Fault}, so the step's answer and its record are those of the client's failure.
     */
    static final class ConnectionFailed extends RuntimeException implements RetryCondition.Met {
        private static final long serialVersionUID = 1L;
        private final String text;

        ConnectionFailed(Throwable failure) {
            super(failure.getMessage(), failure);
            this.text = failure.toString();
        }

        @Override public String condition() { return CONNECTION_CONDITION; }

        @Override public String toString() { return text; }
    }

    /** A send whose path the connection refuses: the flow's settings broke a rule, and the same send fails again. */
    static final class PathRefused extends IllegalArgumentException implements Fault, Phrased {
        private static final long serialVersionUID = 1L;
        private final transient @Nullable Phrase phrase;

        PathRefused(Phrase phrase) {
            super(phrase.english());
            this.phrase = phrase.malformed() ? null : phrase;
        }

        @Override public Kind kind() { return Kind.INVALID; }

        @Override public @Nullable Phrase phrase() { return phrase; }
    }
}
