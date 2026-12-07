package dev.rail8.runtime.deploy;

import dev.rail8.api.Ack;
import dev.rail8.api.Entry;
import dev.rail8.api.Envelope;
import dev.rail8.api.Refused;
import dev.rail8.core.node.Fence;
import io.vertx.core.Future;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * The gates of the flows one install brings, by the flow's qualified id: each shut until the install opens it once its record
 * is known to be written (or, for an install that writes none, once every flow started), never shut again. A shut flow takes
 * no message — its entry refuses {@code busy} before any byte of a body is read — and its worker claims nothing, takes no
 * hand-off and sends nothing, its fence closed.
 */
final class Opening {

    /** What a shut entry answers: no room at the moment, try again in a second. */
    private static final Duration RETRY = Duration.ofSeconds(1);

    private final ConcurrentHashMap<String, Gate> gates = new ConcurrentHashMap<>();

    /** One flow's gate: shut until {@link #open}, then open for good. An entry and a fence hold it and read its one field. */
    private static final class Gate {
        volatile boolean open;
    }

    /** Every gate shut. */
    Opening() {
    }

    /**
     * The entry of {@code flow}. Shut: {@code enter} fails with {@code new Refused(Reason.BUSY, Optional.of(Duration.ofSeconds(1)))}
     * before any byte of a body is read. Open: as {@code Entries.admitting(flow, delivery)}. Read at each enter.
     */
    Entry entry(String flow, Function<Envelope, Future<Ack>> delivery) {
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(delivery, "delivery");
        Gate gate = gate(flow);
        return Entry.of(presented -> gate.open
                ? Future.succeededFuture(Entries.once(flow, delivery))
                : Future.failedFuture(new Refused(Refused.Reason.BUSY, Optional.of(RETRY))));
    }

    /**
     * The fence of {@code flow}'s worker: closed while shut, then exactly {@code node}, read live. When {@code node} is a
     * {@link Fence}, so is the result, with {@code openNanos()} 0 while shut, so ordinary and named sends keep their time bound.
     */
    BooleanSupplier fence(String flow, BooleanSupplier node) {
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(node, "node");
        Gate gate = gate(flow);
        if (node instanceof Fence timed) return (Fence) () -> gate.open ? timed.openNanos() : 0L;
        return () -> gate.open && node.getAsBoolean();
    }

    /** Whether {@code flow} is open; a consumer whose intake waits for the opening reads it. */
    boolean isOpen(String flow) {
        return gate(flow).open;
    }

    /** Opens {@code flow}: once, never throws. */
    void open(String flow) {
        gate(flow).open = true;
    }

    private Gate gate(String flow) {
        return gates.computeIfAbsent(flow, f -> new Gate());
    }
}
