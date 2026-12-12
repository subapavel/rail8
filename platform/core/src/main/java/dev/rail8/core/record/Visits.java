package dev.rail8.core.record;

import dev.rail8.api.Envelope;
import dev.rail8.api.IdGenerator;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.VisitLog;
import dev.rail8.core.flow.Intake;

import java.lang.ref.WeakReference;
import java.text.MessageFormat;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** Observations of compiled stages at their physical invocation and continuation boundaries. */
public final class Visits {
    private record Run(VisitSink.Start start, AtomicLong next) {}
    private record Observation(String id, int step, Snapshot.Outcome outcome, WeakReference<Envelope> envelope) {
        Observation(String id, int step, Snapshot.Outcome outcome, Envelope envelope) {
            this(id, step, outcome, new WeakReference<>(envelope));
        }
    }
    private static final ScopedValue<Run> RUN = ScopedValue.newInstance();
    private static final ScopedValue<Integer> WORKER_ATTEMPT = ScopedValue.newInstance();
    private static final ScopedValue<AtomicReference<Observation>> LINK = ScopedValue.newInstance();

    private final VisitSink sink;
    private final Clock clock;
    private final IdGenerator ids;
    private final Map<String, String> versions;
    private final long bodyLimit;
    private final Supplier<UnaryOperator<String>> scrubber;

    public Visits(VisitSink sink, Clock clock, IdGenerator ids, Map<String, String> versions, long bodyLimit,
                  Supplier<UnaryOperator<String>> scrubber) {
        this.sink = sink;
        this.clock = clock;
        this.ids = ids;
        this.versions = Map.copyOf(versions);
        this.bodyLimit = bodyLimit;
        this.scrubber = scrubber;
        LineCapture.install();
    }

    /** Binds a new physical execution, even when a caller is running another flow on the same thread. */
    public Pipeline execution(Pipeline pipeline, RecordingPolicy policy, boolean original) {
        return e -> {
            Instant at = clock.instant();
            int attempt = original ? 1 : WORKER_ATTEMPT.orElse(1);
            var start = new VisitSink.Start(ids.next(), e.id(), e.flow(), versions, attempt, level(e.flow(), at), at);
            var run = new Run(start, new AtomicLong());
            return ScopedValue.where(RUN, run).where(LINK, new AtomicReference<Observation>()).call(() -> {
                offer(() -> sink.start(start));
                String ingress = ids.next();
                boolean selected = policy.records(0, false, Snapshot.Outcome.OK);
                var input = selected ? side(e, "input", policy) : Optional.<VisitSink.Side>empty();
                if (original) LINK.get().set(new Observation(ingress, 0, Snapshot.Outcome.OK, e));
                offer(() -> sink.visit(new VisitSink.Visit(ingress, start.id(), start.flow(), run.next.incrementAndGet(), e.id(), 0, "",
                        original ? "ingress" : "reconstructed-input", at, 0, "ingress", Optional.empty(), false, Optional.empty(), StepLog.EMPTY,
                        input, Optional.empty())));
                Envelope result;
                try {
                    result = pipeline.apply(e);
                } catch (Throwable failure) {
                    offer(() -> sink.terminal(new VisitSink.Terminal(start.id(), clock.instant(), "threw", cause(failure))));
                    throw failure;
                }
                offer(() -> sink.terminal(new VisitSink.Terminal(start.id(), clock.instant(), "returned", Optional.empty())));
                return result;
            });
        };
    }

    /** Binds the claim that started this physical worker, independently of later lease adoption or incoming props. */
    public static <T> T workerAttempt(int claim, Supplier<T> work) {
        return ScopedValue.where(WORKER_ATTEMPT, claim).call(work::get);
    }

    /** Freezes arrival under the admitting deployment, and publishes only after its durable save succeeds. */
    public Intake intake(Intake persistent, RecordingPolicy policy) {
        return (arrived, snapshot, flow, key, keep, abandoned, holds) -> {
            String id = ids.next();
            var side = policy.records(0, false, Snapshot.Outcome.OK) ? side(arrived, "input", policy) : Optional.<VisitSink.Side>empty();
            var arrival = new VisitSink.Arrival(id, arrived.id(), flow, versions, snapshot.startedAt(), side);
            return persistent.save(arrived, snapshot.withVisitId(Optional.of(id)), flow, key, keep, abandoned, holds)
                    .onSuccess(accepted -> offer(() -> sink.arrival(arrival)));
        };
    }

    private VisitSink.Level level(String flow, Instant at) {
        try {
            VisitSink.Level configured = sink.level(flow, at);
            return configured == null ? VisitSink.Level.ERROR : configured;
        } catch (Throwable unavailable) {
            return VisitSink.Level.ERROR;
        }
    }

    /** A distinct correlation slot for this step's legacy recorder and its raw tries. */
    public static Stage linked(Stage stage) {
        return (e, rest) -> ScopedValue.where(LINK, new AtomicReference<Observation>()).call(() -> stage.apply(e, rest));
    }

    static Optional<String> token(Envelope envelope, int step, Snapshot.Outcome outcome) {
        if (!LINK.isBound()) return Optional.empty();
        Observation observed = LINK.get().get();
        return observed != null && observed.step == step && observed.outcome == outcome && observed.envelope.get() == envelope
                ? Optional.of(observed.id) : Optional.empty();
    }

    /** Carries an execution and its open visit to an owned worker thread. */
    public static <T> Callable<T> carry(Callable<T> work) {
        if (!RUN.isBound()) return work;
        var captured = ScopedValue.where(RUN, RUN.get()).where(LINK, LINK.get());
        var logger = VisitLog.current();
        return () -> captured.call(() -> VisitLog.call(logger, work));
    }

    private Optional<VisitSink.Side> side(Envelope envelope, String role, RecordingPolicy policy) {
        try {
            return Optional.of(FrozenSide.of(envelope, role, policy, bodyLimit));
        } catch (Throwable unencodable) {
            return Optional.of(new VisitSink.Side(role, envelope.id(), Map.of(), Map.of(), "application/octet-stream", envelope.body().size(),
                    true, "failed-capture", Optional.empty()));
        }
    }

    private Optional<String> cause(Throwable failure) {
        if (failure == null) return Optional.empty();
        try {
            String shown = LineBuffer.clean(scrubber.get().apply(failure.toString()));
            return Optional.of(LineBuffer.clean(shown.substring(0, Math.min(1024, shown.length()))));
        } catch (Throwable unreadable) {
            return Optional.of(failure.getClass().getName());
        }
    }

    private static void offer(Runnable action) {
        try {
            action.run();
        } catch (Throwable unavailable) {
            // Optional diagnostics have no authority over the pipeline result.
        }
    }

    public Site site(StepConfig step, boolean last, boolean decision, RecordingPolicy policy, Supplier<String> forwardedPath) {
        return new Site(step, last, decision, policy, forwardedPath);
    }

    public final class Site {
        private final StepConfig step;
        private final boolean last;
        private final boolean decision;
        private final RecordingPolicy policy;
        private final Supplier<String> forwardedPath;

        private Site(StepConfig step, boolean last, boolean decision, RecordingPolicy policy, Supplier<String> forwardedPath) {
            this.step = step;
            this.last = last;
            this.decision = decision;
            this.policy = policy;
            this.forwardedPath = forwardedPath;
        }

        public Attempt enter(Envelope input) {
            return new Attempt(this, input, RUN.get());
        }

        public Stage wrap(Stage stage) {
            return (input, rest) -> {
                Attempt attempt = enter(input);
                return attempt.during(() -> {
                    try {
                        Envelope result = stage.apply(input, out -> attempt.handoff(out, rest));
                        attempt.returned(result);
                        return result;
                    } catch (Throwable failure) {
                        attempt.failed(failure, false);
                        throw failure;
                    }
                });
            };
        }
    }

    /** One raw invocation; the first real handoff, return or failure wins. */
    public final class Attempt implements System.Logger {
        private final Site site;
        private final Run run;
        private final String id;
        private final String message;
        private final AtomicReference<Observation> link;
        private final long ordinal;
        private final Instant at;
        private final LineBuffer lines = new LineBuffer(clock);
        private Envelope received;
        private Optional<VisitSink.Side> input;
        private boolean sealed;

        private Attempt(Site site, Envelope e, Run run) {
            this.site = site;
            this.run = run;
            this.id = ids.next();
            this.ordinal = run.next.incrementAndGet();
            this.at = clock.instant();
            this.message = e.id();
            this.received = e;
            this.link = LINK.get();
            input = site.policy.level() == RecordingPolicy.Level.OFF ? Optional.empty() : side(e, "input", site.policy);
        }

        public Envelope during(Supplier<Envelope> action) {
            if (bound()) return VisitLog.during(this, action);
            return ScopedValue.where(RUN, run).where(LINK, link).call(() -> VisitLog.during(this, action));
        }

        private boolean bound() {
            return RUN.isBound() && RUN.get() == run && LINK.isBound() && LINK.get() == link;
        }

        private Envelope handoff(Envelope out, Pipeline rest) {
            if (!bound()) return during(() -> handoff(out, rest));
            forwarded(out);
            return rest.apply(out);
        }

        public void forwarded(Envelope out) { finish("forwarded", Snapshot.Outcome.OK, out, null, false); }
        public void returned(Envelope out) { finish("returned", Snapshot.Outcome.FILTERED, out, null, false); }
        public void failed(Throwable failure, boolean discarded) { finish("failed", Snapshot.Outcome.FAILED, null, failure, discarded); }

        private synchronized void finish(String observed, Snapshot.Outcome classification, Envelope out, Throwable failure, boolean discarded) {
            if (sealed) return;
            sealed = true;
            Instant end = clock.instant();
            link.set(new Observation(id, site.step.index(), classification, out == null ? received : out));
            received = null;
            offer(() -> {
                boolean selected = site.decision ? site.policy.recordsDecision(classification)
                        : site.policy.records(site.step.index(), site.last, classification);
                boolean keepInput = selected && (classification == Snapshot.Outcome.FAILED || run.start.level() == VisitSink.Level.TRACE);
                var output = selected && out != null ? side(out, classification == Snapshot.Outcome.OK ? "first-forwarded" : "returned-result", site.policy)
                        : Optional.<VisitSink.Side>empty();
                String path = classification == Snapshot.Outcome.OK ? site.forwardedPath.get() : site.step.path();
                var visit = new VisitSink.Visit(id, run.start.id(), run.start.flow(), ordinal, message, site.step.index(), path, site.step.type(), at,
                        Math.max(0, Duration.between(at, end).toNanos()), observed,
                        classification == Snapshot.Outcome.OK ? Optional.of(out.id()) : Optional.empty(), discarded, cause(failure), lines.kept(scrubber),
                        keepInput ? input : Optional.empty(), output);
                sink.visit(visit);
            });
            input = Optional.empty();
        }

        @Override public String getName() { return site.step.path(); }

        @Override public synchronized boolean isLoggable(Level level) {
            return !sealed && level != Level.OFF && level.getSeverity() >= switch (run.start.level()) {
                case ERROR -> Level.ERROR.getSeverity();
                case DEBUG -> Level.DEBUG.getSeverity();
                case TRACE -> Level.TRACE.getSeverity();
            };
        }

        @Override public void log(Level level, ResourceBundle bundle, String text, Throwable failure) {
            if (isLoggable(level)) offer(() -> lines.offer(level, getName(), text, failure == null ? null : failure.toString()));
        }

        @Override public void log(Level level, ResourceBundle bundle, String format, Object... args) {
            if (isLoggable(level)) offer(() -> lines.offer(level, getName(),
                    args == null || args.length == 0 ? format : MessageFormat.format(format, args), null));
        }
    }

    static void logged(System.Logger.Level level, String logger, String text, String thrown) {
        if (VisitLog.current() instanceof Attempt visit && visit.isLoggable(level)) visit.lines.offer(level, logger, text, thrown);
    }

    static boolean active() { return VisitLog.current() instanceof Attempt; }

    /** Called after numbering a successful try's output, just as its real continuation is entered. */
    public static void forwardBuffered(Envelope out) { ((Attempt) VisitLog.current()).forwarded(out); }
}
