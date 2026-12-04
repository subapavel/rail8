package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.Sends;
import io.vertx.core.Future;

import java.util.Map;
import java.util.function.Function;

/**
 * Where {@link AdapterContract} gets the scopes it runs an adapter with: {@link TestScopes}, or the node's own.
 *
 * @since 0.5
 */
public interface Scopes {

    /** The scope of {@code adapter}, described by {@code description}: one per case, the same on every call. */
    AdapterScope adapter(Adapter adapter, Description description);

    /**
     * A fresh build of {@code adapter}'s receive part for one input of the flow {@code flow}, not started: its input
     * reads {@code values}, the values of the fields of both forms that serve in, and hands each message to {@code delivery}.
     */
    ReceiveRun receive(Receives adapter, Description description, String flow, Map<String, Object> values, long maxBodyBytes,
                       Function<Envelope, Future<Ack>> delivery);

    /**
     * A fresh build of {@code adapter}'s send part for the connection {@code key}, its prepare started in the background: its
     * connection reads {@code connection}, the values of the connection form's fields that serve out, over the form's
     * defaults. A throw of the adapter's {@code send} comes out as it is.
     */
    SendRun send(Sends adapter, Description description, String key, Map<String, Object> connection);

    /** The store every message's body, and every reply's, is written into. */
    InMemoryBlobStore blobs();
}
