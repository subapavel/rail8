package dev.rail8.core.record;

import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Wraps a step's stage so it leaves a {@link Snapshot}. The step's own time is measured from its start to the moment it
 * hands an envelope on — for a stage that hands on several, to the first — and the snapshot shows that envelope. A stage
 * that hands nothing on ended the message ({@link Snapshot.Outcome#FILTERED}); one that throws is recorded
 * {@link Snapshot.Outcome#FAILED} with the envelope it was given and the failure's text and phrase ({@link Phrases#recorded}),
 * and the failure is rethrown.
 *
 * <p>Each snapshot, with the body it shows, goes to the run's {@link Trail} when one is bound: persisted and written at the
 * run's end, or earlier when more than {@value Trail#FLUSH_AT} are buffered — the step whose snapshot crosses that line
 * waits for that flush. Without a trail, the snapshot's kept body is persisted in its own store and the row written after
 * that, keeping the key only if the persist succeeded; this is not awaited, so no step waits for a persist or a commit.
 *
 * <p>A snapshot of a step keeps, as its {@link StepLog}, the lines logged on the message's thread from the step's start until
 * the snapshot is taken, timed on the recorder's clock: what the stage logs after it handed its first envelope on, and
 * what the rest of the pipeline logs, is not in it. The tries of a retried step share it. Before a line is kept, each logger,
 * text and failure goes through the scrubber the recorder was given, asked for once per snapshot that keeps a line. A
 * recorder puts {@link LineCapture} on the root logger of {@code java.util.logging}.
 *
 * @since 0.1
 */
public final class Recorder {

    private static final System.Logger LOG = System.getLogger(Recorder.class.getName());

    /** The path of step 0, the arrival, which has no id: {@code start(policy, INGRESS)} records what arrived. */
    public static final String INGRESS = "";

    private final MessageStore store;
    private final Clock clock;
    private final Meter meter;
    private final Map<String, String> versions;
    private final Supplier<UnaryOperator<String>> scrubber;

    /** A recorder that keeps each line as it was logged. */
    public Recorder(MessageStore store, Clock clock, Meter meter, Map<String, String> versions) {
        this(store, clock, meter, versions, UnaryOperator::identity);
    }

    /** A recorder that keeps each line with each string of it passed through the operator {@code scrubber} gives. */
    public Recorder(MessageStore store, Clock clock, Meter meter, Map<String, String> versions, Supplier<UnaryOperator<String>> scrubber) {
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.meter = Objects.requireNonNull(meter, "meter");
        this.versions = Map.copyOf(versions);
        this.scrubber = Objects.requireNonNull(scrubber, "scrubber");
        LineCapture.install();
    }

    /** The stage that records the envelope a pipeline starts with (at its own step, under {@code path}) and hands it on unchanged; a start is an end of the timeline like ingress. */
    public Stage start(RecordingPolicy policy, String path) {
        Objects.requireNonNull(path, "path");
        return (e, rest) -> {
            if (policy.records(0, false, Snapshot.Outcome.OK)) keep(startSnapshot(e, path, policy), e.body());
            return rest.apply(e);
        };
    }

    /**
     * The snapshot {@link #start} records for {@code e}: at the envelope's own step, under {@code path}, now, the body's key kept
     * as {@code policy} says. An at-least-once delivery saves the same row and waits for it before it acknowledges the
     * message, with the payload kept whatever the flow's recording level. It times nothing: wall 0 and CPU
     * {@link Snapshot#CPU_UNKNOWN}, so it never shows a measured-looking 0.
     */
    public Snapshot startSnapshot(Envelope e, String path, RecordingPolicy policy) {
        Objects.requireNonNull(path, "path");
        return snapshot(e, e.step(), path, Snapshot.Outcome.OK, null, Map.of(), clock.instant(), 0, Snapshot.CPU_UNKNOWN, policy, StepLog.EMPTY, versions);
    }

    /** {@code stage} (already numbered) recorded under {@code policy}; {@code last} marks the flow's final step. */
    public Stage wrap(Stage stage, StepConfig step, boolean last, RecordingPolicy policy) {
        return wrap(stage, step, last, policy, Map.of());
    }

    /**
     * {@code stage} recorded as {@link #wrap(Stage, StepConfig, boolean, RecordingPolicy)} does, each of its rows naming
     * {@code stepVersions} beside the recorder's versions: what this step ran with, such as the key of the connection a send
     * step sends through. A name the recorder's versions hold keeps the recorder's value.
     */
    public Stage wrap(Stage stage, StepConfig step, boolean last, RecordingPolicy policy, Map<String, String> stepVersions) {
        Objects.requireNonNull(step, "step");
        String path = step.path();
        return wrap(stage, step, last, policy, stepVersions, () -> path, false);
    }

    /**
     * {@code stage}, the decision of a router with branches, recorded as {@link #wrap(Stage, StepConfig, boolean, RecordingPolicy, Map)}
     * records a step but by the rule of a decision ({@link RecordingPolicy#recordsDecision}), its {@code ok} row under the path
     * {@code okPath} gives when the stage hands on: the path of the way it took. Its {@code failed} row stays under the step's own path.
     */
    public Stage wrap(Stage stage, StepConfig step, RecordingPolicy policy, Map<String, String> stepVersions, Supplier<String> okPath) {
        return wrap(stage, step, false, policy, stepVersions, okPath, true);
    }

    private Stage wrap(Stage stage, StepConfig step, boolean last, RecordingPolicy policy, Map<String, String> stepVersions, Supplier<String> okPath, boolean decision) {
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(okPath, "okPath");
        Map<String, String> named = new HashMap<>(stepVersions);
        named.putAll(versions);
        Map<String, String> rowVersions = Map.copyOf(named);
        Objects.requireNonNull(step, "step");
        Objects.requireNonNull(policy, "policy");
        if (policy.level() == RecordingPolicy.Level.OFF) return stage;
        String path = step.path();
        String shown = step.toString();
        return (e, rest) -> {
            Instant started = clock.instant();
            long cpu0 = meter.cpuNanos();
            LineBuffer lines = new LineBuffer(clock);
            boolean[] handedOn = {false};
            Envelope result;
            try {
                result = lines.during(() -> stage.apply(e, out -> {
                    if (!handedOn[0]) {
                        handedOn[0] = true;
                        if (records(policy, decision, step.index(), last, Snapshot.Outcome.OK)) record(out, step, okPath.get(), Snapshot.Outcome.OK, null, Map.of(), started, cpu0, policy, lines.kept(scrubber), rowVersions);
                        else lines.seal();
                    }
                    return rest.apply(out);
                }));
            } catch (Throwable failure) {   // checked ones too (an interrupted await throws InterruptedException undeclared) and Errors: recorded, then rethrown unchanged
                if (!handedOn[0] && records(policy, decision, step.index(), last, Snapshot.Outcome.FAILED)) {
                    try {
                        record(e, step, path, Snapshot.Outcome.FAILED, failure.toString(), Phrases.recorded(failure), started, cpu0, policy, lines.kept(scrubber), rowVersions);
                    } catch (Throwable recordingFailure) {   // the step's failure is what leaves, whatever recording did; a throwable cannot suppress itself
                        if (recordingFailure != failure) failure.addSuppressed(recordingFailure);
                        // The recording failure is deliberately NOT passed to the logger: a handler would have to format it (toString, stack), and
                        // formatting is what threw in the first place; nothing in this catch may be able to replace the original. The cost: this
                        // WARNING carries neither its message nor its stack, only its class, the message id and the step. A log handler that
                        // throws is not guarded here: the node's logging setup contains that for every logger.
                        LOG.log(System.Logger.Level.WARNING, "Recorder: the FAILED row of message " + e.id() + " at " + shown
                                + " was not recorded (" + recordingFailure.getClass().getName() + "); the step's own failure goes on unchanged");
                    }
                }
                throw failure;
            }
            if (!handedOn[0] && records(policy, decision, step.index(), last, Snapshot.Outcome.FILTERED)) {
                record(result, step, path, Snapshot.Outcome.FILTERED, null, Map.of(), started, cpu0, policy, lines.kept(scrubber), rowVersions);
            }
            return result;
        };
    }

    /** Whether a row of {@code outcome} is recorded: by the rule of a decision when {@code decision}, else by the step's. */
    private static boolean records(RecordingPolicy policy, boolean decision, int step, boolean last, Snapshot.Outcome outcome) {
        return decision ? policy.recordsDecision(outcome) : policy.records(step, last, outcome);
    }

    private void record(Envelope e, StepConfig step, String path, Snapshot.Outcome outcome, String error, Map<String, Object> phrase, Instant started, long cpu0,
                        RecordingPolicy policy, StepLog log, Map<String, String> rowVersions) {
        long wall = Math.max(0, Duration.between(started, clock.instant()).toNanos());
        long cpu1 = meter.cpuNanos();
        long cpu = cpu0 == Snapshot.CPU_UNKNOWN || cpu1 == Snapshot.CPU_UNKNOWN ? Snapshot.CPU_UNKNOWN : Math.max(0, cpu1 - cpu0);
        keep(snapshot(e, step.index(), path, outcome, error, phrase, started, wall, cpu, policy, log, rowVersions), e.body());
    }

    /** {@code s}, showing {@code body}, to the run's trail; without one, to a trail of its own, closed at once and not awaited. */
    private void keep(Snapshot s, Body body) {
        Optional<Trail> run = Trail.current();
        Trail trail = run.orElseGet(() -> new Trail(List.of()));
        trail.add(store, s, body);
        if (run.isEmpty()) trail.close();
    }

    private Snapshot snapshot(Envelope e, int step, String path, Snapshot.Outcome outcome, String error, Map<String, Object> phrase, Instant started, long wall,
                              long cpu, RecordingPolicy policy, StepLog log, Map<String, String> versions) {
        return new Snapshot(e.id(), e.flow(), step, Snapshot.attemptOf(e.props()), path, outcome, Optional.ofNullable(error), started, wall, cpu, e.headers(), e.props(), e.keys(),
                e.body().hash(), e.body().size(), policy.keepsBody() ? Optional.of(e.body().key()) : Optional.empty(), versions, log, phrase, Visits.token(e, step, outcome));
    }
}
