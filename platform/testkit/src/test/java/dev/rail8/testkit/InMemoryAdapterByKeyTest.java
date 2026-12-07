package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The in-memory adapter as the mock of a listening adapter keyed by flow: what a send to a flow's queue hands to the flow. */
class InMemoryAdapterByKeyTest {

    static final Field<String> PATH = Field.text("path", "Path", "Where the input's callers reach it.").required().in();
    static final Description LISTENS = Description.of("listens", Adapter.API)
            .forms(new Forms(Settings.NONE, Settings.of(PATH), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
            .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH))
            .build();
    static final String FLOW = "orders/receive";

    static Vertx vertx;

    @BeforeAll static void startVertx() { vertx = Vertx.vertx(); }

    @AfterAll static void closeVertx() { vertx.close().await(); }

    private static Future<Ack> send(InMemoryAdapter mock, String body) {
        return mock.send(FLOW, new Presented.Nothing(Presented.Via.of("listens", false)), Headers.empty(), new ChunkedReadStream(List.of(Buffer.buffer(body))));
    }

    @Test
    void aSendToTheQueueItsFlowNamesReachesTheFlowAndIsCountedOnceTheFlowSawIt() {
        InMemoryAdapter mock = InMemoryAdapter.byKey(LISTENS);
        List<String> given = new CopyOnWriteArrayList<>();
        ReceiveRun run = new TestScopes(FakeRuntime.create(), vertx).receive(mock, LISTENS, FLOW, Map.of(PATH.name(), "/orders"), 8, (Envelope e) -> {
            given.add(e.id());
            return Future.succeededFuture(new Ack.Nack("no", false));
        });
        run.start().await();

        assertEquals(Ack.Nack.class, send(mock, "first").await().getClass(), "the flow's answer is the sender's");
        Future<Ack> tooLarge = send(mock, "far too large");
        tooLarge.otherwiseEmpty().await();
        assertTrue(tooLarge.failed(), "a body above the limit fails its send");
        send(mock, "second").await();

        assertEquals(2, given.size(), "the flow never saw the body above its limit");
        assertEquals(given, mock.delivered(FLOW), "the message ids the flow saw, in order, refused or not");
        assertEquals(0, mock.waiting(FLOW), "nothing waits on a queue that listens");
        run.stop().await();
    }
}
