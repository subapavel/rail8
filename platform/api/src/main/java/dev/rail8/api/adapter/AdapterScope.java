package dev.rail8.api.adapter;

import dev.rail8.api.IdGenerator;
import dev.rail8.api.Timer;
import dev.rail8.api.plugin.HttpIngress;
import io.vertx.core.Vertx;

import java.time.Clock;

/**
 * The whole adapter: one object per adapter per node start, handed to {@link Adapter#begin}. Implemented only by the node and
 * the testkit; a new service is a new method.
 *
 * @since 0.5
 */
public interface AdapterScope {

    /** The node's clock. */
    Clock clock();

    /** The node's timer. */
    Timer timer();

    /** Ids for the adapter's own needs. A message's id comes from its {@link Arrival} or its out envelope. */
    IdGenerator ids();

    /** The Vert.x the node runs on. */
    Vertx vertx();

    /** The node's HTTP port; {@link HttpIngress#NONE} where none is open. */
    HttpIngress http();
}
