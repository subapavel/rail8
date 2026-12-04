package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.Sends;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import org.junit.jupiter.api.Nested;

import java.util.Map;

/**
 * The in-memory adapter passes the contract suite over the testkit's scopes, presenting two kinds and presenting none, on
 * both its sides.
 */
class InMemoryAdapterContractTest {

    /** The suite over an in-memory adapter that presents {@code kinds}. */
    abstract static class Over extends AdapterContract {
        @Override protected Map<String, Object> values() { return Map.of(InMemoryAdapter.QUEUE.name(), "orders"); }

        @Override protected Map<String, Object> connectionValues() { return Map.of(InMemoryAdapter.PARTNER.name(), "billing"); }

        @Override protected SendPartner partner(Sends adapter) { return ((InMemoryAdapter) adapter).partner("billing"); }

        @Override
        protected Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body) {
            return ((InMemoryAdapter) adapter).send("orders", presented, Headers.empty(), body);
        }
    }

    @Nested
    class PresentingTwoKinds extends Over {
        @Override protected InMemoryAdapter adapter() { return new InMemoryAdapter(CredentialKind.BASIC, CredentialKind.API_KEY); }
    }

    @Nested
    class PresentingNone extends Over {
        @Override protected InMemoryAdapter adapter() { return new InMemoryAdapter(); }
    }
}
