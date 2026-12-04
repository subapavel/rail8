package dev.rail8.examples.webhook

import dev.rail8.api.Ack
import dev.rail8.api.Headers
import dev.rail8.api.Presented
import dev.rail8.api.adapter.Adapter
import dev.rail8.api.adapter.Receives
import dev.rail8.api.adapter.Sends
import dev.rail8.api.plugin.HttpIngress
import dev.rail8.testkit.AdapterContract
import dev.rail8.testkit.InMemoryAdapter
import dev.rail8.testkit.ReceiveRun
import dev.rail8.testkit.SendPartner
import io.vertx.core.Future
import io.vertx.core.buffer.Buffer
import io.vertx.core.streams.ReadStream

/**
 * The webhook adapter's mock passes the same contract suite as the adapter: the testkit's in-memory adapter under the
 * webhook's description, its inputs listening on their address and its connections sending to a partner in memory named
 * by their URL. A test that needs the webhook adapter without HTTP takes the mock.
 */
class WebhookMockContractTest : AdapterContract() {

    companion object {
        const val PARTNER = "https://partner.example/hook"

        /** The webhook adapter's mock. */
        fun mock() = InMemoryAdapter(WebhookAdapter.DESCRIPTION, HttpIngress.ADDRESS, WebhookAdapter.URL)
    }

    override fun adapter(): Adapter = mock()

    override fun values(): Map<String, Any> = mapOf(HttpIngress.ADDRESS.name() to "/in")

    override fun connectionValues(): Map<String, Any> = mapOf(WebhookAdapter.URL.name() to PARTNER)

    override fun partner(adapter: Sends): SendPartner = (adapter as InMemoryAdapter).partner(PARTNER)

    override fun send(adapter: Receives, started: ReceiveRun, presented: Presented, body: ReadStream<Buffer>): Future<Ack> =
            (adapter as InMemoryAdapter).send("/in", presented, Headers.empty(), body)
}
