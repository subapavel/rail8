package dev.rail8.runtime.adapter;

import dev.rail8.api.Ack;
import dev.rail8.api.CredentialKind;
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

/** The contract suite over the node's own scopes: the hand-over of each message as the node does it in production. */
class NodeScopesContractTest extends AdapterContract {

    NodeScopesContractTest() {
        super(NodeScopes::new);
    }

    @Override protected InMemoryAdapter adapter() { return new InMemoryAdapter(CredentialKind.BASIC, CredentialKind.CERTIFICATE); }

    @Override protected Map<String, Object> values() { return Map.of(InMemoryAdapter.QUEUE.name(), "orders"); }

    @Override protected Map<String, Object> connectionValues() { return Map.of(InMemoryAdapter.PARTNER.name(), "billing"); }

    @Override protected SendPartner partner(Sends adapter) { return ((InMemoryAdapter) adapter).partner("billing"); }

    @Override
    protected Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body) {
        return ((InMemoryAdapter) adapter).send("orders", presented, Headers.empty(), body);
    }
}
