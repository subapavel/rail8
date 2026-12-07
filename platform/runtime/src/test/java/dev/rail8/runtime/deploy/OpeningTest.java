package dev.rail8.runtime.deploy;

import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.Presented;
import dev.rail8.api.Refused;
import dev.rail8.core.node.Fence;
import io.vertx.core.Future;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The gates of the flows one install brings: shut, an entry refuses {@code busy} with a second to wait before anything of a
 * message is handed on, and a worker's fence is closed — a {@link Fence} with no time left, so a send stays bounded in time;
 * opened, flow by flow, the entry admits as {@link Entries#admitting} does and the fence is the node's, read live. A gate opens
 * once and never shuts again.
 */
class OpeningTest {

    static final Presented NOTHING = new Presented.Nothing(new Presented.Via("127.0.0.1", false, false, Optional.empty()));

    /** A delivery that counts what it is handed. */
    final AtomicInteger delivered = new AtomicInteger();
    final Function<Envelope, Future<Ack>> delivery = e -> {
        delivered.incrementAndGet();
        return Future.succeededFuture(new Ack.Accepted(e.id()));
    };

    @Test
    void aShutEntryRefusesBusyAndAShutFenceIsClosedWithNoTimeLeft() {
        Opening opening = new Opening();
        Future<Function<Envelope, Future<Ack>>> entered = opening.entry("p/a", delivery).enter(NOTHING);

        Refused refused = assertInstanceOf(Refused.class, entered.cause());
        assertEquals(Refused.Reason.BUSY, refused.reason());
        assertEquals(Optional.of(Duration.ofSeconds(1)), refused.retryAfter());
        assertEquals(0, delivered.get());

        Fence node = () -> 5_000_000_000L;
        BooleanSupplier fence = opening.fence("p/a", node);
        Fence bounded = assertInstanceOf(Fence.class, fence, "a node Fence stays a Fence");
        assertEquals(0, bounded.openNanos());
        assertFalse(fence.getAsBoolean());
        assertFalse(opening.isOpen("p/a"));
    }

    @Test
    void openingOneFlowLeavesAnotherShutAndOpensOnceForGood() {
        Opening opening = new Opening();
        AtomicBoolean nodeOpen = new AtomicBoolean(true);
        BooleanSupplier a = opening.fence("p/a", nodeOpen::get);
        BooleanSupplier b = opening.fence("p/b", nodeOpen::get);
        Fence node = () -> 7L;
        Fence timed = (Fence) opening.fence("p/a", node);

        opening.open("p/a");
        opening.open("p/a");   // once: a second call changes nothing and never throws

        assertTrue(opening.isOpen("p/a"));
        assertTrue(a.getAsBoolean());
        assertEquals(7L, timed.openNanos(), "open: the node's fence, read live");
        nodeOpen.set(false);
        assertFalse(a.getAsBoolean(), "open: exactly the node's fence");
        assertFalse(opening.isOpen("p/b"));
        assertFalse(b.getAsBoolean());
        assertInstanceOf(Refused.class, opening.entry("p/b", delivery).enter(NOTHING).cause());

        Function<Envelope, Future<Ack>> handler = opening.entry("p/a", delivery).enter(NOTHING).result();
        assertTrue(handler != null, "the open entry admits");
    }

    @Test
    void anEntryBuiltBeforeTheOpeningAdmitsOnceOpen() {
        Opening opening = new Opening();
        var entry = opening.entry("p/a", delivery);
        assertTrue(entry.enter(NOTHING).failed());

        opening.open("p/a");
        assertTrue(entry.enter(NOTHING).succeeded(), "read at each enter");
    }
}
