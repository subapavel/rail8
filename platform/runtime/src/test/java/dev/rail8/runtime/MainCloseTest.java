package dev.rail8.runtime;

import dev.rail8.runtime.db.SilentServer;
import dev.rail8.runtime.db.SilentServer.Peer;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.plugin.Plugins;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static dev.rail8.runtime.db.SilentServer.DEADLINE_SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The stopping node's last wait, the close of its Vert.x, is bound on a timer: a Vert.x whose pool waits on a socket its server
 * never closes fails the stop at that bound, so the process can end; after a failed start that failure is one line, and the node
 * still answers 1. The tests drive the fake clock.
 */
class MainCloseTest {

    @Test
    void aVertxWhosePoolNeverClosesFailsTheStopAtTheBound() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        FakeTimer timer = new FakeTimer(clock);
        Vertx vertx = Vertx.vertx();
        try (SilentServer holding = SilentServer.holdingSessions()) {
            Pool pool = PgBuilder.pool().connectingTo(holding.options()).with(new PoolOptions().setMaxSize(1)).using(vertx).build();
            pool.getConnection().await(DEADLINE_SECONDS, TimeUnit.SECONDS).close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            Peer socket = holding.awaitConnection();
            Plugins plugins = Plugins.fromEnv(Map.of());

            OnVirtualThread.Call<Void> stopping = OnVirtualThread.start(() -> Main.close(vertx, plugins, timer));
            assertTrue(socket.closedByClient(), "the close of Vert.x ended the client's side of the pool's socket");
            awaitPending(timer);
            clock.advance(Main.VERTX_CLOSE.minusMillis(1));
            assertFalse(stopping.isDone(), "the stop waits for Vert.x while the bound has not passed");

            clock.advance(Duration.ofMillis(1));
            Exception failure = assertThrows(Exception.class, () -> OnVirtualThread.join(stopping));
            assertInstanceOf(TimeoutException.class, failure, "the stop fails at the bound");
            assertEquals("closing Vert.x did not answer within PT10S", failure.getMessage());
        }
        SilentServer.closeWithinDeadline(vertx);   // after the server closed its sockets: its pool's close and Vert.x's ended
    }

    @Test
    void aVertxThatDoesNotCloseAfterAFailedStartIsOneLineAndTheNodeStillExits() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        FakeTimer timer = new FakeTimer(clock);
        Vertx vertx = Vertx.vertx();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try (SilentServer holding = SilentServer.holdingSessions()) {
            Pool pool = PgBuilder.pool().connectingTo(holding.options()).with(new PoolOptions().setMaxSize(1)).using(vertx).build();
            pool.getConnection().await(DEADLINE_SECONDS, TimeUnit.SECONDS).close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            Peer socket = holding.awaitConnection();
            Plugins plugins = Plugins.fromEnv(Map.of());

            OnVirtualThread.Call<Main.Started> ending =
                    OnVirtualThread.start(() -> Main.notStarted(vertx, plugins, timer, new PrintStream(err, true, StandardCharsets.UTF_8)));
            assertTrue(socket.closedByClient(), "the close of Vert.x ended the client's side of the pool's socket");
            awaitPending(timer);
            clock.advance(Main.VERTX_CLOSE);

            assertEquals(1, OnVirtualThread.join(ending).code(), "the node that did not start answers 1, so its process exits");
            assertEquals("rail8: closing after the failed start failed: closing Vert.x did not answer within PT10S" + System.lineSeparator(),
                    err.toString(StandardCharsets.UTF_8));
        }
        SilentServer.closeWithinDeadline(vertx);
    }

    /**
     * Waits until the stop has armed its deadline on {@code timer}, so the clock moved next reaches it. Called once Vert.x's close
     * began: the adapters' end, which comes before it, has ended and taken its own deadline back by then.
     */
    private static void awaitPending(FakeTimer timer) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
        while (timer.pending() == 0) {
            if (System.nanoTime() > end) throw new AssertionError("the stop armed no deadline within " + DEADLINE_SECONDS + " s");
            Thread.onSpinWait();
        }
    }
}
