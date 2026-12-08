package dev.rail8.sim;

import dev.rail8.core.flow.Intake;
import dev.rail8.core.record.Snapshot;

/**
 * Broken variant: the at-least-once intake records the arrival, step 0, under the path of the flow's first step instead of
 * the arrival's empty one. The worker finds the arrival by its number, so every message runs and answers as the correct
 * world's; only the timeline is wrong. Built over the public {@link Intake} and {@link Snapshot} only.
 */
final class MispathedIngress implements World {

    static final String NAME = "mispathed-ingress";

    /** The path of the at-least-once flow's first step, its key step. */
    static final String FIRST_STEP = "a00003";

    @Override public String name() { return NAME; }

    @Override public Intake intake(Intake sim) {
        return (arrived, s, flow, partitionKey, keepInput, abandoned, holds) -> sim.save(arrived,
                new Snapshot(s.messageId(), s.flow(), s.step(), FIRST_STEP, s.outcome(), s.error(), s.startedAt(), s.wallNanos(), s.cpuNanos(),
                        s.headers(), s.props(), s.keys(), s.bodyHash(), s.bodySize(), s.bodyKey(), s.versions()),
                flow, partitionKey, keepInput, abandoned, holds);
    }
}
