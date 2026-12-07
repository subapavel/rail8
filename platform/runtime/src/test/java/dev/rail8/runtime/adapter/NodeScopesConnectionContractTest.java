package dev.rail8.runtime.adapter;

import dev.rail8.api.CredentialKind;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.testkit.InMemoryAdapter;

import java.util.Map;

/**
 * The contract suite's receive cases over the node's own scopes for an input in {@link Mode#CONNECTION}: one the node lets
 * receive on one node at a time, which takes a message only while the node holds it. The scopes hold it, as a node that took
 * the input's lease does, so every case runs a receive the node let through.
 */
class NodeScopesConnectionContractTest extends NodeScopesContractTest {

    static final Description CONNECTED = Description.of("connected", Adapter.API).title("Connected")
            .forms(new Forms(Settings.NONE, Settings.of(InMemoryAdapter.QUEUE), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
            .receive(ReceiveSide.of(Mode.CONNECTION, Exchange.BOTH).presents(CredentialKind.BASIC, CredentialKind.CERTIFICATE).place(InMemoryAdapter.QUEUE))
            .build();

    @Override protected InMemoryAdapter adapter() { return new InMemoryAdapter(CONNECTED, InMemoryAdapter.QUEUE, InMemoryAdapter.PARTNER); }
}
