package dev.rail8.runtime.adapter;

import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.Receives;
import dev.rail8.core.record.Stamps;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * One build (one generation) of an adapter's receive part for one input, run as one of the node's consumers, so the node
 * starts and restarts it as it does any consumer, and gates an input that receives on one node at a time.
 *
 * <p>{@link #start()} builds the part on a virtual thread of its own ({@link Receives#receive}) and starts a {@code Listener};
 * a part in rounds opens nothing, and the node's driver runs its rounds ({@link #open}). A throw of either, a part of the wrong
 * kind for the side's mode or a failed start fails it. {@link #broken()} fails with the first break the part reports through
 * its input. {@link #stop()} refuses new messages at once, then, once the start settled, calls the part's stop once, on a
 * virtual thread of its own, and completes when that stop has completed and the caller of every message handed to the flow
 * has its {@code Ack}; a part in rounds is stopped only after those {@code Ack}s.
 */
@SuppressWarnings("deprecation")   // the node's consumer, which the node's lifecycle runs
final class NativeConsumer implements dev.rail8.api.Consumer, InputGate, RoundsInput {

    private final String type;
    private final Receives receives;
    private final NativeInput input;
    private final Promise<Void> started = Promise.promise();
    private volatile @Nullable Receive part;

    NativeConsumer(String type, Receives receives, NativeInput input) {
        this.type = Objects.requireNonNull(type, "type");
        this.receives = Objects.requireNonNull(receives, "receives");
        this.input = Objects.requireNonNull(input, "input");
    }

    @Override
    public Future<Void> start() {
        Thread.ofVirtual().name("rail8-receive-" + input.flow()).start(() -> {
            try {
                Receive built = receives.receive(input);
                if (input.rounds() ? !(built instanceof Receive.Rounds) : !(built instanceof Receive.Listener)) {
                    throw new IllegalStateException("adapter '" + type + "' built " + (built == null ? "no receive part" : built instanceof Receive.Rounds
                            ? "a part that runs in rounds" : "a part that listens or connects") + " for flow '" + input.flow() + "', whose receive side "
                            + (input.rounds() ? "runs in rounds" : "listens or connects"));
                }
                part = built;
                if (built instanceof Receive.Listener listener) {
                    Future.<Void>future(begun -> listener.start().onComplete(begun)).onComplete(begun -> {
                        if (begun.failed()) started.tryFail(Stamps.stamp(begun.cause(), type));
                        else started.tryComplete();
                    });
                }
                else started.tryComplete();   // a part in rounds opens nothing
            } catch (Throwable failed) {   // an Error of the adapter's code fails this start, as a throw of a consumer's start does
                started.tryFail(Stamps.stamp(failed, type));
            }
        });
        return started.future();
    }

    @Override
    public Future<Void> broken() {
        return input.breaks();
    }

    @Override
    public Future<Void> stop() {
        Future<Void> drained = input.stop();
        return started.future().transform(settled -> switch (part) {
            case Receive.Listener listener -> Future.join(drained, onItsOwnThread(listener::stop)).mapEmpty();
            case Receive.Rounds rounds -> drained.transform(acked -> onItsOwnThread(rounds::stop));
            case null -> drained;
        });
    }

    /**
     * Runs the part's {@code stop} on a virtual thread of its own, wherever the start or the drain completed: a stop may block,
     * and on a Vert.x event loop that would stall the loop. A throw fails the stop.
     */
    private Future<Void> onItsOwnThread(Supplier<Future<Void>> stop) {
        Promise<Void> stopped = Promise.promise();
        Thread.ofVirtual().name("rail8-receive-stop-" + input.flow()).start(() -> Future.<Void>future(done -> stop.get().onComplete(done)).onComplete(stopped));
        return stopped.future();
    }

    @Override
    public RoundsInput.Round open(BooleanSupplier window) {
        if (!(part instanceof Receive.Rounds rounds)) throw new IllegalStateException("flow '" + input.flow() + "' has no part in rounds built");
        return input.open(rounds, window);
    }

    /** The input this build was given. */
    NativeInput input() {
        return input;
    }

    @Override
    public void gate(BooleanSupplier open) {
        input.gate(open);
    }
}
