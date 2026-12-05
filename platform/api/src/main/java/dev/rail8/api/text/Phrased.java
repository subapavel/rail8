package dev.rail8.api.text;

/**
 * A failure that says what went wrong as a {@link Phrase}, so a screen can show it in the user's language with human names.
 *
 * @since 0.5
 */
public interface Phrased {

    /** The phrase, or null when there is none: the failure was made with words alone, or with a malformed phrase. */
    Phrase phrase();
}
