package dev.rail8.core.record;

import dev.rail8.api.BlobKey;
import dev.rail8.api.Envelope;
import dev.rail8.api.Hash;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.api.Props;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * What a step left behind: the envelope as the step handed it on — or as the step was given it
 * when it failed — with the step's number and path, outcome, timing and the body by reference. Never the bytes.
 *
 * <p>A row is keyed by (message, step, attempt): each attempt of a rerun under the same id keeps its own rows.
 *
 * @param messageId the message
 * @param flow the flow
 * @param step the step's number (ingress is 0)
 * @param attempt the run of the message this row belongs to, at least 1: a first run's is 1, a rerun's its {@link Envelope#ATTEMPT};
 *                a stored row's is its column's, whatever its props say
 * @param stepPath the step's path: the ids from the outermost call of a local process to the step, joined by {@code /}; empty
 *                 for the arrival (step 0). A row recorded before steps had ids holds the step's name of that time
 * @param outcome how the step ended
 * @param error the failure, present iff {@link Outcome#FAILED}
 * @param startedAt when the step started, on the runtime's clock
 * @param wallNanos the step's wall time, never negative
 * @param cpuNanos the step's CPU time, or {@link #CPU_UNKNOWN}
 * @param headers the envelope's headers
 * @param props the envelope's props
 * @param keys the envelope's business keys (what {@code findByKey} searches)
 * @param bodyHash the body's content hash (dedup, identity)
 * @param bodySize the body's size in bytes
 * @param bodyKey where the body lives; empty when the flow records metadata only
 * @param versions the configuration versions the message ran with ({@code flow} = {@code id@version}, later partner directory and routing table)
 * @param log the lines the step's code logged while the step ran; {@link StepLog#EMPTY} for ingress
 * @param phrase the phrase the failure was recorded with ({@link Phrases#recorded}); empty when it has none, and for every
 *               row that did not fail
 * @since 0.1
 */
public record Snapshot(String messageId, String flow, int step, int attempt, String stepPath, Outcome outcome, Optional<String> error, Instant startedAt,
                       long wallNanos, long cpuNanos, Headers headers, Props props, Keys keys, Hash bodyHash, long bodySize,
                       Optional<BlobKey> bodyKey, Map<String, String> versions, StepLog log, Map<String, Object> phrase, Optional<String> visitId) {

    /** How a step ended. @since 0.1 */
    public enum Outcome { OK, FILTERED, FAILED }

    /** {@link #cpuNanos()} when the platform cannot measure the current thread's CPU time. */
    public static final long CPU_UNKNOWN = -1L;

    public Snapshot {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(stepPath, "stepPath");
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(error, "error");
        Objects.requireNonNull(startedAt, "startedAt");
        Objects.requireNonNull(headers, "headers");
        Objects.requireNonNull(props, "props");
        Objects.requireNonNull(keys, "keys");
        Objects.requireNonNull(bodyHash, "bodyHash");
        Objects.requireNonNull(bodyKey, "bodyKey");
        Objects.requireNonNull(log, "log");
        Objects.requireNonNull(phrase, "phrase");
        Objects.requireNonNull(visitId, "visitId");
        if (step < 0) throw new IllegalArgumentException("step < 0");
        if (wallNanos < 0) throw new IllegalArgumentException("wallNanos < 0");
        if (cpuNanos < CPU_UNKNOWN) throw new IllegalArgumentException("cpuNanos must be a reading or CPU_UNKNOWN, was " + cpuNanos);
        if (bodySize < 0) throw new IllegalArgumentException("bodySize < 0");
        if ((outcome == Outcome.FAILED) != error.isPresent()) throw new IllegalArgumentException("a FAILED snapshot names its error and no other does");
        if (outcome != Outcome.FAILED && !phrase.isEmpty()) throw new IllegalArgumentException("only a FAILED snapshot has a phrase");
        if (attempt < 1) throw new IllegalArgumentException("attempt must be at least 1, was " + attempt);
        versions = Map.copyOf(versions);
        phrase = Phrases.frozen(phrase);
    }

    /** A row without an originating visit, including rows written by an earlier release. */
    public Snapshot(String messageId, String flow, int step, int attempt, String stepPath, Outcome outcome, Optional<String> error, Instant startedAt,
                    long wallNanos, long cpuNanos, Headers headers, Props props, Keys keys, Hash bodyHash, long bodySize,
                    Optional<BlobKey> bodyKey, Map<String, String> versions, StepLog log, Map<String, Object> phrase) {
        this(messageId, flow, step, attempt, stepPath, outcome, error, startedAt, wallNanos, cpuNanos, headers, props, keys, bodyHash,
                bodySize, bodyKey, versions, log, phrase, Optional.empty());
    }

    public Snapshot withVisitId(Optional<String> token) {
        if (token.equals(visitId)) return this;
        return new Snapshot(messageId, flow, step, attempt, stepPath, outcome, error, startedAt, wallNanos, cpuNanos, headers, props,
                keys, bodyHash, bodySize, bodyKey, versions, log, phrase, token);
    }

    /** A snapshot without a phrase. @since 0.1 */
    public Snapshot(String messageId, String flow, int step, int attempt, String stepPath, Outcome outcome, Optional<String> error, Instant startedAt,
                    long wallNanos, long cpuNanos, Headers headers, Props props, Keys keys, Hash bodyHash, long bodySize,
                    Optional<BlobKey> bodyKey, Map<String, String> versions, StepLog log) {
        this(messageId, flow, step, attempt, stepPath, outcome, error, startedAt, wallNanos, cpuNanos, headers, props, keys, bodyHash, bodySize,
                bodyKey, versions, log, Map.of());
    }

    /** A snapshot with no lines logged: {@link StepLog#EMPTY}. @since 0.1 */
    public Snapshot(String messageId, String flow, int step, int attempt, String stepPath, Outcome outcome, Optional<String> error, Instant startedAt,
                    long wallNanos, long cpuNanos, Headers headers, Props props, Keys keys, Hash bodyHash, long bodySize,
                    Optional<BlobKey> bodyKey, Map<String, String> versions) {
        this(messageId, flow, step, attempt, stepPath, outcome, error, startedAt, wallNanos, cpuNanos, headers, props, keys, bodyHash, bodySize,
                bodyKey, versions, StepLog.EMPTY);
    }

    /**
     * A snapshot whose attempt is its props' {@link Envelope#ATTEMPT}: 1 when absent (a first run carries none, a rerun carries 2
     * or more); one that is not an int of at least 1 is an IllegalArgumentException. It has no lines logged: {@link StepLog#EMPTY}.
     *
     * @since 0.1
     */
    public Snapshot(String messageId, String flow, int step, String stepPath, Outcome outcome, Optional<String> error, Instant startedAt,
                    long wallNanos, long cpuNanos, Headers headers, Props props, Keys keys, Hash bodyHash, long bodySize,
                    Optional<BlobKey> bodyKey, Map<String, String> versions) {
        this(messageId, flow, step, attemptOf(props), stepPath, outcome, error, startedAt, wallNanos, cpuNanos, headers, props, keys, bodyHash, bodySize,
                bodyKey, versions, StepLog.EMPTY);
    }

    /** {@code props}' attempt; one that is not an int of at least 1 is an IllegalArgumentException. */
    static int attemptOf(Props props) {
        Object attempt = Objects.requireNonNull(props, "props").asMap().get(Envelope.ATTEMPT.name());
        if (attempt == null) return 1;
        if (!(attempt instanceof Integer k) || k < 1) throw new IllegalArgumentException("attempt must be an int of at least 1, was " + attempt);
        return k;
    }
}
