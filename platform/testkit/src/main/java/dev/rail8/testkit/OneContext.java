package dev.rail8.testkit;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;

import java.util.function.Supplier;

/**
 * Starts a test's HTTP call on one Vert.x context, for a test that calls from a thread outside Vert.x. Such a thread gets a
 * context of its own for each request; when the request's pooled connection lives on another event loop, the response's
 * chunks can reach the response before the test's {@code body()} is set on it, and Vert.x drops them: the answer comes back
 * with its status and headers and an empty body. Started on one context, every request of a client opens its connections on
 * that context's event loop, and the call's head, body and listeners run on that one thread in order.
 *
 * @since 0.1
 */
public final class OneContext {

    private OneContext() {}

    /** Runs {@code call} on {@code context} and gives its answer; {@code context} is the one every call of the client starts on. */
    public static <T> Future<T> call(Context context, Supplier<Future<T>> call) {
        Promise<T> answer = Promise.promise();
        context.runOnContext(v -> {
            try {
                call.get().onComplete(answer);
            } catch (RuntimeException e) {
                answer.fail(e);
            }
        });
        return answer.future();
    }
}
