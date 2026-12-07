package dev.rail8.testkit;

import dev.rail8.api.Headers;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The partner an {@link InMemoryAdapter} sends to, in memory: it records each message it takes, takes each one way until it
 * is told to reply or how to answer, and holds what it takes while it is told to hold.
 *
 * @since 0.5
 */
public final class InMemoryPartner implements SendPartner {

    /**
     * A reply the partner answers a message with: its headers and its body.
     *
     * @since 0.5
     */
    public record Reply(Headers headers, Buffer body) {}

    /**
     * How the partner answers each message it takes.
     *
     * @since 0.5
     */
    @FunctionalInterface
    public interface Answer {
        /**
         * The answer to {@code message}, now or later: a reply, none for a message taken one way, or a failure the send fails
         * with, a {@link dev.rail8.api.NackException} for a refusal.
         */
        Future<Optional<Reply>> answer(Received message);
    }

    /** Takes each message one way. */
    private static final Answer ONE_WAY = message -> Future.succeededFuture(Optional.empty());

    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final List<Held> held = new ArrayList<>();
    private Answer answer = ONE_WAY;
    private boolean holding;

    /** A message taken while the partner holds, and its answer to come. */
    private record Held(Received message, Promise<Optional<Reply>> answer) {}

    @Override
    public List<Received> received() {
        return List.copyOf(received);
    }

    @Override
    public void replyWith(Buffer body) {
        Optional<Reply> reply = Optional.of(new Reply(Headers.empty(), body.copy()));
        answerWith(message -> Future.succeededFuture(reply));
    }

    /** From now on the partner answers each message it takes, and each it holds once released, as {@code answer} says. */
    public synchronized void answerWith(Answer answer) {
        this.answer = Objects.requireNonNull(answer, "answer");
    }

    @Override
    public synchronized void hold() {
        holding = true;
    }

    @Override
    public void release() {
        List<Held> answered;
        Answer now;
        synchronized (this) {
            holding = false;
            answered = new ArrayList<>(held);
            held.clear();
            now = answer;
        }
        answered.forEach(h -> answer(now, h.message()).onComplete(h.answer()));
    }

    /**
     * Takes one message: records it and answers it, now or once released, as its answer says: a reply, empty for a message
     * taken one way, or a failure.
     */
    Future<Optional<Reply>> take(Headers headers, Buffer body) {
        Received message = new Received(headers, body);
        received.add(message);
        Answer now;
        synchronized (this) {
            if (holding) {
                Promise<Optional<Reply>> later = Promise.promise();
                held.add(new Held(message, later));
                return later.future();
            }
            now = answer;
        }
        return answer(now, message);
    }

    /** {@code answer}'s answer to {@code message}; one that throws or gives none fails. */
    private static Future<Optional<Reply>> answer(Answer answer, Received message) {
        return Future.<Optional<Reply>>future(p -> answer.answer(message).onComplete(p));
    }
}
