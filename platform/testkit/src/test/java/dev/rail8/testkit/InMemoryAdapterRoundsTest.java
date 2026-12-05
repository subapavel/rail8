package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.SendSide;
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

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The in-memory adapter as the mock of an adapter that receives in rounds: what a round takes, sets aside and keeps, and the
 * mock keyed by flow, which a test that knows only its flows uses.
 */
class InMemoryAdapterRoundsTest {

    static final Field<String> FOLDER = Field.text("folder", "Folder", "The folder each round reads.").byDefault("/inbox").in();
    static final Description POLLED = Description.of("polled", Adapter.API)
            .forms(new Forms(Settings.NONE, Settings.of(FOLDER), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
            .receive(ReceiveSide.of(Mode.ROUNDS, Exchange.ONE_WAY))
            .build();
    static final String FLOW = "orders/fetch";

    static Vertx vertx;

    @BeforeAll static void startVertx() { vertx = Vertx.vertx(); }

    @AfterAll static void closeVertx() { vertx.close().await(); }

    /** A started input of {@code mock} on {@link #FLOW}, bodies up to 8 bytes, whose flow answers each delivery with the next of {@code acks}. */
    static ReceiveRun started(InMemoryAdapter mock, Deque<String> acks, List<String> given) {
        ReceiveRun run = new TestScopes(FakeRuntime.create(), vertx).receive(mock, POLLED, FLOW, Map.of(), 8, (Envelope e) -> {
            given.add(e.id());
            return Future.succeededFuture(switch (acks.removeFirst()) {
                case "final" -> new Ack.Nack("no", false);
                case "retry" -> new Ack.Nack("full", true);
                default -> new Ack.Accepted(e.id());
            });
        });
        run.start().await();
        return run;
    }

    @Test
    void anInputReadsTheQueueItsFlowNamesAndARoundSetsAsideWhatTheFlowRefusedFinally() {
        InMemoryAdapter mock = InMemoryAdapter.byFlow(POLLED);
        for (String body : List.of("final", "too large", "taken", "retry", "after")) mock.leave(FLOW, Buffer.buffer(body));
        mock.leave("other/flow", Buffer.buffer("elsewhere"));
        List<String> given = new CopyOnWriteArrayList<>();
        ReceiveRun run = started(mock, new ArrayDeque<>(List.of("final", "ok", "retry", "ok", "ok")), given);

        run.round(() -> true).await();

        assertEquals(2, mock.waiting(FLOW), "the final Nack and the body above the limit are set aside, the taken one is gone, the retried one ended the round before the last");
        assertEquals(3, given.size(), "the flow saw the final Nack, the taken one and the retried one; never the body above its limit");
        assertEquals(4, mock.delivered(FLOW).size(), "each delivery is counted, the one the store refused too");
        assertTrue(mock.delivered(FLOW).containsAll(given), "by the message ids the flow saw: " + mock.delivered(FLOW) + " " + given);
        assertEquals(1, mock.waiting("other/flow"), "another flow's queue is left alone");

        run.round(() -> true).await();

        assertEquals(0, mock.waiting(FLOW), "the next round takes the retried message and the one after it; the set-aside ones never come back");
        assertEquals(6, mock.delivered(FLOW).size());
        run.stop().await();
    }

    @Test
    void theMockByFlowIsOnlyForAnAdapterThatReceivesInRoundsAndSendsNothing() {
        Description listens = Description.of("listens", Adapter.API)
                .forms(new Forms(Settings.NONE, Settings.of(FOLDER), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY)).build();
        Description sends = Description.of("both", Adapter.API)
                .forms(new Forms(Settings.NONE, Settings.of(FOLDER), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION, Direction.OUT, Forms.Reach.NO_CONNECTION)))
                .receive(ReceiveSide.of(Mode.ROUNDS, Exchange.ONE_WAY)).send(SendSide.of(Exchange.ONE_WAY)).build();

        assertThrows(IllegalArgumentException.class, () -> InMemoryAdapter.byFlow(listens));
        assertThrows(IllegalArgumentException.class, () -> InMemoryAdapter.byFlow(sends));
    }
}
