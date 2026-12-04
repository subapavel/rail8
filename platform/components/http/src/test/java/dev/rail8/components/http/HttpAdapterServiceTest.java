package dev.rail8.components.http;

import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The http module on the class path: found as the one {@link Adapter}, of type {@code http} and of the adapter API this
 * build carries, and as no {@link Plugin}. It receives on the node's HTTP port, taking a message one way or answering it with
 * the flow's reply and reading every kind the port reads, and every send ends with the partner's reply, limited per partner
 * by the connection's url.
 */
class HttpAdapterServiceTest {

    @Test
    void theModuleIsFoundAsTheHttpAdapterAndAsNoPlugin() {
        List<Adapter> found = ServiceLoader.load(Adapter.class).stream().map(ServiceLoader.Provider::get).toList();
        assertEquals(List.of(HttpAdapter.class), found.stream().map(Object::getClass).toList());
        Description d = found.getFirst().describe();
        assertEquals("http", d.type());
        assertEquals(Adapter.API, d.api());
        assertEquals(List.of(), ServiceLoader.load(Plugin.class).stream().toList(), "no plugin: the adapter is the module");
    }

    @Test
    void itReceivesOnTheNodesPortAndEverySendEndsWithAReply() {
        Description d = new HttpAdapter().describe();
        var receive = d.receive().orElseThrow();
        assertEquals(Mode.LISTENS, receive.mode());
        assertEquals(Exchange.BOTH, receive.exchange());
        assertTrue(receive.isOnNodePort(), "its inputs are served on the node's HTTP port");
        assertEquals(HttpIngress.READS, receive.presentedKinds(), "every kind the port reads");
        var send = d.send().orElseThrow();
        assertEquals(Exchange.REQUEST_REPLY, send.exchange());
        assertEquals(Optional.of(HttpAdapter.URL), send.targetUrl(), "a partner is the connection's url");
        assertEquals(HttpAdapter.FORMS, d.forms());
    }
}
