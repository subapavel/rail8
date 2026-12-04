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
import groovy.transform.CompileStatic
import io.vertx.core.Future
import io.vertx.core.buffer.Buffer
import io.vertx.core.streams.ReadStream

/**
 * The webhook adapter's mock passes the same contract suite as the adapter: the testkit's in-memory adapter under the
 * webhook's description, its inputs listening on their address and its connections sending to a partner in memory named
 * by their URL. A test that needs the webhook adapter without HTTP takes the mock.
 */
@CompileStatic
class WebhookMockContractTest extends AdapterContract {

    static final String PARTNER = 'https://partner.example/hook'

    /** The webhook adapter's mock. */
    static InMemoryAdapter mock() {
        new InMemoryAdapter(WebhookAdapter.DESCRIPTION, HttpIngress.ADDRESS, WebhookAdapter.URL)
    }

    @Override
    protected Adapter adapter() { mock() }

    @Override
    protected Map<String, Object> values() { [(HttpIngress.ADDRESS.name()): (Object) '/in'] }

    @Override
    protected Map<String, Object> connectionValues() { [(WebhookAdapter.URL.name()): (Object) PARTNER] }

    @Override
    protected SendPartner partner(Sends adapter) { ((InMemoryAdapter) adapter).partner(PARTNER) }

    @Override
    protected Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body) {
        ((InMemoryAdapter) adapter).send('/in', presented, Headers.empty(), body)
    }
}
