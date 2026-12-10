package dev.rail8.core.pattern;

import dev.rail8.api.Envelope;
import dev.rail8.api.Fault;
import dev.rail8.api.Key;
import dev.rail8.api.Stage;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * The built-in {@code setProp}: sets one prop on a new envelope, replacing an earlier value of that prop; headers, keys and
 * body are unchanged. Either a constant ({@link #constant}), which never reads the message, or the value an expression
 * selects ({@link #computed}).
 *
 * <p>For an expression: no item, or one item whose string is empty, gives the {@code default}, and without one the message
 * fails ({@code setprop-none}); exactly one item with a non-empty string is the value; two or more fail the message
 * ({@code setprop-many}), whatever the default, since a prop holds one value and taking the first of several would hide a
 * wrong delivery. A value longer than {@value #MAX_LENGTH} code points fails the message ({@code setprop-long}); it is never cut.
 *
 * @since 0.5
 */
public final class SetProp {

    /** The most code points a prop's value set by this step has. */
    public static final int MAX_LENGTH = 256;

    /** The items an expression is asked for: one more than a prop takes, to tell one from several. */
    public static final int ASKED = 2;

    private SetProp() { }

    /** Sets {@code prop} to {@code value} on every message; the message is never read. */
    public static Stage constant(Key<String> prop, String value) {
        Objects.requireNonNull(prop, "prop");
        Objects.requireNonNull(value, "value");
        return Stage.of(e -> e.with(prop, value));
    }

    /**
     * Sets {@code prop} to what {@code values}, the compiled {@code expression} asked for {@value #ASKED} items, selects,
     * else to {@code fallback}; see the class for when the message fails.
     */
    public static Stage computed(Key<String> prop, String expression, Function<Envelope, List<String>> values, Optional<String> fallback) {
        Objects.requireNonNull(prop, "prop");
        Objects.requireNonNull(expression, "expression");
        Objects.requireNonNull(values, "values");
        Objects.requireNonNull(fallback, "fallback");
        return Stage.of(e -> {
            List<String> selected = values.apply(e);
            if (selected.size() > 1) {
                throw new SetPropFailedException(Phrase.platform("setprop-many", "{prop} has {count} values: '{expression}' selected more than one item; a prop holds one",
                        "prop", prop.name(), "count", selected.size(), "expression", Phrase.quote(expression)));
            }
            String value = selected.isEmpty() || selected.getFirst().isEmpty() ? fallback.orElseThrow(() -> new SetPropFailedException(Phrase.platform("setprop-none",
                    "{prop} has no value: '{expression}' selected nothing and the step has no default", "prop", prop.name(), "expression", Phrase.quote(expression))))
                    : selected.getFirst();
            long length = value.codePointCount(0, value.length());
            if (length > MAX_LENGTH) {
                throw new SetPropFailedException(Phrase.platform("setprop-long", "{prop} would be {length} characters long; a prop's value is at most 256",
                        "prop", prop.name(), "length", length));
            }
            return e.with(prop, value);
        });
    }

    /** A {@code setProp} step found no single value of at most {@value #MAX_LENGTH} code points for its prop. A {@link Fault.Kind#INVALID} fault. */
    public static final class SetPropFailedException extends RuntimeException implements Fault, Phrased {

        private final @Nullable Phrase phrase;

        SetPropFailedException(Phrase phrase) {
            super(phrase.english());
            this.phrase = phrase.malformed() ? null : phrase;
        }

        /** {@code setprop-none}, {@code setprop-many} or {@code setprop-long}, with the prop and what the expression selected. */
        @Override
        public @Nullable Phrase phrase() { return phrase; }

        /** {@link Fault.Kind#INVALID}: the message does not hold one value for the prop. */
        @Override
        public Kind kind() { return Kind.INVALID; }
    }
}
