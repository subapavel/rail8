package dev.rail8.components.sftp;

import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.plugin.Plugin;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The sftp module on the class path: found as the one {@link Adapter}, of type {@code sftp} and of the adapter API this
 * build carries, and as no {@link Plugin}. It receives in rounds, one way, through a connection, from the place its
 * directory and its glob name, and does not send.
 */
class SftpAdapterServiceTest {

    @Test
    void theModuleIsFoundAsTheSftpAdapterAndAsNoPlugin() {
        List<Adapter> found = ServiceLoader.load(Adapter.class).stream().map(ServiceLoader.Provider::get).toList();
        assertEquals(List.of(SftpAdapter.class), found.stream().map(Object::getClass).toList());
        Description d = found.getFirst().describe();
        assertEquals("sftp", d.type());
        assertEquals(Adapter.API, d.api());
        assertEquals(List.of(), ServiceLoader.load(Plugin.class).stream().toList(), "no plugin: the adapter is the module");
    }

    @Test
    void itReceivesInRoundsOneWayThroughAConnectionFromThePlaceItsDirAndGlobNameAndDoesNotSend() {
        Description d = new SftpAdapter().describe();
        var receive = d.receive().orElseThrow();
        assertEquals(Mode.ROUNDS, receive.mode());
        assertEquals(Exchange.ONE_WAY, receive.exchange());
        assertEquals(List.of("dir", "glob"), receive.placeFields().stream().map(Field::name).toList());
        assertEquals(Optional.empty(), d.send());
        assertTrue(d.forms().connects(Direction.IN), "the in direction reaches a connection");
        assertFalse(d.forms().serves(Direction.OUT), "and there is no out direction");
    }
}
