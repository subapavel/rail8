package dev.rail8.core.dlq;

import dev.rail8.api.BlobKey;
import dev.rail8.api.Envelope;
import dev.rail8.api.Hash;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.api.Props;
import dev.rail8.api.StepConfig;
import dev.rail8.core.record.Phrases;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * A message parked in the dead letter queue after its final failure: the failed step's input envelope by reference — enough to run that step again without any snapshot — with the step,
 * the error and the versions the message ran with. Never the bytes.
 *
 * @param messageId the message; one row per message
 * @param step the step that failed (1..n; ingress never parks)
 * @param stepPath its path, the ids from the outermost call of a local process to the step joined by {@code /}
 * @param error the failure, as text
 * @param parkedAt when, on the runtime's clock
 * @param bodyKey where the step's input body lives
 * @param partitionKey the partition key of the work item a worker parked: what a restart enqueues the message under; empty
 *                     for an unkeyed item, for a park outside a worker (a step's) and for a row stored without one
 * @param phrase the phrase the failure was recorded with ({@link Phrases#recorded}); empty when it has none
 * @since 0.1
 */
public record Parked(String messageId, String flow, int step, String stepPath, String error, Instant parkedAt, Headers headers, Props props, Keys keys,
                     Hash bodyHash, long bodySize, BlobKey bodyKey, Map<String, String> versions, Optional<String> partitionKey,
                     Map<String, Object> phrase) {

    public Parked {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(stepPath, "stepPath");
        Objects.requireNonNull(error, "error");
        Objects.requireNonNull(parkedAt, "parkedAt");
        Objects.requireNonNull(headers, "headers");
        Objects.requireNonNull(props, "props");
        Objects.requireNonNull(keys, "keys");
        Objects.requireNonNull(bodyHash, "bodyHash");
        Objects.requireNonNull(bodyKey, "bodyKey");
        Objects.requireNonNull(partitionKey, "partitionKey");
        Objects.requireNonNull(phrase, "phrase");
        if (step < 1) throw new IllegalArgumentException("a parked step is 1 or more (ingress never parks), was " + step);
        if (bodySize < 0) throw new IllegalArgumentException("bodySize < 0");
        versions = Map.copyOf(versions);
        phrase = Phrases.frozen(phrase);
    }

    /** A row without a phrase. */
    public Parked(String messageId, String flow, int step, String stepPath, String error, Instant parkedAt, Headers headers, Props props, Keys keys,
                  Hash bodyHash, long bodySize, BlobKey bodyKey, Map<String, String> versions, Optional<String> partitionKey) {
        this(messageId, flow, step, stepPath, error, parkedAt, headers, props, keys, bodyHash, bodySize, bodyKey, versions, partitionKey, Map.of());
    }

    /** A row that keeps no partition key and no phrase. */
    public Parked(String messageId, String flow, int step, String stepPath, String error, Instant parkedAt, Headers headers, Props props, Keys keys,
                  Hash bodyHash, long bodySize, BlobKey bodyKey, Map<String, String> versions) {
        this(messageId, flow, step, stepPath, error, parkedAt, headers, props, keys, bodyHash, bodySize, bodyKey, versions, Optional.empty());
    }

    /** The row for {@code failure} of {@code step}, whose input was {@code e}, with the failure's text and phrase; it keeps {@code partitionKey}. */
    public static Parked of(Envelope e, StepConfig step, Throwable failure, Instant at, Map<String, String> versions, Optional<String> partitionKey) {
        return new Parked(e.id(), e.flow(), step.index(), step.path(), failure.toString(), at, e.headers(), e.props(), e.keys(),
                e.body().hash(), e.body().size(), e.body().key(), versions, partitionKey, Phrases.recorded(failure));
    }
}
