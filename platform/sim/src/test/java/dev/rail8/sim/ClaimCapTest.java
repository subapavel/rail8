package dev.rail8.sim;

import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.testkit.FakeClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The claim cap tells each item a fast path hands out once, however often the fast path is sent again. */
class ClaimCapTest {

    static final Duration LEASE = Duration.ofSeconds(30);

    @Test
    void aFastPathSentAgainThatAnswersTheSameHandOutIsToldOnce() {
        InMemoryWorkQueue inner = new InMemoryWorkQueue(FakeClock.at(Instant.parse("2026-01-01T00:00:00Z")));
        List<String> taken = new ArrayList<>();
        ClaimCap cap = new ClaimCap(inner, new Runs(), (i, w) -> { }, (i, w) -> taken.add(i.messageId() + "@" + i.attempts()));
        for (String id : List.of("m1", "m2", "m3")) inner.enqueue(id, "t", 1, "K").await();
        WorkQueue.Item first = inner.claim("w1", "t", 1, LEASE).await().getFirst();

        WorkQueue.Item second = cap.completeAndTakeNext(first.seq(), "t", "K", first.attempts(), "w1", LEASE).await().next().orElseThrow();
        WorkQueue.Item again = cap.completeAndTakeNext(first.seq(), "t", "K", first.attempts(), "w1", LEASE).await().next().orElseThrow();
        assertEquals(second, again, "the resend answers the same hand-out");
        assertEquals(List.of("m2@1"), taken, "the same hand-out is told once");

        cap.completeAndTakeNext(second.seq(), "t", "K", second.attempts(), "w1", LEASE).await();
        assertEquals(List.of("m2@1", "m3@1"), taken, "the next hand-out is told");
    }
}
