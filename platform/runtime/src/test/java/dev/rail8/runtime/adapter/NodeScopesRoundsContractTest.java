package dev.rail8.runtime.adapter;

import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.testkit.AdapterContract;
import dev.rail8.testkit.InMemoryAdapter;
import io.vertx.core.buffer.Buffer;

import java.util.Map;

/** The contract suite's rounds cases over the node's own scopes: each round run by the node's input in rounds and its gate. */
class NodeScopesRoundsContractTest extends AdapterContract {

    static final Field<String> FOLDER = Field.text("folder", "Folder", "The folder each round reads.").required().in();
    static final Description POLLED = Description.of("polled", Adapter.API)
            .title("Polled")
            .forms(new Forms(Settings.NONE, Settings.of(FOLDER), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
            .receive(ReceiveSide.of(Mode.ROUNDS, Exchange.ONE_WAY))
            .build();

    NodeScopesRoundsContractTest() {
        super(NodeScopes::new);
    }

    @Override protected InMemoryAdapter adapter() { return new InMemoryAdapter(POLLED, FOLDER, InMemoryAdapter.PARTNER); }

    @Override protected Map<String, Object> values() { return Map.of(FOLDER.name(), "/inbox"); }

    @Override protected void leave(Receives adapter, String body) { ((InMemoryAdapter) adapter).leave("/inbox", Buffer.buffer(body)); }
}
