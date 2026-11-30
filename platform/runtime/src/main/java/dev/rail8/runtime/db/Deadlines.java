package dev.rail8.runtime.db;

import dev.rail8.api.Timer;
import io.vertx.core.Future;
import io.vertx.core.Promise;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeoutException;

/**
 * The bound on a call to Postgres over a connection that is not pooled, on the node's injected {@link Timer}: the client has no
 * timeout of its own for a server that went silent.
 *
 * @since 0.1
 */
public final class Deadlines {

    private Deadlines() {
    }

    /**
     * {@code call} as its own answer, or a {@link TimeoutException} when it has not answered {@code bound} after this call; then
     * {@code expired} runs once, to close the connection the call is waiting on. An answer after that is dropped.
     *
     * @param timer the node's timer
     * @param bound the longest the call waits
     * @param call the call, already sent
     * @param what what the call is, named in the failure
     * @param expired closes the connection the call is on; runs at most once, never when the call answered in time
     * @return the call's answer, or its failure at the bound
     */
    public static <T> Future<T> within(Timer timer, Duration bound, Future<T> call, String what, Runnable expired) {
        Objects.requireNonNull(timer, "timer");
        Objects.requireNonNull(bound, "bound");
        Objects.requireNonNull(expired, "expired");
        Promise<T> answer = Promise.promise();
        Timer.Cancellable deadline = timer.schedule(bound, () -> {
            if (answer.tryFail(new TimeoutException(what + " did not answer within " + bound))) expired.run();
        });
        call.onComplete(done -> {
            deadline.cancel();
            if (done.succeeded()) answer.tryComplete(done.result());
            else answer.tryFail(done.cause());
        });
        return answer.future();
    }
}
