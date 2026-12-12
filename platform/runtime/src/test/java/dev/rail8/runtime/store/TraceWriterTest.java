package dev.rail8.runtime.store;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TraceWriterTest {
    @Test void countsInFlightReservationsAndLeavesRoomForAnotherExecution() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var completed = new AtomicInteger();
        try (var writer = new TraceWriter(1024, 16L << 20)) {
            try {
                assertTrue(writer.offer("busy", 4L << 20, () -> {
                    entered.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException stopped) {
                        throw new AssertionError(stopped);
                    }
                }));
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                assertFalse(writer.offer("busy", 1, completed::incrementAndGet));
                for (int i = 0; i < 256; i++) assertTrue(writer.offer("other", 1, completed::incrementAndGet));
                assertFalse(writer.offer("other", 1, completed::incrementAndGet));
                assertTrue(writer.offer("third", 1, completed::incrementAndGet));
                assertEquals(2, writer.omitted());
            } finally {
                release.countDown();
            }
        }
        assertEquals(257, completed.get());
    }
}
