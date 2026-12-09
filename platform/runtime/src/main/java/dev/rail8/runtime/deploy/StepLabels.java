package dev.rail8.runtime.deploy;

import dev.rail8.api.StepConfig;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.runtime.text.StepChains;
import io.vertx.core.json.JsonObject;

import java.util.List;
import java.util.Objects;

/**
 * The labels of one flow's steps under one commit, as people read them: what a history row's path is shown by, whatever the flow
 * file renamed or removed later.
 *
 * <p>{@code labels} holds one entry for each step's path (the ids from the outermost call to the step, joined by {@code /}):
 * the step's chain as {@link StepChains} writes it. It holds one for each way of a router with branches too, under the way's
 * path (the ids from the outermost call to the way): the chain from the outermost call to the way, which names the row a
 * router writes under the way it took. The arrival, whose path is empty, has no entry.
 *
 * @param flow the flow's qualified id, {@code <package>/<flow>}
 * @param commit the commit the flow was built from; empty for a deploy with no origin
 * @param labels the chains by path
 */
public record StepLabels(String flow, String commit, JsonObject labels) {

    public StepLabels {
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(commit, "commit");
        Objects.requireNonNull(labels, "labels");
    }

    /** Which document: a flow and the commit it was built from, empty for a deploy with no origin. */
    public record Key(String flow, String commit) {

        public Key {
            Objects.requireNonNull(flow, "flow");
            Objects.requireNonNull(commit, "commit");
        }
    }

    public Key key() {
        return new Key(flow, commit);
    }

    /** The document of {@code definition}'s steps, under {@code commit}. */
    public static StepLabels of(FlowDefinition definition, String commit) {
        JsonObject labels = new JsonObject();
        for (StepConfig step : definition.steps()) {
            if (!step.path().isEmpty()) labels.put(step.path(), StepChains.of(step));
        }
        for (List<FlowDefinition.Way> ways : definition.ways().values()) {
            for (FlowDefinition.Way way : ways) labels.put(way.path(), StepChains.of(way.labels()));
        }
        return new StepLabels(definition.id(), commit, labels);
    }
}
