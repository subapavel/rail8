package dev.rail8.runtime.node;

import dev.rail8.runtime.db.SilentServer;
import dev.rail8.runtime.db.SilentServer.Peer;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.rail8.runtime.db.SilentServer.DEADLINE_SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The node's stop closes its pools one after the other, each close bound on the node's timer: a pool whose server never closes
 * its side of a socket fails the stop at that bound, and the pools after it are still closed. The test drives the fake clock.
 */
class NodePoolCloseTest {

    static Vertx vertx;

    @BeforeAll
    static void start() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stop() throws InterruptedException {
        SilentServer.closeWithinDeadline(vertx);
    }

    @Test
    void aPoolWhoseServerNeverEndsItsSessionFailsTheStopAtTheBoundAndTheNextPoolsStillClose() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        FakeTimer timer = new FakeTimer(clock);
        try (SilentServer holding = SilentServer.holdingSessions(); SilentServer ending = SilentServer.acceptingLogin()) {
            Pool work = idleConnection(holding);
            Peer workSocket = holding.awaitConnection();
            Pool access = idleConnection(ending);
            Peer accessSocket = ending.awaitConnection();
            Pool counts = idleConnection(ending);
            Peer countsSocket = ending.awaitConnection();
            AtomicBoolean valkeyClosed = new AtomicBoolean();

            OnVirtualThread.Call<Void> stopping = OnVirtualThread.start(() -> Node.closePools(work, access, counts, () -> valkeyClosed.set(true), timer));
            assertTrue(workSocket.closedByClient(), "the work pool's close ended the client's side of its socket");
            awaitPending(timer);
            clock.advance(Node.POOL_CLOSE.minusMillis(1));
            assertFalse(stopping.isDone(), "the stop waits for the work pool while the bound has not passed");
            assertFalse(accessSocket.isClosed(), "the access pool is not closed before the work pool's close ended");

            clock.advance(Duration.ofMillis(1));
            Exception failure = assertThrows(Exception.class, () -> OnVirtualThread.join(stopping));
            assertInstanceOf(TimeoutException.class, failure, "the stop fails at the bound");
            assertEquals("closing the work pool did not answer within PT10S", failure.getMessage());
            assertTrue(accessSocket.closedByClient(), "the access pool was closed after the work pool's close failed");
            assertTrue(countsSocket.closedByClient(), "the counts' pool was closed after the work pool's close failed");
            assertTrue(valkeyClosed.get(), "the Valkey client was closed last");
        }
    }

    /** A pool of one to {@code server} whose connection is open and back in the pool, its socket open, as a node's pools are. */
    private static Pool idleConnection(SilentServer server) throws Exception {
        Pool pool = PgBuilder.pool().connectingTo(server.options()).with(new PoolOptions().setMaxSize(1)).using(vertx).build();
        pool.getConnection().await(DEADLINE_SECONDS, TimeUnit.SECONDS).close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
        return pool;
    }

    /** Waits until the stop has armed its deadline on {@code timer}, so the clock moved next reaches it. */
    private static void awaitPending(FakeTimer timer) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
        while (timer.pending() == 0) {
            if (System.nanoTime() > end) throw new AssertionError("the stop armed no deadline within " + DEADLINE_SECONDS + " s");
            Thread.onSpinWait();
        }
    }
}
