package dev.rail8.examples.webhook

import dev.rail8.api.Ack
import dev.rail8.api.Headers
import dev.rail8.api.Presented
import dev.rail8.api.adapter.Adapter
import dev.rail8.api.adapter.Receives
import dev.rail8.api.adapter.Sends
import dev.rail8.api.plugin.HttpIngress
import dev.rail8.ingress.SharedHttpPort
import dev.rail8.testkit.AdapterContract
import dev.rail8.testkit.OneContext
import dev.rail8.testkit.ReceiveRun
import dev.rail8.testkit.SendPartner
import dev.rail8.testkit.TestScopes
import io.vertx.core.Context
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.HttpClientAgent
import io.vertx.core.http.HttpMethod
import io.vertx.core.http.HttpServer
import io.vertx.core.http.HttpServerRequest
import io.vertx.core.http.RequestOptions
import io.vertx.core.streams.ReadStream
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The webhook adapter passes the contract suite every adapter passes, over the testkit's scopes, with real sockets on the
 * loopback interface: its inputs mount on an HTTP port of the test's own, as they would on the node's, a caller POSTs to them,
 * and its connections send to a recording HTTP server.
 */
class WebhookAdapterContractTest : AdapterContract({ rt, suiteVertx -> TestScopes(rt, suiteVertx, port) }) {

    companion object {
        /** Where the suite's input is served: `/webhook` and its `address`. */
        const val PATH = "/" + WebhookAdapter.TYPE + "/in"

        lateinit var vertx: Vertx
        lateinit var port: SharedHttpPort
        lateinit var client: HttpClientAgent
        lateinit var context: Context

        @JvmStatic
        @BeforeAll
        fun start() {
            vertx = Vertx.vertx()
            port = SharedHttpPort.loopback(vertx, mapOf(WebhookAdapter.TYPE to "/" + WebhookAdapter.TYPE)).await()
            client = vertx.createHttpClient()
            context = vertx.getOrCreateContext()
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            client.close().await()
            port.close().await()
            vertx.close().await()
        }

        /** What a caller sends in the request's head to present `presented`; a certificate goes in the TLS session instead. */
        fun credential(presented: Presented): Map<String, String> = when (presented) {
            is Presented.Nothing -> mapOf()
            is Presented.Basic -> mapOf("authorization" to "Basic " + Base64.getEncoder().encodeToString(
                    "${presented.user()}:${presented.password()}".toByteArray()))
            is Presented.ApiKey -> mapOf("x-api-key" to presented.key())
            is Presented.Bearer -> mapOf("authorization" to "Bearer " + presented.token())
            is Presented.Certificate -> throw IllegalArgumentException("a certificate is presented in the TLS session")
        }
    }

    private var partner: Partner? = null

    @AfterEach
    fun closeThePartner() {
        partner?.server?.close()?.await()
        partner = null
    }

    override fun adapter(): Adapter = WebhookAdapter()

    /** The input of every receive case is served at [PATH]. */
    override fun values(): Map<String, Any> = mapOf(HttpIngress.ADDRESS.name() to "/in")

    /** A caller POSTs the body to the input, presenting its credential in the request's head, and hears the answer. */
    override fun send(adapter: Receives, started: ReceiveRun, presented: Presented, body: ReadStream<Buffer>): Future<Ack> =
            OneContext.call(context) {
                client.request(RequestOptions().setMethod(HttpMethod.POST).setHost("127.0.0.1").setPort(port.port()).setURI(PATH))
                        .compose { req ->
                            credential(presented).forEach { (name, value) -> req.putHeader(name, value) }
                            req.setChunked(true)
                            req.send(body)
                        }.compose { res ->
                            res.body().compose { text ->
                                if (res.statusCode() == 202) Future.succeededFuture<Ack>(Ack.Accepted(res.getHeader("x-message-id")))
                                else Future.failedFuture(IllegalStateException("HTTP ${res.statusCode()}: $text"))
                            }
                        }
            }

    /** Every send case's connection sends to the case's partner. */
    override fun connectionValues(): Map<String, Any> = mapOf(WebhookAdapter.URL.name() to partner().url())

    override fun partner(adapter: Sends): SendPartner = partner()

    private fun partner(): Partner = partner ?: Partner(vertx).also { partner = it }

    /**
     * The far side of a connection: an HTTP server on the loopback interface that records each request and answers it 204,
     * or 200 with the reply it was told to give, and holds the requests it takes while it is told to hold.
     */
    class Partner(vertx: Vertx) : SendPartner {
        val server: HttpServer = vertx.createHttpServer()
                .requestHandler { req -> req.body().onSuccess { body -> take(req, body) } }
                .listen(0, "127.0.0.1").await()
        private val received = CopyOnWriteArrayList<SendPartner.Received>()
        private val held = ArrayList<HttpServerRequest>()
        @Volatile private var reply: Buffer? = null
        private var holding = false

        fun url() = "http://127.0.0.1:${server.actualPort()}/hook"

        @Synchronized
        private fun take(req: HttpServerRequest, body: Buffer) {
            val headers = HashMap<String, String>()
            req.headers().forEach { (name, value) -> headers[name.lowercase(Locale.ROOT)] = value }
            received.add(SendPartner.Received(Headers(headers), body))
            if (holding) held.add(req) else answer(req)
        }

        private fun answer(req: HttpServerRequest) {
            val given = reply
            if (given == null) req.response().setStatusCode(204).end() else req.response().setStatusCode(200).end(given)
        }

        override fun received(): List<SendPartner.Received> = received.toList()

        override fun replyWith(body: Buffer) {
            reply = body
        }

        @Synchronized
        override fun hold() {
            holding = true
        }

        @Synchronized
        override fun release() {
            holding = false
            held.forEach(::answer)   // a request the adapter reset already ignores its answer
            held.clear()
        }
    }
}
