package dev.rail8.api.adapter;

import io.vertx.core.Future;

/**
 * An adapter: one way the platform reaches systems outside it, of one type ({@link Description#type()}). The node finds it
 * with {@link java.util.ServiceLoader}: a jar names it in {@code META-INF/services/dev.rail8.api.adapter.Adapter}, a public
 * class with a public constructor without arguments that opens nothing. An adapter that receives implements
 * {@link Receives}, one that sends implements {@link Sends}, exactly as its description declares.
 *
 * <p>The node calls {@link #describe()}, {@link #begin} and {@link #end()} on its start and stop thread, with the adapter's
 * class loader as the thread's context class loader. The parts it builds run on the node's threads with the node's loader.
 *
 * @since 0.5
 */
public interface Adapter {

    /**
     * The api version of this contract, {@code major.minor}. An adapter passes it to {@link Description#of}, so the version it
     * was built against is compiled into it.
     */
    String API = "0.5";

    /**
     * What the adapter is and offers. The same value on every call. Called once when the node loads the adapter, before
     * Vert.x starts, and by {@code rail8 validate} and {@code rail8 test}. A throw, or a description that does not match the
     * class (a receive side without {@link Receives}, a send side without {@link Sends}, or either the other way round),
     * refuses the start, naming the adapter.
     */
    Description describe();

    /**
     * Called once after {@link #describe()} and before any part is built, also by {@code rail8 validate} and
     * {@code rail8 test}. The adapter keeps {@code scope} and builds what its parts share. Opens nothing. A throw refuses the
     * start.
     */
    default void begin(AdapterScope scope) {}

    /**
     * The orderly end of the adapter as a whole: called once at the node's stop, after every receive part stopped and every
     * send part closed. A failure is logged.
     */
    default Future<Void> end() {
        return Future.succeededFuture();
    }
}
