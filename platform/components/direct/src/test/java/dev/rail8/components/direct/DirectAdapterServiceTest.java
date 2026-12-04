package dev.rail8.components.direct;

import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The direct module on the class path: found as the one {@link Adapter}, of type {@code direct} and of the adapter API this
 * build carries, and as no {@link Plugin}. Its inputs listen on their internal address and answer with the flow's reply or
 * take the message one way; its sends call the flow serving the step's address and end either way.
 */
class DirectAdapterServiceTest {

    @Test
    void theModuleIsFoundAsTheDirectAdapterAndAsNoPlugin() {
        List<Adapter> found = ServiceLoader.load(Adapter.class).stream().map(ServiceLoader.Provider::get).toList();
        assertEquals(List.of(DirectAdapter.class), found.stream().map(Object::getClass).toList());
        Description d = found.getFirst().describe();
        assertEquals("direct", d.type());
        assertEquals(Adapter.API, d.api());
        assertEquals(List.of(), ServiceLoader.load(Plugin.class).stream().toList(), "no plugin: the adapter is the module");
    }

    @Test
    void bothSidesAreInternalOnTheFlowsAddress() {
        Description d = new DirectAdapter().describe();
        var receive = d.receive().orElseThrow();
        assertEquals(Mode.LISTENS, receive.mode());
        assertEquals(Exchange.BOTH, receive.exchange());
        assertFalse(receive.isOnNodePort(), "nothing outside the node reaches it");
        assertEquals(Set.of(), receive.presentedKinds(), "a local caller presents nothing");
        assertEquals(Optional.of(DirectAdapter.ADDRESS), receive.internalAddress());
        var send = d.send().orElseThrow();
        assertEquals(Exchange.BOTH, send.exchange());
        assertEquals(Optional.of(DirectAdapter.ADDRESS), send.internalAddress());
        assertEquals(DirectAdapter.FORMS, d.forms());
    }
}
