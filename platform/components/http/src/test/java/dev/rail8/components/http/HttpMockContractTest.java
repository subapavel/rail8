package dev.rail8.components.http;

import dev.rail8.api.Ack;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.RetryCondition;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.testkit.AdapterContract;
import dev.rail8.testkit.InMemoryAdapter;
import dev.rail8.testkit.InMemoryPartner;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.SendPartner;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;

import java.util.Map;
import java.util.OptionalLong;

/**
 * The http adapter's mock passes the same contract suite as the adapter: the testkit's in-memory adapter under the http
 * adapter's description, its inputs listening on their address and its connections sending to a partner in memory named by
 * their url, every send ending with the partner's reply. A test that needs the http adapter without sockets takes the mock.
 */
class HttpMockContractTest extends AdapterContract {

    static final String PARTNER = "https://partner.example/api";

    /** The http adapter's mock. */
    static InMemoryAdapter mock() {
        return new InMemoryAdapter(HttpAdapter.DESCRIPTION, HttpIngress.ADDRESS, HttpAdapter.URL);
    }

    @Override protected InMemoryAdapter adapter() { return mock(); }

    @Override protected Map<String, Object> values() { return Map.of(HttpIngress.ADDRESS.name(), "/in"); }

    @Override protected Map<String, Object> connectionValues() { return Map.of(HttpAdapter.URL.name(), PARTNER); }

    @Override protected SendPartner partner(Sends adapter) { return ((InMemoryAdapter) adapter).partner(PARTNER); }

    /** The partner in memory fails the send with the condition, a status condition with 503. */
    @Override
    protected Map<String, Object> provoke(SendPartner partner, RetryCondition condition) {
        ((InMemoryPartner) partner).failWith(condition.name(), condition.coded() ? OptionalLong.of(503) : OptionalLong.empty());
        return connectionValues();
    }

    @Override
    protected Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body) {
        return ((InMemoryAdapter) adapter).send("/in", presented, Headers.empty(), body);
    }
}
