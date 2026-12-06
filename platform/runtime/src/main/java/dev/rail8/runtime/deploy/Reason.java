package dev.rail8.runtime.deploy;

import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Ref;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Why a connection cannot serve, as the platform says it: the code that follows {@code cannot-serve-}, the English template
 * of the reason with named placeholders, and their arguments as pairs of a name and its argument. A reason without a code is
 * plain English that no phrase says.
 *
 * @param code     the code after {@code cannot-serve-}; null for plain English
 * @param template the reason's English: a template, or the plain text when there is no code
 * @param args     the arguments of the template's placeholders, as pairs; empty for plain English
 */
record Reason(@Nullable String code, String template, List<Object> args) {

    Reason {
        Objects.requireNonNull(template, "template");
        args = List.copyOf(args);
    }

    /** The reason {@code code} saying {@code template} with the arguments {@code args}, as pairs. */
    static Reason of(String code, String template, Object... args) {
        return new Reason(code, template, List.of(args));
    }

    /** A reason the platform has no code for: {@code text} as it is. */
    static Reason plain(String text) {
        return new Reason(null, text, List.of());
    }

    /** This reason led by {@code lead}, a template whose placeholders {@code args} fill, as pairs; its code stays. */
    Reason led(String lead, Object... args) {
        if (code == null) return plain(new Reason("lead", lead, List.of(args)).text() + template);
        List<Object> all = new ArrayList<>(List.of(args));
        all.addAll(this.args);
        return new Reason(code, lead + template, all);
    }

    /** The reason's English. */
    String text() {
        return code == null ? template : Phrase.platform(code, template, args.toArray()).english();
    }

    /**
     * The platform's phrase {@code cannot-serve-<code>}: {@code connection '{connection}' cannot serve <what>: <the reason>}; null
     * for plain English.
     */
    @Nullable Phrase phrase(String connection, String what) {
        if (code == null) return null;
        List<Object> all = new ArrayList<>(List.of("connection", Ref.connection(connection)));
        all.addAll(args);
        return Phrase.platform("cannot-serve-" + code, "connection '{connection}' cannot serve " + what + ": " + template, all.toArray());
    }
}
