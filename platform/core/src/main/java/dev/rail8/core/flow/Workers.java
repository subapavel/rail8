package dev.rail8.core.flow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The node's started {@link FlowWorker}s by flow: one registry per node, handed to the builder that builds
 * them ({@link FlowBuilder#workers}) and to the node's {@link Intake}. A worker registers at its {@link FlowWorker#start()} and
 * leaves at its {@link FlowWorker#stop()}; the started workers of one flow are kept in start order, as two run side by side
 * while a redeployed flow replaces the one before it on the node. The flow's place — where a hand-off goes — belongs to the
 * latest started worker whose fence is open, never to an earlier one because the latest is full; when that one stops, the
 * place goes back to the earlier one still started. The intake asks {@link #reserve} for a slot of the worker holding the place
 * before its insert, so the item it saves is written leased to the node and run by that slot after the commit, with no claim;
 * an item saved without a slot is a plain row, and {@link #wake} tells every started worker of the flow after the commit that
 * rows wait for a claim.
 *
 * @since 0.1
 */
public final class Workers {

    /** By flow, its started workers in start order; each list is replaced, never changed. */
    private final Map<String, List<FlowWorker>> started = new ConcurrentHashMap<>();

    /** A registry with no worker in it. */
    public Workers() {
    }

    /**
     * A slot of the worker holding {@code flow}'s place, reserved until it is run or cancelled: empty when no started worker of
     * {@code flow} here has its fence open, or the one holding the place is stopped, has no room left ({@code max − running −
     * reserved}, less what a claim in flight asked for) or knows of rows waiting for a claim (a new arrival never overtakes a
     * spilled row). The fences open and close outside this call: a reserve that overlaps the opening of a later worker's fence
     * may still take a slot of the earlier worker it found open, one per reserve in flight at that moment. Such a slot is within
     * that worker's room, which it checks under its own lock, and runs as any other: the item is written leased to the node and
     * run by it, so nothing is lost.
     */
    public Optional<FlowWorker.Slot> reserve(String flow) {
        List<FlowWorker> workers = started.getOrDefault(Objects.requireNonNull(flow, "flow"), List.of());
        for (int i = workers.size() - 1; i >= 0; i--) {
            FlowWorker worker = workers.get(i);
            if (worker.fenceOpen()) return worker.reserve();
        }
        return Optional.empty();
    }

    /**
     * Tells every started worker of {@code flow} that rows of it wait for a claim: each claims now when it has room, else at the
     * end of a run (an enqueue without a hand-off: a spilled save, a released hold); one whose fence is closed claims nothing.
     */
    public void wake(String flow) {
        for (FlowWorker worker : started.getOrDefault(Objects.requireNonNull(flow, "flow"), List.of())) worker.wake("on a wake of flow " + flow);
    }

    /** {@link #wake} for every flow with a started worker here. */
    public void wakeAll() {
        for (List<FlowWorker> workers : started.values()) {
            for (FlowWorker worker : workers) worker.wake("on a wake of every flow");
        }
    }

    /** {@code worker} runs {@code flow} here from now on, after every worker of it started before; once. */
    void register(String flow, FlowWorker worker) {
        started.compute(flow, (f, workers) -> {
            List<FlowWorker> now = workers == null ? new ArrayList<>() : new ArrayList<>(workers);
            if (!now.contains(worker)) now.add(worker);
            return List.copyOf(now);
        });
    }

    /** {@code worker} stopped: it leaves {@code flow}'s workers, and the place goes back to the latest open one left. */
    void deregister(String flow, FlowWorker worker) {
        started.computeIfPresent(flow, (f, workers) -> {
            List<FlowWorker> now = new ArrayList<>(workers);
            now.remove(worker);
            return now.isEmpty() ? null : List.copyOf(now);
        });
    }
}
