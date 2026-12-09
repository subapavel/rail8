package dev.rail8.api;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * One entry of a flow's {@code steps} as a {@link StepFactory} sees it.
 *
 * @param index the step's number in the flow: ingress is 0, the n-th step in run order is n (the steps of a local process
 *              count where it is called)
 * @param type step type, resolved to a {@link StepFactory} or a built-in of the builder
 * @param path the ids from the outermost call of a local process to the step, joined by {@code /}: {@code k3f9x2} for a step of
 *             the flow's own steps, {@code m8q1ab/q81mzc} for a step of the process that the call {@code m8q1ab} runs; unique in
 *             the run, the same for every deploy of the flow file
 * @param labels the chain the path names, for people: one label per id, the outermost call's first and the step's own last
 * @param retryable whether the flow's retry policy applies to this step
 * @param config the step's own keys, everything but {@code type}, {@code id}, {@code name} and {@code retryable}
 * @since 0.1
 */
public record StepConfig(int index, String type, String path, List<Label> labels, boolean retryable, Map<String, Object> config) {

    public StepConfig {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(path, "path");
        if (index < 1) throw new IllegalArgumentException("step index starts at 1, was " + index);
        labels = List.copyOf(labels);
        if (labels.isEmpty()) throw new IllegalArgumentException("a step has at least its own label");
        config = Map.copyOf(config);
    }

    /**
     * What people read for one entry of a step's chain: the {@code name} the flow file gives it, if any, its {@code type}, and,
     * for a call of a local process, the {@code process} it calls; for an unnamed way of a router, the text that names it.
     *
     * @param name the name the flow file gives the entry, if any
     * @param type the step's type; for a way of a router, {@code when} or {@code otherwise}
     * @param process for a call of a local process, the process it calls; for an unnamed way of a router, the text that names it
     * @since 0.1
     */
    public record Label(Optional<String> name, String type, Optional<String> process) {

        public Label {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(process, "process");
        }

        /**
         * The label's text where no other is at hand: its name, else the process a call calls or the text that names an unnamed
         * way, else its type.
         */
        public String text() {
            return name.orElseGet(() -> process.orElse(type));
        }
    }

    /**
     * The step's labels as one text, each {@link Label#text()} joined by {@code /}: what the admin API gives as a step's
     * {@code name} beside its {@code path} and {@code labels}, until no reader takes the name any more.
     */
    public String name() {
        return labels.stream().map(Label::text).collect(Collectors.joining("/"));
    }

    /** The step's labels as people read them, each {@link Label#text()} joined by {@code " › "}: {@code Enrich › Add region}. */
    public String label() {
        return labels.stream().map(Label::text).collect(Collectors.joining(" › "));
    }

    /** The value under {@code key} when it is a non-empty string. */
    public Optional<String> string(String key) {
        return config.get(key) instanceof String s && !s.isEmpty() ? Optional.of(s) : Optional.empty();
    }

    /** The value under {@code key} as a non-empty string, or an {@link IllegalArgumentException} naming the step and the key. */
    public String requireString(String key) {
        return string(key).orElseThrow(() -> new IllegalArgumentException(this + ": '" + key + "' must be a non-empty string"));
    }

    /**
     * {@code step '<label>' (step <index>, <type>)}: the step's {@link #label()}, its number in the run and its type, the way every
     * build error, failure text and log line names a step.
     */
    @Override public String toString() { return "step '" + label() + "' (step " + index + ", " + type + ")"; }
}
