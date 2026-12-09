package dev.rail8.core.flow;

import dev.rail8.api.BodyKind;
import dev.rail8.api.Envelope;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Stage;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * The shape of a flow with routers with branches, read from its depth-first numbering: a list of steps (the flow's, or a
 * way's) holds each step that is not inside a way of another step of the list, and goes on, after its last step, wherever
 * the list goes on. The flow's list goes on to the end of the run; a way goes on with the step after its router in the
 * router's list, or, when the router is last there, wherever that list goes on.
 */
final class Ways {

    /** The number a list going on to the end of the run goes on to. */
    private static final int END_OF_RUN = 0;

    private final Map<Integer, List<FlowDefinition.Way>> ways;
    private final int count;

    Ways(FlowDefinition flow) {
        this.ways = flow.ways();
        this.count = flow.steps().size();
    }

    /** The steps whose continuation is the end of the run: last in a list that goes on to the end. A router is never one. */
    Set<Integer> lasts() {
        Set<Integer> lasts = new HashSet<>();
        lasts(1, count + 1, true, lasts);
        return lasts;
    }

    private void lasts(int from, int to, boolean endsTheRun, Set<Integer> lasts) {
        List<Integer> list = list(from, to);
        for (int i = 0; i < list.size(); i++) {
            int step = list.get(i);
            boolean lastHere = endsTheRun && i == list.size() - 1;
            List<FlowDefinition.Way> routed = ways.get(step);
            if (routed == null) {
                if (lastHere) lasts.add(step);
            } else {
                for (FlowDefinition.Way way : routed) lasts(way.first(), way.end(), lastHere, lasts);
            }
        }
    }

    /** Whether step {@code step} stands inside a way. */
    boolean insideWay(int step) {
        for (List<FlowDefinition.Way> routed : ways.values()) {
            if (routed.getFirst().first() <= step && step < routed.getLast().end()) return true;
        }
        return false;
    }

    /**
     * The first step, by number, that needs the whole body while no split stands on every path to it, else 0; {@code kinds}
     * gives each step's body kind by its number. After a router, a split stands on the path when one stood before the router
     * or one stands on every way.
     */
    int unsplit(IntFunction<BodyKind> kinds) {
        int[] found = {0};
        splits(1, count + 1, false, kinds, found);
        return found[0];
    }

    /** Whether a split stands on the path at the end of the list {@code from}..{@code to - 1}, entered with {@code split}. */
    private boolean splits(int from, int to, boolean split, IntFunction<BodyKind> kinds, int[] found) {
        boolean on = split;
        for (int step : list(from, to)) {
            BodyKind kind = kinds.apply(step);
            if (kind == BodyKind.WHOLE && !on && found[0] == 0) found[0] = step;
            if (kind == BodyKind.SPLIT_ASSEMBLE) on = true;
            List<FlowDefinition.Way> routed = ways.get(step);
            if (routed != null) {
                boolean every = true;
                for (FlowDefinition.Way way : routed) every &= splits(way.first(), way.end(), on, kinds, found);
                on = on || every;
            }
        }
        return on;
    }

    /**
     * The flow's steps as one pipeline: each step's {@code wrapped} stage, by its number, handing on to the step after it in
     * its list; a router ({@code routers}, by its number) is handed {@link Pipeline#END} and runs each way's pipeline itself.
     * A way's pipeline sets the envelope's step to the number of its first step less one, runs its steps, then sets it to the
     * number of the step it goes on to less one, so that each step is given the envelope at its number less one; at the end of
     * the run the envelope is left as it is. An empty way's pipeline is only the second of these.
     */
    Pipeline compose(IntFunction<Stage> wrapped, IntFunction<Router> routers) {
        return list(1, count + 1, Pipeline.END, END_OF_RUN, Pipeline.END, wrapped, routers);
    }

    /**
     * The list {@code from}..{@code to - 1} as a pipeline that goes on to {@code next}, the step numbered {@code target} (or the
     * end of the run): its last step hands on to {@code tail}, and a router last in it joins {@code next} itself.
     */
    private Pipeline list(int from, int to, Pipeline next, int target, Pipeline tail, IntFunction<Stage> wrapped, IntFunction<Router> routers) {
        List<Integer> list = list(from, to);
        Pipeline p = tail;
        Pipeline goesOn = next;
        int goesOnTo = target;
        for (int i = list.size() - 1; i >= 0; i--) {
            int step = list.get(i);
            Stage stage = wrapped.apply(step);
            List<FlowDefinition.Way> routed = ways.get(step);
            if (routed == null) {
                Pipeline rest = p;
                p = e -> stage.apply(e, rest);
            } else {
                Pipeline join = at(goesOn, goesOnTo);
                Pipeline[] runs = new Pipeline[routed.size()];
                for (int w = 0; w < runs.length; w++) {
                    FlowDefinition.Way way = routed.get(w);
                    runs[w] = way.first() == way.end() ? join : at(list(way.first(), way.end(), goesOn, goesOnTo, join, wrapped, routers), way.first());
                }
                routers.apply(step).take(runs);
                p = e -> stage.apply(e, Pipeline.END);
            }
            goesOn = p;
            goesOnTo = step;
        }
        return p;
    }

    /** {@code next}, given the envelope at step {@code target - 1}; {@code next} itself at the end of the run. */
    private static Pipeline at(Pipeline next, int target) {
        if (target == END_OF_RUN) return next;
        int step = target - 1;
        return e -> next.apply(e.step() == step ? e
                : new Envelope(e.id(), e.flow(), step, e.headers(), e.props(), e.keys(), e.body(), e.attachments(), e.views()));
    }

    /** The numbers of the steps of the list {@code from}..{@code to - 1}: each router's ways are skipped. */
    private List<Integer> list(int from, int to) {
        List<Integer> list = new ArrayList<>();
        for (int step = from; step < to; ) {
            list.add(step);
            List<FlowDefinition.Way> routed = ways.get(step);
            step = routed == null ? step + 1 : routed.getLast().end();
        }
        return list;
    }
}
