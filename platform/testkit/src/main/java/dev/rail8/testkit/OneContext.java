package dev.rail8.testkit;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;

import java.util.function.Supplier;

/**
 * Wires a test's HTTP call in one task on a Vert.x context, for a test that calls from a thread outside Vert.x. Such a
 * thread attaches each stage ({@code .compose(res -> res.body())} among them) while an event loop already runs the stages
 * before it; when the thread is slow to attach the last one, the response can arrive and end before its {@code body()} is
 * set, and Vert.x drops the chunks it got meanwhile: the answer comes back with its status and headers and an empty body.
 * Wired in one task on the context that then receives the response, every stage is attached before any of the response is
 * handled.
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
