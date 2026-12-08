package dev.rail8.runtime.access;

import dev.rail8.runtime.refusal.RefusalCode;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * What an assignment covers: the text {@code [@team/][kind:]pattern}. The pattern is {@code *} (everything), a name, or a prefix
 * ending in {@code *}; a kind keeps it to that kind and what lies below it; a team keeps it to what that team owns. A pattern
 * without a kind is {@code *} or a prefix without a {@code /}.
 *
 * @param team the team whose objects it keeps to, or empty
 * @param kind the kind it keeps to, or empty
 * @param pattern {@code *}, a name or a prefix ending in {@code *}
 */
public record Scope(Optional<String> team, Optional<ObjectKind> kind, String pattern) {

    /** The longest pattern: a name of 256 characters and the star. */
    public static final int PATTERN_MAX = 257;

    /** The whole installation. */
    public static final Scope ALL = new Scope(Optional.empty(), Optional.empty(), "*");

    /**
     * @throws IllegalArgumentException for a team that is no team's name, a pattern above {@link #PATTERN_MAX} characters, with
     *                                  a star anywhere but at its end, or that no name of its kind can match, and a pattern
     *                                  without a kind that is neither {@code *} nor a prefix without a {@code /}
     */
    public Scope {
        Objects.requireNonNull(team, "team");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(pattern, "pattern");
        team.filter(t -> !ObjectKind.TEAM.names().name(t)).ifPresent(t -> {
            throw new IllegalArgumentException("'" + t + "' is not the name of a team");
        });
        if (pattern.isEmpty() || pattern.length() > PATTERN_MAX) throw new IllegalArgumentException("a pattern has 1 to " + PATTERN_MAX + " characters");
        String stem = stem(pattern);
        if (stem.contains("*")) throw new IllegalArgumentException("a pattern has a star only at its end: " + pattern);
        if (kind.isEmpty()) {
            if (!pattern.endsWith("*") || stem.contains("/")) {
                throw new IllegalArgumentException("a name, and a pattern with a /, needs its kind: " + pattern);
            }
        } else if (pattern.endsWith("*") ? !stem.isEmpty() && !kind.get().names().prefix(stem) : !kind.get().names().name(pattern)) {
            throw new IllegalArgumentException("no " + kind.get().id() + " has a name that " + pattern + " matches");
        }
    }

    /**
     * The scope of {@code text}.
     *
     * @throws AccessRefused 422 {@code unknown-kind} for a kind the catalogue does not know, 422 {@code bad-scope} for a text that
     *                       is no scope
     */
    public static Scope parse(String text, Catalogue catalogue) {
        Objects.requireNonNull(text, "text");
        String rest = text;
        Optional<String> team = Optional.empty();
        if (rest.startsWith("@")) {
            int slash = rest.indexOf('/');
            if (slash < 0) throw badScope(text, "a team part is @team/");
            team = Optional.of(rest.substring(1, slash));
            rest = rest.substring(slash + 1);
        }
        Optional<ObjectKind> kind = Optional.empty();
        int colon = rest.indexOf(':');
        if (colon >= 0) {
            String id = rest.substring(0, colon);
            kind = Optional.of(catalogue.kind(id).orElseThrow(() -> AccessRefused.of(422, RefusalCode.UNKNOWN_KIND,
                    "this node knows no kind " + id, Map.of("kind", id))));
            rest = rest.substring(colon + 1);
        }
        try {
            return new Scope(team, kind, rest).readable(catalogue);
        } catch (IllegalArgumentException bad) {
            throw badScope(text, bad.getMessage());
        }
    }

    /** The scope of a stored assignment's parts, or empty when this node cannot read it: it then covers nothing. */
    static Optional<Scope> stored(Optional<String> team, Optional<String> kind, String pattern, Catalogue catalogue) {
        Optional<ObjectKind> known = kind.flatMap(catalogue::kind);
        if (kind.isPresent() && known.isEmpty()) return Optional.empty();
        try {
            return Optional.of(new Scope(team, known, pattern).readable(catalogue));
        } catch (IllegalArgumentException unreadable) {
            return Optional.empty();
        }
    }

    /** This scope, when some name of a kind of {@code catalogue} can match a pattern without a kind. */
    private Scope readable(Catalogue catalogue) {
        String stem = stem(pattern);
        if (kind.isEmpty() && !stem.isEmpty() && catalogue.kinds().stream().noneMatch(k -> k.names().prefix(stem))) {
            throw new IllegalArgumentException("no name can begin with " + stem);
        }
        return this;
    }

    /** The scope in its normal form: {@code [@team/][kind:]pattern}. */
    public String text() {
        return team.map(t -> "@" + t + "/").orElse("") + kind.map(k -> k.id() + ":").orElse("") + pattern;
    }

    /** Whether it is the whole installation: {@code *}, without a team or a kind. */
    public boolean all() {
        return team.isEmpty() && kind.isEmpty() && pattern.equals("*");
    }

    /**
     * Whether it covers {@code on}: some object of its lineage is of the scope's kind (when it has one), its name matches the
     * pattern, and with a team that object's owner by {@code marks} is the team.
     */
    boolean covers(Ref on, Marks marks) {
        for (Ref r : on.lineage()) {
            if (kind.map(k -> k == r.kind()).orElse(true) && matches(pattern, r.name())
                    && team.map(t -> marks.owner(r).filter(t::equals).isPresent()).orElse(true)) {
                return true;
            }
        }
        return false;
    }

    /** Whether it names {@code object} itself: its kind and its name, without a star and without a team. */
    boolean names(Ref object) {
        return team.isEmpty() && kind.map(k -> k == object.kind()).orElse(false) && pattern.equals(object.name());
    }

    /** Whether {@code name} matches {@code pattern}: {@code *}, the name itself, or a prefix of it before a star. */
    static boolean matches(String pattern, String name) {
        return pattern.endsWith("*") ? name.startsWith(stem(pattern)) : pattern.equals(name);
    }

    private static String stem(String pattern) {
        return pattern.endsWith("*") ? pattern.substring(0, pattern.length() - 1) : pattern;
    }

    private static AccessRefused badScope(String text, String why) {
        return AccessRefused.of(422, RefusalCode.BAD_SCOPE, "'" + text + "' is no scope: " + why, Map.of("scope", text));
    }
}
