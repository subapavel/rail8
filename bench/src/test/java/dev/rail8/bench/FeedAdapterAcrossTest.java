package dev.rail8.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.rail8.api.Ack;
import dev.rail8.api.Body;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.settings.Field;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A message the feed delivers across the gate's closing: its delivery begins while the gate is open and its body ends only once
 * an arrive was refused at the closed gate, so the input's last check, made once the body ended, finds the gate closed and
 * refuses it {@code BUSY}; the message is then pushed again and accepted once the gate opened.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class FeedAdapterAcrossTest {

    static final Refused BUSY = new Refused(Refused.Reason.BUSY, Optional.of(Duration.ofSeconds(1)));

    @Test
    void theHeldMessageIsRefusedBusyAtItsLastCheckOnceTheGateWasSeenClosed() throws Exception {
        Gated input = new Gated();
        FeedAdapter feed = new FeedAdapter();
        ((Receive.Listener) feed.receive(input)).start();
        FeedAdapter.Across across = feed.across();   // armed before the push: its first message is held
        CompletableFuture<FeedAdapter.Pushed> pushing = CompletableFuture.supplyAsync(
                () -> feed.push(1, 1, Buffer.buffer("<a/>"), Duration.ofSeconds(5), new AtomicLong()));

        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!across.begun()) {   // its delivery passed the open gate; its body is held
            assertTrue(System.nanoTime() - until < 0, "the held delivery never began");
            Thread.onSpinWait();
        }
        across.watch();
        input.open.set(false);   // the gate closes while the body is held
        across.answered().onComplete(answered -> input.open.set(true));
        CompletableFuture<FeedAdapter.Pushed> refusing = CompletableFuture.supplyAsync(   // its arrive is refused at the closed gate
                () -> feed.push(1, 1, Buffer.buffer("<b/>"), Duration.ofSeconds(5), new AtomicLong()));

        FeedAdapter.Pushed held = pushing.get(10, TimeUnit.SECONDS);
        FeedAdapter.Pushed seen = refusing.get(10, TimeUnit.SECONDS);
        assertEquals(1, held.refusedBusy(), "the held delivery refused at its last check: " + held);
        assertEquals(0, held.window().failed(), "and pushed again until accepted: " + held);
        assertTrue(seen.arriveBusy() > 0, "an arrive refused at the closed gate released it: " + seen);
        assertEquals(0, seen.window().failed(), seen.toString());
    }

    /** An input whose gate is {@link #open}: an arrive and a delivery's start ask it, and once more its last check, after the body ended. */
    static final class Gated implements InputScope {
        final AtomicBoolean open = new AtomicBoolean(true);

        @Override public AdapterScope adapter() { throw new UnsupportedOperationException(); }
        @Override public String key() { return "feed"; }
        @Override public String flow() { return "bench/feed"; }
        @Override public long maxBodyBytes() { return 1024; }
        @Override public <T> T get(Field<T> field) { throw new UnsupportedOperationException(); }
        @Override public <T> T find(Field<T> field) { return null; }
        @Override public void broken(Throwable cause) { }

        @Override
        public Future<Arrival> arrive(Presented presented) {
            if (!open.get()) return Future.failedFuture(BUSY);
            String id = UUID.randomUUID().toString();
            return Future.succeededFuture(new Arrival() {
                @Override public String messageId() { return id; }
                @Override public String flow() { return "bench/feed"; }

                @Override
                public Future<Ack> deliver(Headers headers, Props props, ReadStream<Buffer> body) {
                    if (!open.get()) return Future.failedFuture(BUSY);
                    Promise<Ack> ack = Promise.promise();
                    body.endHandler(end -> ack.handle(open.get() ? Future.succeededFuture(new Ack.Accepted(id)) : Future.failedFuture(BUSY)));
                    body.handler(chunk -> { });
                    return ack.future();
                }

                @Override
                public Future<Ack> deliver(Headers headers, Props props, Keys keys, Body body) {
                    throw new UnsupportedOperationException();
                }
            });
        }
    }
}
