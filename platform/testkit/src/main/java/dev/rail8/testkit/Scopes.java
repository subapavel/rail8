package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Receives;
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
    AdapterScope adapter(Receives adapter, Description description);

    /**
     * A fresh build of {@code adapter}'s receive part for one endpoint of the flow {@code flow}, not started: its endpoint
     * reads {@code values}, the values of the fields of both forms that serve in, and hands each message to {@code delivery}.
     */
    ReceiveRun receive(Receives adapter, Description description, String flow, Map<String, Object> values, long maxBodyBytes,
                       Function<Envelope, Future<Ack>> delivery);

    /** The store every message's body is written into. */
    InMemoryBlobStore blobs();
}
