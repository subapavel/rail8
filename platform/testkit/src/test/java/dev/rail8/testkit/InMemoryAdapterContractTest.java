package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.RetryCondition;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import org.junit.jupiter.api.Nested;

import java.util.Map;
import java.util.OptionalLong;

/**
 * The in-memory adapter passes the contract suite over the testkit's scopes, presenting two kinds and presenting none, on
 * both its sides, and so does it as the mock of another adapter, keyed by that adapter's fields or by flow and connection.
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

    /** The in-memory adapter as the mock of another adapter: that adapter's description, its inputs and connections keyed by its fields. */
    @Nested
    class MockingAnotherAdapter extends AdapterContract {
        static final Field<String> PATH = Field.text("path", "Path", "Where the input's callers reach it.").required().in();
        static final Field<String> HOST = Field.text("host", "Host", "The host the connection sends to.").required().out().server();
        static final Description OTHER = Description.of("other", Adapter.API).title("Other")
                .forms(new Forms(Settings.of(HOST), Settings.of(PATH),
                        Map.of(Direction.IN, Forms.Reach.NO_CONNECTION, Direction.OUT, Forms.Reach.CONNECTION)))
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).presents(CredentialKind.API_KEY))
                .send(SendSide.of(Exchange.BOTH).retryOn(RetryCondition.of("unreachable", "Unreachable").byDefault(),
                        RetryCondition.coded("refused", "Refused", 1, 99).byDefault("1-9")))
                .build();

        @Override protected InMemoryAdapter adapter() { return new InMemoryAdapter(OTHER, PATH, HOST); }

        /** The partner in memory fails the send with the condition, a coded one with its smallest code. */
        @Override
        protected Map<String, Object> provoke(SendPartner partner, RetryCondition condition) {
            ((InMemoryPartner) partner).failWith(condition.name(), condition.coded() ? OptionalLong.of(condition.min()) : OptionalLong.empty());
            return connectionValues();
        }

        @Override protected Map<String, Object> values() { return Map.of(PATH.name(), "/orders"); }

        @Override protected Map<String, Object> connectionValues() { return Map.of(HOST.name(), "billing.example"); }

        @Override protected SendPartner partner(Sends adapter) { return ((InMemoryAdapter) adapter).partner("billing.example"); }

        @Override
        protected Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body) {
            return ((InMemoryAdapter) adapter).send("/orders", presented, Headers.empty(), body);
        }
    }

    /** The in-memory adapter as the mock of an adapter that receives in rounds: each round delivers what waits at its queue. */
    @Nested
    class MockingAnAdapterInRounds extends AdapterContract {
        static final Field<String> FOLDER = Field.text("folder", "Folder", "The folder each round reads.").required().in();
        static final Description POLLED = Description.of("polled", Adapter.API).title("Polled")
                .forms(new Forms(Settings.NONE, Settings.of(FOLDER), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
                .receive(ReceiveSide.of(Mode.ROUNDS, Exchange.ONE_WAY))
                .build();

        @Override protected InMemoryAdapter adapter() { return new InMemoryAdapter(POLLED, FOLDER, InMemoryAdapter.PARTNER); }

        @Override protected Map<String, Object> values() { return Map.of(FOLDER.name(), "/inbox"); }

        @Override protected void leave(Receives adapter, String body) { ((InMemoryAdapter) adapter).leave("/inbox", Buffer.buffer(body)); }
    }

    /**
     * The in-memory adapter as the mock of another adapter keyed by flow and connection, which a test that knows neither its
     * fields uses: an input on the queue its flow names, a connection sending to the partner its key names.
     */
    @Nested
    class MockingAnotherAdapterByKey extends AdapterContract {
        @Override protected InMemoryAdapter adapter() { return InMemoryAdapter.byKey(MockingAnotherAdapter.OTHER); }

        @Override protected Map<String, Object> values() { return Map.of(MockingAnotherAdapter.PATH.name(), "/orders"); }

        @Override protected Map<String, Object> connectionValues() { return Map.of(MockingAnotherAdapter.HOST.name(), "billing.example"); }

        @Override protected SendPartner partner(Sends adapter) { return ((InMemoryAdapter) adapter).partner(CONNECTION); }

        @Override
        protected Map<String, Object> provoke(SendPartner partner, RetryCondition condition) {
            ((InMemoryPartner) partner).failWith(condition.name(), condition.coded() ? OptionalLong.of(condition.min()) : OptionalLong.empty());
            return connectionValues();
        }

        @Override
        protected Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body) {
            return ((InMemoryAdapter) adapter).send(FLOW, presented, Headers.empty(), body);
        }
    }

    /** The in-memory adapter as the mock of an adapter that receives in rounds, keyed by flow: each round delivers what waits at its flow. */
    @Nested
    class MockingAnAdapterInRoundsByKey extends AdapterContract {
        @Override protected InMemoryAdapter adapter() { return InMemoryAdapter.byKey(MockingAnAdapterInRounds.POLLED); }

        @Override protected Map<String, Object> values() { return Map.of(MockingAnAdapterInRounds.FOLDER.name(), "/inbox"); }

        @Override protected void leave(Receives adapter, String body) { ((InMemoryAdapter) adapter).leave(FLOW, Buffer.buffer(body)); }
    }
}
