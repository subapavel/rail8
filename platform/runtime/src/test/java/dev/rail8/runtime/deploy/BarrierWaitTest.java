package dev.rail8.runtime.deploy;

import dev.rail8.testkit.FakeClock;
import io.vertx.core.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BarrierWaitTest {

    static final Duration BOUND = Duration.ofSeconds(30);
    static final Future<Optional<Duration>> BARRED = Future.succeededFuture(Optional.empty());

    final FakeClock clock = FakeClock.at(Instant.parse("2026-01-01T00:00:00Z"));
    final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    final Logger logger = Logger.getLogger(BarrierWait.class.getName());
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

    List<String> lines() {
        return logged.stream().map(LogRecord::getMessage).toList();
    }

    @Test
    void aGenerationBarredForTheBoundLogsOneLineNamingItsFlowPlaceAndRevision() {
        BarrierWait wait = new BarrierWait("shop/orders", "acme/erp/inbox", "sha256:abc", clock, BOUND);
        assertEquals(Optional.empty(), wait.answered(BARRED).result(), "the answer is passed on as it is");
        clock.advance(BOUND.minusMillis(1));
        wait.answered(BARRED);
        assertEquals(List.of(), lines(), "nothing before the bound");

        clock.advance(Duration.ofMillis(1));
        wait.answered(BARRED);
        assertEquals(List.of("flow 'shop/orders': its input 'acme/erp/inbox' has waited 30s or longer at the start barrier of revision"
                + " sha256:abc: it starts once the deploy that made it committed and no older generation of the flow holds the place on any node"),
                lines());
        assertEquals(Level.INFO, logged.getFirst().getLevel());

        clock.advance(BOUND);
        wait.answered(BARRED);
        assertEquals(1, logged.size(), "one line per generation");
    }

    @Test
    void aFlowWithNoPlaceNamesNoInput() {
        BarrierWait wait = new BarrierWait("shop/orders", null, "sha256:abc", clock, BOUND);
        wait.answered(BARRED);
        clock.advance(BOUND);
        wait.answered(BARRED);
        assertEquals(List.of("flow 'shop/orders' has waited 30s or longer at the start barrier of revision sha256:abc: it starts once the deploy"
                + " that made it committed and no older generation of the flow holds its exclusive input on any node"), lines());
    }

    @Test
    void aBarrierThatCannotBeReadCountsAsBarredAndAClearOneDoesNot() {
        BarrierWait wait = new BarrierWait("shop/orders", null, "sha256:abc", clock, BOUND);
        wait.answered(Future.failedFuture("store down"));
        clock.advance(BOUND);
        wait.answered(Future.succeededFuture(Optional.of(Duration.ZERO)));
        assertEquals(List.of(), lines(), "a clear answer logs nothing");

        wait.answered(Future.failedFuture("store down"));
        assertEquals(List.of("flow 'shop/orders' has waited 30s or longer at the start barrier of revision sha256:abc: the barrier could not be read"),
                lines());
    }
}
