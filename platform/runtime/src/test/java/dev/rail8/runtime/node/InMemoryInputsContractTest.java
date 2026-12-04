package dev.rail8.runtime.node;

import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.InMemoryMembership;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Membership;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Core's {@code InMemoryInputs}, beside its {@code InMemoryMembership} on a clock the test sets, forward or back, passes the
 * {@link InputsContract}.
 */
class InMemoryInputsContractTest extends InputsContract {

    /** A clock the test moves either way, as a wall clock may step. */
    static final class Stepped extends Clock {
        volatile Instant now = Instant.parse("2026-12-04T08:00:00Z");

        @Override public Instant instant() { return now; }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
    }

    final Stepped clock = new Stepped();
    final InMemoryMembership members = new InMemoryMembership(clock);

    @Override Inputs inputs() { return members.inputs(); }

    @Override Membership membership() { return members; }

    @Override void put(String place, String flow, String revision, Mode mode) { members.inputs().put(place, flow, revision, mode); }

    @Override void deploy(String pkg, Inputs.Placed... inputs) { members.inputs().deploy(pkg + "/", List.of(inputs)); }

    @Override void runNow(String place) { members.inputs().runNow(place); }

    @Override void pause(String place) { members.inputs().pause(place); }

    @Override void gone(String place) { members.inputs().gone(place); }

    @Override boolean delete(String place) { return members.inputs().delete(place); }

    @Override void time(Duration by) { clock.now = clock.now.plus(by); }
}
