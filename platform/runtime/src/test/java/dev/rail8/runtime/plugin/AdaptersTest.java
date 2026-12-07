package dev.rail8.runtime.plugin;

import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import io.vertx.core.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the node says of the adapters it loads: an adapter without a title loads with one WARNING naming its type and jar;
 * adapters that share a title load with one WARNING per title naming their types; and a describe that fails to link, as a
 * jar built on a newer contract does, refuses the start naming the adapter.
 */
class AdaptersTest {

    static final Forms FORMS = new Forms(Settings.NONE, Settings.of(Field.text("topic", "Topic", "What it hears.").in()),
            Map.of(Direction.IN, Forms.Reach.NO_CONNECTION));

    final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    final Logger logger = Logger.getLogger(Adapters.class.getName());
    final Handler capture = new Handler() {
        @Override public void publish(LogRecord r) { logged.add(r); }
        @Override public void flush() {}
        @Override public void close() {}
    };

    @BeforeEach
    void listen() {
        logger.addHandler(capture);
    }

    @AfterEach
    void stopListening() {
        logger.removeHandler(capture);
    }

    List<String> warnings() {
        return logged.stream().filter(r -> r.getLevel() == Level.WARNING).map(LogRecord::getMessage).toList();
    }

    /** An adapter of {@code type}, titled {@code title} unless it is null, as found in {@code jar}. */
    static Adapters.Found found(String type, String title, String jar) {
        Description.Builder b = Description.of(type, Adapter.API).forms(FORMS).receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY));
        if (title != null) b.title(title);
        Description d = b.build();
        Receives adapter = new Receives() {
            @Override public Description describe() { return d; }
            @Override public Receive receive(InputScope input) { return (Receive.Listener) Future::succeededFuture; }
        };
        return new Adapters.Found("adapter a." + type + " of " + jar, adapter, d, AdaptersTest.class.getClassLoader(), Optional.of(jar),
                Optional.empty(), () -> adapter);
    }

    @Test
    void anAdapterWithoutATitleLoadsWithOneWarningNamingItsTypeAndJar() {
        Adapters.warn(List.of(found("plain", null, "plain.jar"), found("named", "Named", "named.jar")));
        assertEquals(1, warnings().size(), warnings().toString());
        String w = warnings().getFirst();
        assertTrue(w.contains("type plain") && w.contains("plain.jar") && w.contains("declares no title"), w);
    }

    @Test
    void adaptersThatShareATitleLoadWithOneWarningPerTitleNamingTheirTypes() {
        Adapters.warn(List.of(found("aa", "Same", "a.jar"), found("bb", "Same", "b.jar"), found("cc", "Other", "c.jar"),
                found("dd", "Other", "d.jar"), found("ee", "Alone", "e.jar")));
        List<String> w = warnings();
        assertEquals(2, w.size(), w.toString());
        assertTrue(w.stream().anyMatch(x -> x.contains("'Same'") && x.contains("aa") && x.contains("bb") && !x.contains("cc")), w.toString());
        assertTrue(w.stream().anyMatch(x -> x.contains("'Other'") && x.contains("cc") && x.contains("dd")), w.toString());
    }

    @Test
    void aWarningOfEqualTitlesNamesAtMost16Types() {
        List<Adapters.Found> many = new ArrayList<>();
        for (int i = 0; i < 20; i++) many.add(found("t" + (char) ('a' + i), "Same", "j" + i + ".jar"));
        Adapters.warn(many);
        assertEquals(1, warnings().size(), warnings().toString());
        String w = warnings().getFirst();
        assertTrue(w.contains("tp") && !w.contains("tq") && w.contains("and 4 more"), w);
    }

    @Test
    void aDescribeThatFailsToLinkRefusesTheStartNamingTheAdapter() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> Adapters.call("adapter a.New of new.jar",
                AdaptersTest.class.getClassLoader(), "describe()", () -> {
                    throw new NoSuchMethodError("'dev.rail8.api.adapter.Description$Builder dev.rail8.api.adapter.Description$Builder.later()'");
                }));
        assertTrue(refused.getMessage().startsWith("adapter a.New of new.jar: describe() failed: java.lang.NoSuchMethodError"), refused.getMessage());
        assertInstanceOf(LinkageError.class, refused.getCause());
    }
}
