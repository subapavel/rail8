package dev.rail8.core.flow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The node's started {@link FlowWorker}s by flow: one registry per node, handed to the builder that builds
 * them ({@link FlowBuilder#workers}) and to the node's {@link Intake}. A worker registers at its {@link FlowWorker#start()} and
 * leaves at its {@link FlowWorker#stop()}. Two workers of one flow run side by side while a redeploy replaces one: the flow's
 * place (its hand-off) belongs to the latest started one whose fence is open, so a redeployed worker started shut leaves it with
 * the earlier one until its opening, and the earlier one's stop leaves it with the later one. The intake asks {@link #reserve}
 * for a slot of the flow's worker before its insert,
 * so the item it saves is written leased to the node and run by that slot after the commit, with no claim; an item saved
 * without a slot is a plain row, and {@link #wake} tells the worker after the commit that rows wait for a claim.
 *
 * <p>Besides the started worker, it keeps each flow's holders: every worker of the flow started here that may still hold items,
 * a stopped one until its last item settled. A worker's claim skips the items all of them hold ({@link #holders}).
 *
 * @since 0.1
 */
public final class Workers {

    private final Map<String, List<FlowWorker>> started = new ConcurrentHashMap<>();   // in start order; each list is never changed
    private final Map<String, Set<FlowWorker>> holders = new ConcurrentHashMap<>();
    private volatile boolean closing;

    /** A registry with no worker in it. */
    public Workers() {
    }

    /**
     * A slot of the worker that holds {@code flow}'s place — the latest started one whose fence is open — reserved until it is run
     * or cancelled: empty when no worker of {@code flow} is started here with its fence open, or the one that holds the place is
     * stopped, has no room left ({@code max − running − reserved}, less what a claim in flight asked for) or knows of rows waiting
     * for a claim (a new arrival never overtakes a spilled row). An earlier worker never takes a slot because the latest is full.
     */
    public Optional<FlowWorker.Slot> reserve(String flow) {
        List<FlowWorker> of = started.getOrDefault(Objects.requireNonNull(flow, "flow"), List.of());
        if (of.size() == 1) return of.getFirst().reserve();   // the one worker of the flow: its reserve reads its fence
        for (int i = of.size() - 1; i >= 0; i--) {
            FlowWorker worker = of.get(i);
            if (worker.fenceOpen()) return worker.reserve();
        }
        return Optional.empty();
    }

    /**
     * Tells every started worker of {@code flow} that rows of it wait for a claim: each claims now when it has room, else at the end
     * of a run (an enqueue without a hand-off: a spilled save, a released hold, the opening of a redeployed flow).
     */
    public void wake(String flow) {
        for (FlowWorker worker : started.getOrDefault(Objects.requireNonNull(flow, "flow"), List.of())) {
            worker.wake("on a wake of flow " + flow);
        }
    }

    /** {@link #wake} for every flow with a started worker here. */
    public void wakeAll() {
        for (List<FlowWorker> of : started.values()) {
            for (FlowWorker worker : of) worker.wake("on a wake of every flow");
        }
    }

    /**
     * The node closes past the drain of its flows: from now on its workers send no settle again. A settle whose try fails or is
     * withheld is given up at once, and a settle with a try armed to be sent again is given up with the cause of the try before it,
     * so no worker waits on the timer or the stores the node closes next. Each given-up settle takes the path of a failed one.
     */
    public void closing() {
        closing = true;
        for (Set<FlowWorker> of : holders.values()) {
            for (FlowWorker worker : of) worker.giveUpResends();
        }
    }

    /** Whether {@link #closing()} was called: a worker reads it before it arms a settle's next try. */
    boolean isClosing() {
        return closing;
    }

    /** The items the node's workers still hold, over every flow: {@link FlowWorker#unsettled()} of each holder, summed. */
    public int unsettled() {
        int items = 0;
        for (Set<FlowWorker> of : holders.values()) {
            for (FlowWorker worker : of) items += worker.unsettled();
        }
        return items;
    }

    /** {@code worker} runs {@code flow} here from now on, after every worker started for it before, and is one of its holders. */
    void register(String flow, FlowWorker worker) {
        holders.computeIfAbsent(flow, f -> ConcurrentHashMap.newKeySet()).add(worker);
        started.compute(flow, (f, of) -> {
            if (of != null && of.contains(worker)) return of;
            List<FlowWorker> next = new ArrayList<>(of == null ? List.of() : of);
            next.add(worker);
            return List.copyOf(next);
        });
    }

    /** The workers of {@code flow} here that may still hold items: the started one, and the stopped ones until they let go. */
    Set<FlowWorker> holders(String flow) {
        return holders.getOrDefault(flow, Set.of());
    }

    /** {@code worker} is stopped and holds nothing: it leaves {@code flow}'s holders. */
    void letGo(String flow, FlowWorker worker) {
        Set<FlowWorker> of = holders.get(flow);
        if (of != null) of.remove(worker);
    }

    /** {@code worker} stopped: it leaves {@code flow}'s started workers, and the place goes to the latest one left whose fence is open. */
    void deregister(String flow, FlowWorker worker) {
        started.computeIfPresent(flow, (f, of) -> {
            List<FlowWorker> next = new ArrayList<>(of);
            next.remove(worker);
            return next.isEmpty() ? null : List.copyOf(next);
        });
    }
}
