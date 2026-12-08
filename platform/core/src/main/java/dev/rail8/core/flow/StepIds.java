package dev.rail8.core.flow;

import java.util.Objects;
import java.util.Set;
import java.util.function.IntUnaryOperator;
import java.util.regex.Pattern;

/**
 * The id of a step in a flow file: 6 characters, {@code a} to {@code z} and {@code 0} to {@code 9}, the first a letter, so that
 * YAML never reads it as a number and it is safe in a file name, a URL and an index. It is made once, by whatever creates the
 * step, and never changed; it is unique in its flow file.
 */
public final class StepIds {

    /** The form of every step id. */
    public static final Pattern FORM = Pattern.compile("^[a-z][a-z0-9]{5}$");

    /** The characters of an id: the first is one of the first 26, each other one of all 36. */
    private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final int LETTERS = 26;
    private static final int LENGTH = 6;

    private StepIds() {}

    /** Whether {@code value} is a text of the {@link #FORM} of a step id. */
    public static boolean isId(Object value) {
        return value instanceof String s && FORM.matcher(s).matches();
    }

    /**
     * A new id that {@code taken}, the ids of the flow file, does not hold: 6 draws from {@code source}, which is given the bound
     * of each draw and answers a number from 0 below it (26 for the first character, 36 for each other), drawn again while the
     * id made is taken.
     */
    public static String fresh(Set<String> taken, IntUnaryOperator source) {
        Objects.requireNonNull(taken, "taken");
        Objects.requireNonNull(source, "source");
        while (true) {
            StringBuilder id = new StringBuilder(LENGTH);
            for (int i = 0; i < LENGTH; i++) {
                int bound = i == 0 ? LETTERS : ALPHABET.length();
                int draw = source.applyAsInt(bound);
                if (draw < 0 || draw >= bound) throw new IllegalArgumentException("a draw below " + bound + " was " + draw);
                id.append(ALPHABET.charAt(draw));
            }
            if (!taken.contains(id.toString())) return id.toString();
        }
    }
}
