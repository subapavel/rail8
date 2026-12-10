package dev.rail8.core.flow;

import dev.rail8.api.Envelope;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;

import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * A router with branches as it runs. It takes the first way whose condition holds, else its {@code otherwise}; with no match
 * and no {@code otherwise} the message fails here.
 *
 * <p>The router hands the message on, unchanged, to the {@code rest} it is given, while {@link #taken()} gives the path of
 * the way it took; then it runs that way, which goes on with whatever follows the router. Its builder gives it
 * {@link Pipeline#END} as {@code rest} inside the step's wrappers, so the wrappers see the decision as the step handing on:
 * the recorder writes the router's row then, under the way's path, with the time of the conditions only, and a failure in
 * the way passes the router's recorder and parking as one further down the pipeline.
 */
final class Router implements Stage {

    private static final ScopedValue<String> TAKEN = ScopedValue.newInstance();

    private final String label;
    private final List<Predicate<Envelope>> conditions;
    private final boolean otherwise;
    private final List<String> paths;
    private Pipeline[] ways;   // set once by take(), while the flow builds, before any message runs

    /**
     * @param step the router
     * @param conditions the condition of each way that has one, in order
     * @param paths the path of each way, in order, the {@code otherwise} last when there is one
     */
    Router(StepConfig step, List<Predicate<Envelope>> conditions, List<String> paths) {
        this.label = step.label();
        this.conditions = List.copyOf(conditions);
        this.paths = List.copyOf(paths);
        this.otherwise = this.paths.size() == this.conditions.size() + 1;
        if (!otherwise && this.paths.size() != this.conditions.size()) throw new IllegalArgumentException(step + ": " + conditions.size() + " conditions for " + paths.size() + " ways");
    }

    /** What each way runs, in the order of its paths: its steps, then what follows the router. */
    void take(Pipeline... runs) {
        if (runs.length != paths.size()) throw new IllegalArgumentException(label + ": " + runs.length + " pipelines for " + paths.size() + " ways");
        this.ways = runs.clone();
    }

    /** The path of the way the router running on this thread took, while it hands the message on. */
    static String taken() {
        return TAKEN.get();
    }

    @Override
    public Envelope apply(Envelope e, Pipeline rest) {
        int way = decide(e);
        Envelope handed = ScopedValue.where(TAKEN, paths.get(way)).call(() -> rest.apply(e));
        return Objects.requireNonNull(ways, "the router's ways are not built")[way].apply(handed);
    }

    private int decide(Envelope e) {
        for (int i = 0; i < conditions.size(); i++) {
            if (conditions.get(i).test(e)) return i;
        }
        if (otherwise) return conditions.size();
        throw new IllegalStateException("no branch matched for " + label + " and the router has no 'otherwise'");
    }
}
