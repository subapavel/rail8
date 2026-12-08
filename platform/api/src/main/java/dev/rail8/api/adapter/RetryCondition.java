package dev.rail8.api.adapter;

import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * A kind of fault a send of the adapter can fail with, which a flow's send step may list in its {@code retryOn} to let it be
 * tried again: such as HTTP's {@code connection}, {@code timeout} and {@code status}. A coded condition takes codes, as
 * {@code status} takes the status codes from 100 to 599; a step then lists the codes it retries, such as
 * {@code 429,500-599}. A condition the adapter puts on its default list ({@link #byDefault()}) is what a new step lists.
 * Immutable: {@link #byDefault()} returns a new condition. {@link Description.Builder#build()} checks the conditions of a
 * send side.
 *
 * <p>The key of a condition's label is {@code <type>.retry.<name>}, its English the {@link #english()} given here.
 *
 * @since 0.5
 */
public final class RetryCondition {

    private final String name;
    private final String english;
    private final boolean coded;
    private final long min;
    private final long max;
    private final boolean isDefault;
    private final @Nullable String defaultCodes;

    private RetryCondition(String name, String english, boolean coded, long min, long max, boolean isDefault, @Nullable String defaultCodes) {
        this.name = name;
        this.english = english;
        this.coded = coded;
        this.min = min;
        this.max = max;
        this.isDefault = isDefault;
        this.defaultCodes = defaultCodes;
    }

    /**
     * A condition that takes no codes: its {@code name}, kebab case of at most 32 characters, and its label in English.
     */
    public static RetryCondition of(String name, String english) {
        return new RetryCondition(Objects.requireNonNull(name, "name"), Objects.requireNonNull(english, "english"), false, 0, 0, false, null);
    }

    /**
     * A condition that takes codes from {@code min} to {@code max}, both included: its {@code name}, kebab case of at most 32
     * characters, and its label in English.
     */
    public static RetryCondition coded(String name, String english, long min, long max) {
        return new RetryCondition(Objects.requireNonNull(name, "name"), Objects.requireNonNull(english, "english"), true, min, max, false, null);
    }

    /** This condition on the adapter's default list; for a coded one, with no codes, which {@link Description.Builder#build()} refuses. */
    public RetryCondition byDefault() {
        return new RetryCondition(name, english, coded, min, max, true, null);
    }

    /**
     * This coded condition on the adapter's default list with {@code codes}: codes and ranges joined by commas, such as
     * {@code 429,500-599}, each within the condition's bounds.
     */
    public RetryCondition byDefault(String codes) {
        return new RetryCondition(name, english, coded, min, max, true, Objects.requireNonNull(codes, "codes"));
    }

    /** The condition's name, as a step's {@code retryOn} names it. */
    public String name() { return name; }

    /** The condition's label, in English. */
    public String english() { return english; }

    /** Whether the condition takes codes. */
    public boolean coded() { return coded; }

    /** The lowest code a coded condition takes; 0 for one that takes none. */
    public long min() { return min; }

    /** The highest code a coded condition takes; 0 for one that takes none. */
    public long max() { return max; }

    /** Whether the condition is on the adapter's default list. */
    public boolean isDefault() { return isDefault; }

    /** The codes a coded condition on the default list takes there; empty otherwise. */
    public java.util.Optional<String> defaultCodes() { return java.util.Optional.ofNullable(defaultCodes); }

    @Override
    public String toString() {
        return "RetryCondition[" + name + (coded ? " " + min + "-" + max : "") + (isDefault ? ", by default" + (defaultCodes == null ? "" : " " + defaultCodes) : "") + "]";
    }

    /**
     * The condition a send's failure met: implemented by the failure, or by an exception in its cause chain, of a send that
     * failed with one of the adapter's conditions. The first one found in the chain counts. A refusal a
     * {@link dev.rail8.api.NackException} stands for carries it as the Nack's cause.
     * Each failed send throws a new exception: the step's decision is kept with the exception object, so one instance thrown
     * by two steps would carry the first step's decision.
     *
     * @since 0.5
     */
    public interface Met {

        /** The name of the condition met, one the adapter's send side offers. */
        String condition();

        /** The code of a coded condition, within its bounds; empty for one that takes none. */
        default OptionalLong code() {
            return OptionalLong.empty();
        }
    }
}
