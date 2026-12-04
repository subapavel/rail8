package dev.rail8.testkit;

import dev.rail8.api.Headers;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The partner an {@link InMemoryAdapter} sends to, in memory: it records each message it takes, takes each one way until it
 * is told to reply, and holds what it takes while it is told to hold.
 *
 * @since 0.5
 */
public final class InMemoryPartner implements SendPartner {

    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final List<Promise<Optional<Buffer>>> held = new ArrayList<>();
    private @Nullable Buffer reply;
    private boolean holding;

    @Override
    public List<Received> received() {
        return List.copyOf(received);
    }

    @Override
    public synchronized void replyWith(Buffer body) {
        reply = body.copy();
    }

    @Override
    public synchronized void hold() {
        holding = true;
    }

    @Override
    public void release() {
        List<Promise<Optional<Buffer>>> answered;
        Optional<Buffer> answer;
        synchronized (this) {
            holding = false;
            answered = new ArrayList<>(held);
            held.clear();
            answer = Optional.ofNullable(reply);
        }
        answered.forEach(p -> p.tryComplete(answer));
    }

    /**
     * Takes one message: records it and answers it, now or once released: with the reply's body, or empty for a message
     * taken one way.
     */
    Future<Optional<Buffer>> take(Headers headers, Buffer body) {
        received.add(new Received(headers, body));
        synchronized (this) {
            if (!holding) return Future.succeededFuture(Optional.ofNullable(reply));
            Promise<Optional<Buffer>> answer = Promise.promise();
            held.add(answer);
            return answer.future();
        }
    }
}
