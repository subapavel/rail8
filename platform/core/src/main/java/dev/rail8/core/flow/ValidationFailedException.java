package dev.rail8.core.flow;

import dev.rail8.api.Fault;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * A {@code validate} step's condition was false: the message fails at that step (a sync flow answers
 * the caller with it, DLQ for the others is the runtime's job). Never retried on its own. A {@link Fault.Kind#INVALID} fault.
 *
 * @since 0.1
 */
public final class ValidationFailedException extends RuntimeException implements Fault, Phrased {

    private final String step;
    private final String expression;
    private final @Nullable Phrase phrase;

    public ValidationFailedException(String step, String expression) {
        this(Phrase.platform("validation-failed", "validation failed at step '{step}': {expression}",
                "step", Objects.requireNonNull(step, "step"), "expression", Objects.requireNonNull(expression, "expression")), step, expression);
    }

    private ValidationFailedException(Phrase phrase, String step, String expression) {
        super(phrase.english());
        this.step = step;
        this.expression = expression;
        this.phrase = phrase.malformed() ? null : phrase;
    }

    public String step() { return step; }

    public String expression() { return expression; }

    /** {@code validation-failed}: the step and the condition that was false. */
    @Override
    public @Nullable Phrase phrase() { return phrase; }

    /** {@link Fault.Kind#INVALID}: the message broke the step's rule. */
    @Override
    public Kind kind() { return Kind.INVALID; }
}
