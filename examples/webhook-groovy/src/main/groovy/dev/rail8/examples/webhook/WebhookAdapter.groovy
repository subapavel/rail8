package dev.rail8.examples.webhook

import dev.rail8.api.Ack
import dev.rail8.api.BodyTooLargeException
import dev.rail8.api.CredentialKind
import dev.rail8.api.Envelope
import dev.rail8.api.Headers
import dev.rail8.api.NackException
import dev.rail8.api.Props
import dev.rail8.api.Refused
import dev.rail8.api.Timer
import dev.rail8.api.adapter.Adapter
import dev.rail8.api.adapter.BodyNotTaken
import dev.rail8.api.adapter.ConnectionScope
import dev.rail8.api.adapter.Description
import dev.rail8.api.adapter.Dispatch
import dev.rail8.api.adapter.Exchange
import dev.rail8.api.adapter.InputScope
import dev.rail8.api.adapter.Mode
import dev.rail8.api.adapter.Receive
import dev.rail8.api.adapter.ReceiveSide
import dev.rail8.api.adapter.Receives
import dev.rail8.api.adapter.Send
import dev.rail8.api.adapter.SendSide
import dev.rail8.api.adapter.Sends
import dev.rail8.api.adapter.Use
import dev.rail8.api.plugin.HttpIngress
import dev.rail8.api.settings.Direction
import dev.rail8.api.settings.Field
import dev.rail8.api.settings.Forms
import dev.rail8.api.settings.Settings
import dev.rail8.api.text.Ref
import groovy.transform.CompileStatic
import io.vertx.core.AsyncResult
import io.vertx.core.Future
import io.vertx.core.MultiMap
import io.vertx.core.Promise
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.HttpClientAgent
import io.vertx.core.http.HttpClientRequest
import io.vertx.core.http.HttpClientResponse
import io.vertx.core.http.HttpMethod
import io.vertx.core.http.HttpServerRequest
import io.vertx.core.http.HttpServerResponse
import io.vertx.core.http.RequestOptions

import java.time.Duration
import java.util.concurrent.TimeoutException

/**
 * The {@code webhook} adapter, written in Groovy: it receives HTTP POSTs on the node's HTTP port and sends each message as an
 * HTTP POST to a URL.
 *
 * <p><b>Receiving</b> (the input's {@code address}, required: the path under {@code /webhook} that callers POST to). Its part
 * mounts the input on the node's HTTP port when it starts and closes the mount when it stops. Each request is paused and
 * handed to {@link InputScope#arrive} with what its caller presented, before any byte of its body is read: a refused caller
 * gets the refusal's answer and nothing is stored. An admitted POST is delivered: the platform streams its body into the blob
 * store, runs the flow and gives back the flow's {@link Ack}, which is the answer: {@code Accepted} 202 with the message id in
 * {@code x-message-id}, {@code Reply} 200 with the reply's headers and body, a retryable {@code Nack} 503 and a final one 400,
 * each with the reason as the body. A body above the input's limit is 413, any other failure 500. Another method is 405.
 *
 * <p><b>Sending</b> (the connection's {@code url}, required, with no user info, and {@code timeoutMs}, 30 000 by default; the
 * flow's {@code path}, optional, added to the URL). A send POSTs the message's body, streamed from a fresh {@code open()}, with
 * its headers, among them its id in {@code x-message-id}. A 204 means the partner took the message, which goes on as it was
 * ({@link Dispatch#sent}); any other 2xx is the reply, whose body goes on as the next step's ({@link Dispatch#reply}). Any
 * other status fails the send with a {@link NackException} whose reason names the status and the connection only, never the
 * response's body, which may hold data meant only for the message's readers: retryable for 429 and 5xx, final otherwise. A send that times out fails retryably, and so does one still open when the message's
 * deadline runs out: its request is reset.
 *
 * <p><b>What is HTTP here.</b> The parts marked {@code HTTP:} are this adapter's protocol, which an adapter of another protocol
 * replaces with its own. What every adapter keeps: each message arrives before any byte of it is read, its answer comes from
 * the {@link Ack} alone, the message id goes to the partner, a send is cut at its deadline, and a stop waits for the messages
 * it delivered.
 *
 * <p>The class is compiled statically ({@code @CompileStatic}), so the compiler checks every call against the contract, as
 * Java's would.
 */
@CompileStatic
final class WebhookAdapter implements Receives, Sends {

    /** The adapter's type, as an endpoint names it; its inputs are served under {@code /webhook} on the node's HTTP port. */
    public static final String TYPE = 'webhook'

    /** A URL without user info: no {@code @} between {@code //} and the path, query or fragment. */
    static final String NO_USER_INFO = '[A-Za-z][A-Za-z0-9+.-]*://[^/?#@]+([/?#].*)?'

    /** The connection's URL, where the partner is. Required, so a send part reads it with {@code get}. */
    static final Field<String> URL = Field.text('url', 'URL', 'The URL each message is posted to, such as https://partner.example/hook. '
            + 'No user name or password in it.').required().pattern(NO_USER_INFO).out().server()

    /** How long one request may take. It has a default, so it is always set; a whole number is a {@link Long}. */
    static final Field<Long> TIMEOUT_MS = Field.integer('timeoutMs', 'Timeout (ms)', 'How long a request may take, in milliseconds.')
            .min(1).byDefault(30_000L).out()

    /** A flow's own path under the connection's URL. Optional, so a send reads it with {@code find}, which may answer null. */
    static final Field<String> PATH = Field.text('path', 'Path', "The path added to the connection's URL for this flow's messages, "
            + 'such as /orders; none sends to the URL as it is.').pattern(HttpIngress.ADDRESS_PATTERN).out()

    /**
     * The two forms. The connection form says where the partner is, the same for every flow that sends to it; the flow form
     * says what one flow sets: where its callers POST to, and the path its messages are sent to. A caller reaches no
     * connection; a send always goes through one.
     */
    static final Forms FORMS = new Forms(
            Settings.of(URL, TIMEOUT_MS),
            Settings.of(HttpIngress.ADDRESS, PATH),
            [(Direction.IN): Forms.Reach.NO_CONNECTION, (Direction.OUT): Forms.Reach.CONNECTION])

    /**
     * What the adapter is: its title, the name people read for it; its forms; a receive side that listens on the node's HTTP
     * port, takes a message one way or answers it with the flow's reply, and is handed what its callers present there; a send
     * side whose sends end one way or with a reply, limited per partner by the connection's URL; and the phrases it says, each
     * a code and its English template, which its texts files translate under {@code webhook.phrase.<code>}.
     */
    static final Description DESCRIPTION = Description.of(TYPE, Adapter.API)
            .title('Webhook')
            .forms(FORMS)
            .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).onNodePort()
                    .presents(CredentialKind.BASIC, CredentialKind.API_KEY, CredentialKind.OAUTH2, CredentialKind.CERTIFICATE))
            .send(SendSide.of(Exchange.BOTH).target(URL))
            .phrase('status-from', 'HTTP {status} from {connection}')
            .build()

    /** Headers that describe one connection, never copied from a message to a request or a response, or back. */
    private static final Set<String> HOP_BY_HOP =
            Set.of('content-length', 'transfer-encoding', 'connection', 'host', 'keep-alive', 'upgrade', 'expect', 'te', 'trailer')

    @Override
    Description describe() {
        DESCRIPTION
    }

    /** The receive part of one input. It opens nothing until the node starts it. */
    @Override
    Receive receive(InputScope input) {
        new InputPart(input)
    }

    /** The send part of one connection, shared by every flow that sends through it. It opens nothing until the first send. */
    @Override
    Send send(ConnectionScope connection) {
        new ConnectionPart(connection)
    }

    /** {@code raw} as a message's headers: names in lower case, the hop-by-hop ones left out. */
    private static Headers headers(MultiMap raw) {
        Map<String, String> kept = [:]
        for (Map.Entry<String, String> header : raw) {
            String lower = header.key.toLowerCase(Locale.ROOT)
            if (!HOP_BY_HOP.contains(lower)) kept[lower] = header.value
        }
        new Headers(kept)
    }

    /** The receive part of one input: its callers' requests, mounted on the node's HTTP port. */
    @CompileStatic
    static final class InputPart implements Receive.Listener {
        private final InputScope input
        private final HttpIngress http
        private volatile HttpIngress.Mount mount

        InputPart(InputScope input) {
            this.input = input
            this.http = input.adapter().http()
        }

        @Override
        Future<Void> start() {
            // HTTP: the input mounted on the node's HTTP port; another protocol binds its listener or opens its connection here.
            http.mount(input, { HttpServerRequest req -> handle(req) }).onSuccess { HttpIngress.Mount mounted -> mount = mounted }.mapEmpty()
        }

        /** Takes no new request, and completes once every request it took was answered. */
        @Override
        Future<Void> stop() {
            HttpIngress.Mount m = mount
            mount = null
            m == null ? Future.<Void> succeededFuture() : m.close()
        }

        // HTTP: one request is one message. On the event loop, before any byte of its body is read, the request is paused and
        // arrives with what its caller presented, which the port reads only while this handler runs.
        private void handle(HttpServerRequest req) {
            req.pause()
            input.arrive(http.presented(req)).onComplete { AsyncResult<dev.rail8.api.adapter.Arrival> arrived ->
                if (arrived.failed()) {
                    Throwable cause = arrived.cause()
                    if (cause instanceof Refused) http.refuse(req, cause)   // HTTP: another protocol refuses in its own terms
                    else reason(req.response(), 500, 'the arrival failed')
                    return
                }
                if (req.method() != HttpMethod.POST) {
                    req.response().setStatusCode(405).putHeader('allow', 'POST').end()
                    req.resume()   // its body, if any, is read and dropped; the arrival is never delivered and lapses
                    return
                }
                arrived.result().deliver(headers(req.headers()), Props.empty(), req).onComplete { AsyncResult<Ack> done -> answer(req, done) }
            }
        }

        // HTTP: the outcome of the delivery as a status; another protocol answers its caller in its own terms, from it alone.
        private void answer(HttpServerRequest req, AsyncResult<Ack> done) {
            HttpServerResponse res = req.response()
            if (done.failed()) {
                Throwable cause = done.cause()
                if (cause instanceof Refused) {
                    http.refuse(req, cause)   // the input began to stop before the flow got the message
                } else if (cause instanceof BodyNotTaken) {
                    // the rest of a body not taken is never read: the connection closes once the answer is written
                    reason(res.putHeader('connection', 'close'), cause.cause instanceof BodyTooLargeException ? 413 : 500,
                            'the body was not taken in')
                } else {
                    reason(res, 500, String.valueOf(cause.message))
                }
                return
            }
            Ack ack = done.result()
            if (ack instanceof Ack.Accepted) {
                res.setStatusCode(202).putHeader(Envelope.H_MESSAGE_ID, ack.messageId()).end()
            } else if (ack instanceof Ack.Nack) {
                reason(res, ack.retryable() ? 503 : 400, ack.reason())
            } else if (ack instanceof Ack.Reply) {
                Envelope out = ack.reply()
                res.setStatusCode(200)
                // HTTP: a reply never sets a cookie of the node's own UI, which can share this host
                out.headers().asMap().each { String name, String value ->
                    boolean platformCookie = 'set-cookie'.equalsIgnoreCase(name) && HttpIngress.platformCookie(value)
                    if (!HOP_BY_HOP.contains(name.toLowerCase(Locale.ROOT)) && !platformCookie) res.putHeader(name, value)
                }
                res.putHeader('content-length', String.valueOf(out.body().size()))
                out.body().open().pipeTo(res)
            }
        }

        private static void reason(HttpServerResponse res, int status, String reason) {
            res.setStatusCode(status).putHeader('content-type', 'text/plain; charset=utf-8').end(reason)
        }
    }

    /**
     * The send part of one connection: an HTTP client with a connection pool of its own. The node builds it when a flow that
     * sends through the connection is deployed, ahead of the first message, so it only reads the connection's values here.
     */
    @CompileStatic
    static final class ConnectionPart implements Send {
        private final String name
        private final String url
        private final long timeoutMs
        private final Timer timer
        private final HttpClientAgent client

        ConnectionPart(ConnectionScope connection) {
            this.name = connection.key()
            this.url = connection.get(URL)
            this.timeoutMs = connection.get(TIMEOUT_MS)
            this.timer = connection.adapter().timer()
            this.client = connection.adapter().vertx().createHttpClient()   // connects at its first request
        }

        /**
         * One send, cut when the message's deadline runs out: with no time left nothing is sent; else a timer at the time left
         * reads the deadline again, waits on while time is left (the deadline grew), and otherwise fails the send and resets
         * its request.
         */
        @Override
        Future<Envelope> send(Envelope out, Use use, Dispatch message) {
            Duration left = message.deadline().remaining()
            if (!left.positive) return Future.failedFuture(new NackException("deadline passed: message ${out.id()} not sent to $name", true))
            Cut cut = new Cut(name, timer, message)
            cut.arm(left)
            post(out, use, message, cut).onComplete { AsyncResult<Envelope> done ->
                cut.armed.cancel()
                if (done.succeeded()) cut.outcome.tryComplete(done.result())
                else cut.outcome.tryFail(done.cause())
            }
            cut.outcome.future()
        }

        // HTTP: one POST per send, its body streamed from a fresh open(); another protocol writes to its partner here.
        private Future<Envelope> post(Envelope out, Use use, Dispatch message, Cut cut) {
            String path = use.find(PATH)
            String target = path == null ? url : url.replaceFirst('/+$', '') + path
            RequestOptions options = new RequestOptions().setMethod(HttpMethod.POST).setAbsoluteURI(target)
                    .setConnectTimeout(timeoutMs).setIdleTimeout(timeoutMs)
            client.request(options).compose { HttpClientRequest req ->
                if (!cut.keep(req)) return Future.<HttpClientResponse> failedFuture(cut.failure())
                out.headers().asMap().each { String header, String value ->
                    if (!HOP_BY_HOP.contains(header.toLowerCase(Locale.ROOT))) req.putHeader(header, value)
                }
                req.putHeader('content-length', String.valueOf(out.body().size()))
                // paused as it arrives, so that no byte of the response is lost before it is read
                req.response().onSuccess { HttpClientResponse res -> res.pause() }
                req.send(out.body().open())
            }.compose { HttpClientResponse res -> outcome(out, message, res) }.recover { Throwable failure ->
                Future.<Envelope> failedFuture(failure instanceof TimeoutException
                        ? new NackException("the request to $name timed out: ${failure.message}", true)
                        : failure)
            }
        }

        // HTTP: 204 is a message taken one way, any other 2xx the reply, any other status a refusal, retryable or for good.
        private Future<Envelope> outcome(Envelope out, Dispatch message, HttpClientResponse res) {
            int status = res.statusCode()
            if (status == 204) {
                Future<Buffer> ended = res.body()
                res.resume()
                return ended.compose { Buffer none -> Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys())) }
            }
            if (status.intdiv(100) == 2) return message.reply(headers(res.headers()), out.props(), out.keys(), res)
            boolean retryable = status == 429 || status.intdiv(100) == 5
            drain(res).compose { Void drained -> Future.<Envelope> failedFuture(new NackException(DESCRIPTION.say('status-from', 'status', status, 'connection', Ref.connection(name)), retryable)) }
        }

        /** The response body read to its end and dropped, so the connection can carry the next request. */
        private static Future<Void> drain(HttpClientResponse res) {
            Promise<Void> done = Promise.promise()
            res.exceptionHandler { Throwable failure -> done.tryComplete() }
            res.endHandler { Void end -> done.tryComplete() }
            res.handler { Buffer chunk -> }
            res.resume()
            done.future()
        }

        @Override
        Future<Void> close() {
            client.close()
        }
    }

    /** The cut of one send: its outcome, the timer armed for it, and its request once there is one. */
    @CompileStatic
    static final class Cut {
        final Promise<Envelope> outcome = Promise.promise()
        private final String name
        private final Timer timer
        private final Dispatch message
        volatile Timer.Cancellable armed
        private volatile HttpClientRequest request

        Cut(String name, Timer timer, Dispatch message) {
            this.name = name
            this.timer = timer
            this.message = message
        }

        void arm(Duration left) {
            armed = timer.schedule(left, { fire() } as Runnable)
        }

        private void fire() {
            if (outcome.future().complete) return
            Duration left = message.deadline().remaining()
            if (left.positive) {
                arm(left)
                return
            }
            if (outcome.tryFail(failure())) request?.reset()
        }

        /** Keeps {@code req} for a later cut to reset; false, and {@code req} reset, when the send was cut already. */
        boolean keep(HttpClientRequest req) {
            request = req
            if (!outcome.future().complete) return true
            req.reset()
            false
        }

        NackException failure() {
            new NackException("deadline passed: the request to $name was cut", true)
        }
    }
}
