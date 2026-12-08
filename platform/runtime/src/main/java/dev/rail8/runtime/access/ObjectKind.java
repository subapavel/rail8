package dev.rail8.runtime.access;

import dev.rail8.core.key.Keys;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * A kind of object a permission is decided over, such as {@code package} or {@code connection}. A child's name is its parent's
 * name, {@code /}, one segment.
 *
 * @param id the kind's id, as a scope, a mark and the answers name it
 * @param names which names and beginnings of names the kind's objects have
 * @param parent the kind of an object's parent, or empty for a kind without one
 */
public record ObjectKind(String id, Names names, Optional<ObjectKind> parent) {

    private static final String SEGMENT = Keys.SEGMENT.pattern();
    private static final String PACKAGE_NAME = "[a-z][a-z0-9-]{0,63}";

    public static final ObjectKind PACKAGE = new ObjectKind("package", Names.of(PACKAGE_NAME), Optional.empty());
    public static final ObjectKind FLOW = new ObjectKind("flow", Names.of(PACKAGE_NAME + "/[a-z][a-z0-9-]{0,63}"), Optional.of(PACKAGE));
    /** The address of an in endpoint without its leading {@code /}: one name whoever serves it. */
    public static final ObjectKind ADDRESS = new ObjectKind("address", Names.of("(?!/)[\\x21-\\x7e]{1,256}"), Optional.empty());
    public static final ObjectKind PARTY = new ObjectKind("party", Names.keys(SEGMENT, Keys::partner), Optional.empty());
    public static final ObjectKind SYSTEM = new ObjectKind("system", Names.keys(SEGMENT + "(/" + SEGMENT + ")?", Keys::system), Optional.empty());
    public static final ObjectKind CONNECTION = new ObjectKind("connection",
            Names.keys(SEGMENT + "(/" + SEGMENT + "){1,2}", Keys::connection), Optional.of(SYSTEM));
    public static final ObjectKind SECRET = new ObjectKind("secret", Names.of("[a-z0-9][a-z0-9._-]{0,127}"), Optional.empty());
    public static final ObjectKind TEAM = new ObjectKind("team", Names.of("[a-z][a-z0-9-]{1,63}"), Optional.empty());

    /** The kinds of the platform, before any a module registers. */
    public static final List<ObjectKind> BUILT_IN = List.of(PACKAGE, FLOW, ADDRESS, PARTY, SYSTEM, CONNECTION, SECRET, TEAM);

    public ObjectKind {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(names, "names");
        Objects.requireNonNull(parent, "parent");
    }

    /** The parent of the object {@code name} of this kind: all but its last segment; empty for none. */
    Optional<Ref> parentOf(String name) {
        int slash = name.lastIndexOf('/');
        return parent.isPresent() && slash > 0 ? Optional.of(new Ref(parent.get(), name.substring(0, slash))) : Optional.empty();
    }

    @Override
    public String toString() {
        return id;
    }

    /** The names of a kind's objects. */
    public interface Names {

        /** Whether {@code name} is the name of an object of the kind. */
        boolean name(String name);

        /** Whether some object of the kind has a name that begins with {@code prefix}. */
        boolean prefix(String prefix);

        /** The names a regular expression matches in whole. */
        static Names of(String regex) {
            Pattern pattern = Pattern.compile(regex);
            return new Names() {
                @Override public boolean name(String name) {
                    return pattern.matcher(name).matches();
                }

                @Override public boolean prefix(String prefix) {
                    return begins(pattern, prefix);
                }
            };
        }

        /**
         * The keys the parser {@code parse} takes, which throws for any other; {@code regex} is the form of their segments, for
         * the beginnings of a key.
         */
        static Names keys(String regex, java.util.function.UnaryOperator<String> parse) {
            Pattern pattern = Pattern.compile(regex);
            Predicate<String> parses = key -> {
                try {
                    return parse.apply(key).equals(key);
                } catch (IllegalArgumentException notAKey) {
                    return false;
                }
            };
            return new Names() {
                @Override public boolean name(String name) {
                    return parses.test(name);
                }

                @Override public boolean prefix(String prefix) {
                    return begins(pattern, prefix);
                }
            };
        }

        private static boolean begins(Pattern pattern, String prefix) {
            var m = pattern.matcher(prefix);
            return m.matches() || m.hitEnd();
        }
    }
}
