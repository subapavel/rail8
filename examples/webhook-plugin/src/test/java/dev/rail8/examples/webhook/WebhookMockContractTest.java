package dev.rail8.examples.webhook;

import dev.rail8.api.Ack;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.testkit.AdapterContract;
import dev.rail8.testkit.InMemoryAdapter;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.SendPartner;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;

import java.util.Map;

/**
 * The webhook adapter's mock passes the same contract suite as the adapter: the testkit's in-memory adapter under the
 * webhook's description, its inputs listening on their address and its connections sending to a partner in memory named
 * by their URL. A test that needs the webhook adapter without HTTP takes the mock.
 */
class WebhookMockContractTest extends AdapterContract {

    static final String PARTNER = "https://partner.example/hook";

    /** The webhook adapter's mock. */
    static InMemoryAdapter mock() {
        return new InMemoryAdapter(WebhookAdapter.DESCRIPTION, HttpIngress.ADDRESS, WebhookAdapter.URL);
    }

    @Override protected InMemoryAdapter adapter() { return mock(); }

    @Override protected Map<String, Object> values() { return Map.of(HttpIngress.ADDRESS.name(), "/in"); }

    @Override protected Map<String, Object> connectionValues() { return Map.of(WebhookAdapter.URL.name(), PARTNER); }

    @Override protected SendPartner partner(Sends adapter) { return ((InMemoryAdapter) adapter).partner(PARTNER); }

    @Override
    protected Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body) {
        return ((InMemoryAdapter) adapter).send("/in", presented, Headers.empty(), body);
    }
}
