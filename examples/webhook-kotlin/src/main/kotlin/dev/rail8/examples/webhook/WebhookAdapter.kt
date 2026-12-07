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
import io.vertx.core.AsyncResult
import io.vertx.core.Future
import io.vertx.core.MultiMap
import io.vertx.core.Promise
import io.vertx.core.http.HttpClientAgent
import io.vertx.core.http.HttpClientRequest
import io.vertx.core.http.HttpClientResponse
import io.vertx.core.http.HttpMethod
import io.vertx.core.http.HttpServerRequest
import io.vertx.core.http.HttpServerResponse
import io.vertx.core.http.RequestOptions
import java.time.Duration
import java.util.Locale
import java.util.concurrent.TimeoutException

/**
 * The `webhook` adapter, written in Kotlin: it receives HTTP POSTs on the node's HTTP port and sends each message as an HTTP
 * POST to a URL.
 *
 * **Receiving** (the input's `address`, required: the path under `/webhook` that callers POST to). Its part mounts the input
 * on the node's HTTP port when it starts and closes the mount when it stops. Each request is paused and handed to
 * [InputScope.arrive] with what its caller presented, before any byte of its body is read: a refused caller gets the
 * refusal's answer and nothing is stored. An admitted POST is delivered: the platform streams its body into the blob store,
 * runs the flow and gives back the flow's [Ack], which is the answer: `Accepted` 202 with the message id in `x-message-id`,
 * `Reply` 200 with the reply's headers and body, a retryable `Nack` 503 and a final one 400, each with the reason as the
 * body. A body above the input's limit is 413, any other failure 500. Another method is 405.
 *
 * **Sending** (the connection's `url`, required, with no user info, and `timeoutMs`, 30 000 by default; the flow's `path`,
 * optional, added to the URL). A send POSTs the message's body, streamed from a fresh `open()`, with its headers, among them
 * its id in `x-message-id`. A 204 means the partner took the message, which goes on as it was ([Dispatch.sent]); any other
 * 2xx is the reply, whose body goes on as the next step's ([Dispatch.reply]). Any other status fails the send with a
 * [NackException] whose reason names the status and the connection only, never the response's body, which may hold data
 * meant only for the message's readers: retryable for 429 and 5xx, final otherwise. A send
 * that times out fails retryably, and so does one still open when the message's deadline runs out: its request is reset.
 *
 * **What is HTTP here.** The parts marked `HTTP:` are this adapter's protocol, which an adapter of another protocol replaces
 * with its own. What every adapter keeps: each message arrives before any byte of it is read, its answer comes from the
 * [Ack] alone, the message id goes to the partner, a send is cut at its deadline, and a stop waits for the messages it
 * delivered.
 */
class WebhookAdapter : Receives, Sends {

    companion object {
        /** The adapter's type, as an endpoint names it; its inputs are served under `/webhook` on the node's HTTP port. */
        const val TYPE = "webhook"

        /** A URL without user info: no `@` between `//` and the path, query or fragment. */
        const val NO_USER_INFO = "[A-Za-z][A-Za-z0-9+.-]*://[^/?#@]+([/?#].*)?"

        /** The connection's URL, where the partner is. Required, so a send part reads it with `get`. */
        @JvmField
        val URL: Field<String> = Field.text("url", "URL", "The URL each message is posted to, such as https://partner.example/hook. "
                + "No user name or password in it.").required().pattern(NO_USER_INFO).out().server()

        /** How long one request may take. It has a default, so it is always set; a whole number is a [Long]. */
        @JvmField
        val TIMEOUT_MS: Field<Long> = Field.integer("timeoutMs", "Timeout (ms)", "How long a request may take, in milliseconds.")
                .min(1).byDefault(30_000).out()

        /** A flow's own path under the connection's URL. Optional, so a send reads it with `find`, which may answer null. */
        @JvmField
        val PATH: Field<String> = Field.text("path", "Path", "The path added to the connection's URL for this flow's messages, "
                + "such as /orders; none sends to the URL as it is.").pattern(HttpIngress.ADDRESS_PATTERN).out()

        /**
         * The two forms. The connection form says where the partner is, the same for every flow that sends to it; the flow
         * form says what one flow sets: where its callers POST to, and the path its messages are sent to. A caller reaches no
         * connection; a send always goes through one.
         */
        @JvmField
        val FORMS = Forms(
                Settings.of(URL, TIMEOUT_MS),
                Settings.of(HttpIngress.ADDRESS, PATH),
                mapOf(Direction.IN to Forms.Reach.NO_CONNECTION, Direction.OUT to Forms.Reach.CONNECTION))

        /**
         * What the adapter is: its title, the name people read for it; its forms; a receive side that listens on the node's
         * HTTP port, takes a message one way or answers it with the flow's reply, and is handed what its callers present there;
         * a send side whose sends end one way or with a reply, limited per partner by the connection's URL; and the phrases it
         * says, each a code and its English template, which its texts files translate under `webhook.phrase.<code>`.
         */
        @JvmField
        val DESCRIPTION: Description = Description.of(TYPE, Adapter.API)
                .title("Webhook")
                .forms(FORMS)
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).onNodePort()
                        .presents(CredentialKind.BASIC, CredentialKind.API_KEY, CredentialKind.OAUTH2, CredentialKind.CERTIFICATE))
                .send(SendSide.of(Exchange.BOTH).target(URL))
                .phrase("status-from", "HTTP {status} from {connection}")
                .build()

        /** Headers that describe one connection, never copied from a message to a request or a response, or back. */
        private val HOP_BY_HOP =
                setOf("content-length", "transfer-encoding", "connection", "host", "keep-alive", "upgrade", "expect", "te", "trailer")

        /** `raw` as a message's headers: names in lower case, the hop-by-hop ones left out. */
        private fun headers(raw: MultiMap): Headers {
            val kept = HashMap<String, String>()
            raw.forEach { (name, value) ->
                val lower = name.lowercase(Locale.ROOT)
                if (lower !in HOP_BY_HOP) kept[lower] = value
            }
            return Headers(kept)
        }
    }

    override fun describe(): Description = DESCRIPTION

    /** The receive part of one input. It opens nothing until the node starts it. */
    override fun receive(input: InputScope): Receive = InputPart(input)

    /** The send part of one connection, shared by every flow that sends through it. It opens nothing until the first send. */
    override fun send(connection: ConnectionScope): Send = ConnectionPart(connection)

    /** The receive part of one input: its callers' requests, mounted on the node's HTTP port. */
    private class InputPart(private val input: InputScope) : Receive.Listener {
        private val http: HttpIngress = input.adapter().http()
        @Volatile private var mount: HttpIngress.Mount? = null

        // HTTP: the input mounted on the node's HTTP port; another protocol binds its listener or opens its connection here.
        override fun start(): Future<Void> = http.mount(input, ::handle).map { mounted ->
            mount = mounted
            null
        }

        /** Takes no new request, and completes once every request it took was answered. */
        override fun stop(): Future<Void> {
            val m = mount
            mount = null
            return m?.close() ?: Future.succeededFuture()
        }

        // HTTP: one request is one message. On the event loop, before any byte of its body is read, the request is paused and
        // arrives with what its caller presented, which the port reads only while this handler runs.
        private fun handle(req: HttpServerRequest) {
            req.pause()
            input.arrive(http.presented(req)).onComplete { arrived ->
                if (arrived.failed()) {
                    val cause = arrived.cause()
                    if (cause is Refused) http.refuse(req, cause)   // HTTP: another protocol refuses in its own terms
                    else reason(req.response(), 500, "the arrival failed")
                    return@onComplete
                }
                if (req.method() != HttpMethod.POST) {
                    req.response().setStatusCode(405).putHeader("allow", "POST").end()
                    req.resume()   // its body, if any, is read and dropped; the arrival is never delivered and lapses
                    return@onComplete
                }
                arrived.result().deliver(headers(req.headers()), Props.empty(), req).onComplete { done -> answer(req, done) }
            }
        }

        // HTTP: the outcome of the delivery as a status; another protocol answers its caller in its own terms, from it alone.
        private fun answer(req: HttpServerRequest, done: AsyncResult<Ack>) {
            val res = req.response()
            if (done.failed()) {
                when (val cause = done.cause()) {
                    is Refused -> http.refuse(req, cause)   // the input began to stop before the flow got the message
                    // the rest of a body not taken is never read: the connection closes once the answer is written
                    is BodyNotTaken -> reason(res.putHeader("connection", "close"),
                            if (cause.cause is BodyTooLargeException) 413 else 500, "the body was not taken in")
                    else -> reason(res, 500, cause.message.toString())
                }
                return
            }
            when (val ack = done.result()) {
                is Ack.Accepted -> res.setStatusCode(202).putHeader(Envelope.H_MESSAGE_ID, ack.messageId()).end()
                is Ack.Nack -> reason(res, if (ack.retryable()) 503 else 400, ack.reason())
                is Ack.Reply -> {
                    val out = ack.reply()
                    res.setStatusCode(200)
                    // HTTP: a reply never sets a cookie of the node's own UI, which can share this host
                    out.headers().asMap().forEach { (name, value) ->
                        val platformCookie = name.equals("set-cookie", ignoreCase = true) && HttpIngress.platformCookie(value)
                        if (name.lowercase(Locale.ROOT) !in HOP_BY_HOP && !platformCookie) res.putHeader(name, value)
                    }
                    res.putHeader("content-length", out.body().size().toString())
                    out.body().open().pipeTo(res)
                }
            }
        }

        private fun reason(res: HttpServerResponse, status: Int, reason: String) {
            res.setStatusCode(status).putHeader("content-type", "text/plain; charset=utf-8").end(reason)
        }
    }

    /**
     * The send part of one connection: an HTTP client with a connection pool of its own. The node builds it when a flow that
     * sends through the connection is deployed, ahead of the first message, so it only reads the connection's values here.
     */
    private class ConnectionPart(connection: ConnectionScope) : Send {
        private val name: String = connection.key()
        private val url: String = connection.get(URL)
        private val timeoutMs: Long = connection.get(TIMEOUT_MS)
        private val timer: Timer = connection.adapter().timer()
        private val client: HttpClientAgent = connection.adapter().vertx().createHttpClient()   // connects at its first request

        /**
         * One send, cut when the message's deadline runs out: with no time left nothing is sent; else a timer at the time left
         * reads the deadline again, waits on while time is left (the deadline grew), and otherwise fails the send and resets
         * its request.
         */
        override fun send(out: Envelope, use: Use, message: Dispatch): Future<Envelope> {
            val left = message.deadline().remaining()
            if (!left.isPositive) return Future.failedFuture(NackException("deadline passed: message ${out.id()} not sent to $name", true))
            val cut = Cut(message)
            cut.arm(left)
            post(out, use, message, cut).onComplete { done ->
                cut.armed?.cancel()
                if (done.succeeded()) cut.outcome.tryComplete(done.result()) else cut.outcome.tryFail(done.cause())
            }
            return cut.outcome.future()
        }

        // HTTP: one POST per send, its body streamed from a fresh open(); another protocol writes to its partner here.
        private fun post(out: Envelope, use: Use, message: Dispatch, cut: Cut): Future<Envelope> {
            val path: String? = use.find(PATH)
            val target = if (path == null) url else url.trimEnd('/') + path
            val options = RequestOptions().setMethod(HttpMethod.POST).setAbsoluteURI(target)
                    .setConnectTimeout(timeoutMs).setIdleTimeout(timeoutMs)
            return client.request(options).compose { req ->
                if (!cut.keep(req)) return@compose Future.failedFuture<HttpClientResponse>(cut.failure())
                out.headers().asMap().forEach { (header, value) ->
                    if (header.lowercase(Locale.ROOT) !in HOP_BY_HOP) req.putHeader(header, value)
                }
                req.putHeader("content-length", out.body().size().toString())
                // paused as it arrives, so that no byte of the response is lost before it is read
                req.response().onSuccess { it.pause() }
                req.send(out.body().open())
            }.compose { res -> outcome(out, message, res) }.recover { failure ->
                Future.failedFuture(if (failure is TimeoutException)
                    NackException("the request to $name timed out: ${failure.message}", true) else failure)
            }
        }

        // HTTP: 204 is a message taken one way, any other 2xx the reply, any other status a refusal, retryable or for good.
        private fun outcome(out: Envelope, message: Dispatch, res: HttpClientResponse): Future<Envelope> {
            val status = res.statusCode()
            if (status == 204) {
                val ended = res.body()
                res.resume()
                return ended.map { message.sent(out.headers(), out.props(), out.keys()) }
            }
            if (status / 100 == 2) return message.reply(headers(res.headers()), out.props(), out.keys(), res)
            val retryable = status == 429 || status / 100 == 5
            return drain(res).compose { Future.failedFuture(NackException(DESCRIPTION.say("status-from", "status", status, "connection", Ref.connection(name)), retryable)) }
        }

        /** The response body read to its end and dropped, so the connection can carry the next request. */
        private fun drain(res: HttpClientResponse): Future<Void> {
            val done = Promise.promise<Void>()
            res.exceptionHandler { done.tryComplete() }
            res.endHandler { done.tryComplete() }
            res.handler { }
            res.resume()
            return done.future()
        }

        override fun close(): Future<Void> = client.close()

        /** The cut of one send: its outcome, the timer armed for it, and its request once there is one. */
        private inner class Cut(private val message: Dispatch) {
            val outcome: Promise<Envelope> = Promise.promise()
            @Volatile var armed: Timer.Cancellable? = null
            @Volatile private var request: HttpClientRequest? = null

            fun arm(left: Duration) {
                armed = timer.schedule(left, ::fire)
            }

            private fun fire() {
                if (outcome.future().isComplete) return
                val left = message.deadline().remaining()
                if (left.isPositive) {
                    arm(left)
                    return
                }
                if (outcome.tryFail(failure())) request?.reset()
            }

            /** Keeps `req` for a later cut to reset; false, and `req` reset, when the send was cut already. */
            fun keep(req: HttpClientRequest): Boolean {
                request = req
                if (!outcome.future().isComplete) return true
                req.reset()
                return false
            }

            fun failure() = NackException("deadline passed: the request to $name was cut", true)
        }
    }
}
