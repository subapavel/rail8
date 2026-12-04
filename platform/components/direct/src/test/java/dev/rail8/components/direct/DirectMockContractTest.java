package dev.rail8.components.direct;

import dev.rail8.api.Ack;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.Sends;
import dev.rail8.testkit.AdapterContract;
import dev.rail8.testkit.InMemoryAdapter;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.SendPartner;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;

import java.util.Map;

/**
 * The direct adapter's mock passes the same contract suite as the adapter: the testkit's in-memory adapter under the direct
 * adapter's description, its inputs listening on their address and each send going to a partner in memory named by the
 * step's address, every send ending with the partner's answer.
 */
class DirectMockContractTest extends AdapterContract {

    static final String PARTNER = "/partner";

    /** The direct adapter's mock. */
    static InMemoryAdapter mock() {
        return new InMemoryAdapter(DirectAdapter.DESCRIPTION, DirectAdapter.ADDRESS, DirectAdapter.ADDRESS);
    }

    @Override protected InMemoryAdapter adapter() { return mock(); }

    @Override protected Map<String, Object> values() { return Map.of(DirectAdapter.ADDRESS.name(), "/in"); }

    @Override protected Map<String, Object> connectionValues() { return Map.of(); }

    @Override protected Map<String, Object> sendSettings() { return Map.of(DirectAdapter.ADDRESS.name(), PARTNER); }

    @Override protected SendPartner partner(Sends adapter) { return ((InMemoryAdapter) adapter).partner(PARTNER); }

    @Override
    protected Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body) {
        return ((InMemoryAdapter) adapter).send("/in", presented, Headers.empty(), body);
    }
}
