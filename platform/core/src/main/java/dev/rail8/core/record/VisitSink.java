package dev.rail8.core.record;

import dev.rail8.api.Body;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/** Non-blocking diagnostic offers. The sink owns staging and may shed work before it affects delivery. */
public interface VisitSink {
    enum Level { ERROR, DEBUG, TRACE }

    record Start(String id, String message, String flow, Map<String, String> versions, int attempt, Level level, Instant at) {}
    record Terminal(String execution, Instant at, String outcome, Optional<String> cause) {}
    record Arrival(String id, String message, String flow, Map<String, String> versions, Instant at, Optional<Side> input) {}
    record Visit(String id, String execution, String flow, long ordinal, String message, int step, String path, String type, Instant at,
                 long durationNanos, String outcome, Optional<String> forwardedMessage, boolean discarded, Optional<String> cause, StepLog log,
                 Optional<Side> input, Optional<Side> output) {}

    /** A body is eligible for capture only when the sink can establish immutable consumer provenance. */
    record Side(String role, String message, Map<String, Object> headers, Map<String, Object> properties,
                String mediaType, long size, boolean incomplete, String availability, Optional<Body> body) {}

    Level level(String flow, Instant at);
    void start(Start value);
    void visit(Visit value);
    void terminal(Terminal value);
    void arrival(Arrival value);
}
