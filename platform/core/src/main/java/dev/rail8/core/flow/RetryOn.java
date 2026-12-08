package dev.rail8.core.flow;

import dev.rail8.api.Envelope;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.adapter.RetryCondition;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * A send step's {@code retryOn}: the conditions of its adapter whose faults may pass, each coded one with the codes it lets
 * pass. A failure of the step whose cause chain holds a {@link RetryCondition.Met} may pass exactly when the first one found
 * matches an entry, and is final otherwise; that decision is kept beside the failure, never in it, for the step's in-place
 * retry and for the worker's retry between runs to read ({@link #decided}). A step without {@code retryOn}, and a failure
 * without a {@code Met}, have no decision: today's rules apply to them.
 *
 * <p>A decision is held weakly: it goes when nothing else holds its failure. A failure is told apart by its {@code equals},
 * which a failure does not override.
 */
public final class RetryOn {

    /** What a step's {@code retryOn} decided about a failure. */
    public enum Decision {
        /** The failure met a condition the step lists: it may pass. */
        PASS,
        /** The failure met a condition the step does not list, or a code it does not: it is final. */
        FINAL,
        /** Nothing was decided: the step has no {@code retryOn}, or the failure met no condition. Today's rules apply. */
        NONE
    }

    /** The most entries a step lists. */
    static final int MAX_ENTRIES = 16;
    private static final int MAX_CODES = 256;
    private static final Pattern CODES = Pattern.compile("\\d{1,9}(-\\d{1,9})?(,\\d{1,9}(-\\d{1,9})?)*");
    private static final Map<Throwable, Decision> DECIDED = Collections.synchronizedMap(new WeakHashMap<>());

    /** Each listed condition to the code ranges it lets pass, each {@code {low, high}}; empty for one that takes no codes. */
    private final Map<String, List<long[]>> entries;

    private RetryOn(Map<String, List<long[]>> entries) {
        this.entries = entries;
    }

    /**
     * The {@code retryOn} of {@code step}, a send step to {@code adapters} (one, or each a {@code byProp} step may choose);
     * null when the step has none.
     *
     * @param offered the conditions each adapter offers, by its type
     * @throws IllegalArgumentException naming the step: an adapter that offers no condition; a list that is not of objects
     *                                  with {@code on} and perhaps {@code codes}, or longer than 16; a condition named twice
     *                                  or not offered by every adapter; codes on a condition that takes none or none on one
     *                                  that takes them; codes not of the form {@code 429,500-599}, a range whose ends are not
     *                                  in order, or a code outside the condition's bounds
     */
    static @Nullable RetryOn of(StepConfig step, List<String> adapters, Function<String, List<RetryCondition>> offered) {
        Object node = step.config().get("retryOn");
        if (node == null) return null;
        String at = step + ": retryOn";
        for (String adapter : adapters) {
            if (offered.apply(adapter).isEmpty()) throw new IllegalArgumentException(at + ": the adapter '" + adapter + "' offers no retry condition");
        }
        if (!(node instanceof List<?> list)) throw new IllegalArgumentException(at + " must be a list of conditions");
        if (list.size() > MAX_ENTRIES) throw new IllegalArgumentException(at + " lists more than " + MAX_ENTRIES + " conditions");
        Map<String, List<long[]>> entries = new LinkedHashMap<>();
        for (int i = 0; i < list.size(); i++) {
            String item = at + "[" + i + "]";
            if (!(list.get(i) instanceof Map<?, ?> entry) || !(entry.get("on") instanceof String on)) {
                throw new IllegalArgumentException(item + " must be an object with 'on', a condition the adapter offers");
            }
            for (Object key : entry.keySet()) {
                if (!"on".equals(key) && !"codes".equals(key)) throw new IllegalArgumentException(item + " " + key + ": an entry takes on and codes");
            }
            Object codes = entry.get("codes");
            if (codes != null && !(codes instanceof String)) throw new IllegalArgumentException(item + " codes must be a string, such as 429,500-599");
            List<long[]> ranges = codes == null ? List.of() : ranges((String) codes, item);
            for (String adapter : adapters) {
                RetryCondition condition = offered.apply(adapter).stream().filter(c -> c.name().equals(on)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException(item + ": the adapter '" + adapter + "' offers no condition '" + on + "' ("
                                + offered.apply(adapter).stream().map(RetryCondition::name).toList() + ")"));
                if (condition.coded() && codes == null) throw new IllegalArgumentException(item + ": '" + on + "' takes codes: name them");
                if (!condition.coded() && codes != null) throw new IllegalArgumentException(item + ": '" + on + "' takes no codes");
                for (long[] r : ranges) {
                    if (r[0] < condition.min() || r[1] > condition.max()) {
                        throw new IllegalArgumentException(item + " codes: '" + on + "' of the adapter '" + adapter + "' takes codes from "
                                + condition.min() + " to " + condition.max() + ", not " + (r[0] == r[1] ? r[0] : r[0] + "-" + r[1]));
                    }
                }
            }
            if (entries.put(on, ranges) != null) throw new IllegalArgumentException(item + ": '" + on + "' is listed twice");
        }
        return new RetryOn(Collections.unmodifiableMap(entries));
    }

    /** {@code codes}, codes and ranges joined by commas, as ranges {@code {low, high}}. */
    private static List<long[]> ranges(String codes, String item) {
        if (codes.length() > MAX_CODES || !CODES.matcher(codes).matches()) {
            throw new IllegalArgumentException(item + " codes '" + codes + "' are not codes and ranges joined by commas, such as 429,500-599");
        }
        List<long[]> ranges = new ArrayList<>();
        for (String part : codes.split(",")) {
            int dash = part.indexOf('-');
            long low = Long.parseLong(dash < 0 ? part : part.substring(0, dash));
            long high = dash < 0 ? low : Long.parseLong(part.substring(dash + 1));
            if (low > high) throw new IllegalArgumentException(item + " codes: the range " + part + " ends below its start");
            ranges.add(new long[] {low, high});
        }
        return List.copyOf(ranges);
    }

    /** Whether {@code met} matches an entry: its condition is listed and, for a coded one, its code is in a listed range. */
    boolean passes(RetryCondition.Met met) {
        List<long[]> ranges = entries.get(met.condition());
        if (ranges == null) return false;
        if (ranges.isEmpty()) return true;
        OptionalLong code = met.code();
        if (code.isEmpty()) return false;
        long c = code.getAsLong();
        for (long[] r : ranges) if (c >= r[0] && c <= r[1]) return true;
        return false;
    }

    /**
     * {@code stage}, the step's send, whose own failures that met a condition are decided by this list. A failure that came out
     * of the rest of the pipeline leaves undecided: the step it came from decides it, and so does an {@link Error}.
     */
    Stage wrap(Stage stage) {
        Objects.requireNonNull(stage, "stage");
        return (e, rest) -> {
            boolean[] handedOn = {false};
            try {
                return stage.apply(e, out -> {
                    handedOn[0] = true;
                    return rest.apply(out);
                });
            } catch (Throwable failure) {   // a checked one too: await() rethrows a failed future's checked cause as is
                if (!handedOn[0] && !(failure instanceof Error)) decide(failure);
                throw failure;
            }
        };
    }

    /** Keeps this list's decision beside {@code failure}, when it met a condition. */
    private void decide(Throwable failure) {
        RetryCondition.Met met = met(failure);
        if (met != null) DECIDED.put(failure, passes(met) ? Decision.PASS : Decision.FINAL);
    }

    /**
     * What a send step's {@code retryOn} decided about {@code failure}, as the step threw it: {@link Decision#NONE} for a failure
     * no {@code retryOn} decided, and for one wrapped since, such as by the run's stop.
     */
    public static Decision decided(Throwable failure) {
        return DECIDED.getOrDefault(Objects.requireNonNull(failure, "failure"), Decision.NONE);
    }

    /** Gives {@code copy} the decision about {@code original}, when it has one: a scrubbed copy is decided as its original. */
    static void carry(Throwable original, Throwable copy) {
        Decision decision = DECIDED.get(original);
        if (decision != null) DECIDED.put(copy, decision);
    }

    /** The first {@link RetryCondition.Met} in {@code failure}'s cause chain; null when there is none or the chain loops first. */
    static RetryCondition.@Nullable Met met(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = failure; t != null && seen.add(t); t = t.getCause()) {
            if (t instanceof RetryCondition.Met met) return met;
        }
        return null;
    }
}
