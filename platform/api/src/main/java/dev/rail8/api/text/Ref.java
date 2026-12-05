package dev.rail8.api.text;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * A reference in a {@link Phrase} to something a screen shows by its human name: a setting, a choice of a setting, a
 * connection, a system, a partner, a flow or a package. It holds keys, never names and never a setting's value; a screen
 * looks the names up, while the English text and the logs show the keys.
 *
 * <p>{@code kind} is one of a closed list: {@code setting}, {@code settings}, {@code choice}, {@code choices},
 * {@code connection}, {@code system}, {@code partner}, {@code flow} and {@code package}. The kinds {@code settings} and
 * {@code choices} hold a list of keys, every other kind exactly one. {@code field} is the setting a choice belongs to, and
 * set only for {@code choice} and {@code choices}.
 *
 * <p>The factories never throw: a key they are given as null becomes the empty key, which makes the phrase it is put in
 * malformed, so a failure that is being reported is never replaced by another.
 *
 * @param kind  what the keys name
 * @param keys  the keys: one, or a list for {@code settings} and {@code choices}
 * @param field the setting of a choice
 * @since 0.5
 */
public record Ref(String kind, List<String> keys, Optional<String> field) {

    /** The kinds, a closed list; a new one is an addition to the api. */
    static final Set<String> KINDS = Set.of("setting", "settings", "choice", "choices", "connection", "system", "partner", "flow", "package");
    /** The kinds that hold a list of keys. */
    static final Set<String> LISTS = Set.of("settings", "choices");

    /**
     * A reference.
     *
     * @throws NullPointerException     when a part or a key is null
     * @throws IllegalArgumentException when {@code kind} is none of the list
     */
    public Ref {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(field, "field");
        keys = List.copyOf(keys);
        if (!KINDS.contains(kind)) throw new IllegalArgumentException("no kind of reference: " + kind);
    }

    /** The setting {@code field} of the form the phrase is about. */
    public static Ref setting(String field) {
        return new Ref("setting", List.of(key(field)), Optional.empty());
    }

    /** The settings {@code fields}, in their order. */
    public static Ref settings(List<String> fields) {
        return new Ref("settings", keys(fields), Optional.empty());
    }

    /** The choice {@code value} of the setting {@code field}: a {@code String}, or a {@code Boolean} for a setting that is on or off. */
    public static Ref choice(String field, Object value) {
        return new Ref("choice", List.of(choiceKey(value)), Optional.of(key(field)));
    }

    /** The choices {@code values} of the setting {@code field}, in their order; each a {@code String} or a {@code Boolean}. */
    public static Ref choices(String field, List<?> values) {
        List<String> keys = new ArrayList<>();
        if (values != null) for (Object v : values) keys.add(choiceKey(v));
        return new Ref("choices", List.copyOf(keys), Optional.of(key(field)));
    }

    /** The connection of key {@code key}, such as {@code acme/erp/rest}. */
    public static Ref connection(String key) {
        return new Ref("connection", List.of(key(key)), Optional.empty());
    }

    /** The system of key {@code key}. */
    public static Ref system(String key) {
        return new Ref("system", List.of(key(key)), Optional.empty());
    }

    /** The partner of key {@code key}. */
    public static Ref partner(String key) {
        return new Ref("partner", List.of(key(key)), Optional.empty());
    }

    /** The flow of id {@code id}, such as {@code orders/in}. */
    public static Ref flow(String id) {
        return new Ref("flow", List.of(key(id)), Optional.empty());
    }

    /** The package named {@code name}. */
    public static Ref pkg(String name) {
        return new Ref("package", List.of(key(name)), Optional.empty());
    }

    /** Whether the reference can be put in a phrase: no key or field is empty, and a single kind has one key. */
    boolean wellFormed() {
        if (keys.stream().anyMatch(String::isEmpty) || field.filter(String::isEmpty).isPresent()) return false;
        if (field.isPresent() != kind.startsWith("choice")) return false;
        return LISTS.contains(kind) || keys.size() == 1;
    }

    private static String key(String key) {
        return key == null ? "" : key;
    }

    private static List<String> keys(List<String> keys) {
        if (keys == null) return List.of();
        List<String> out = new ArrayList<>(keys.size());
        for (String k : keys) out.add(key(k));
        return List.copyOf(out);
    }

    private static String choiceKey(Object value) {
        return value instanceof String || value instanceof Boolean ? value.toString() : "";
    }
}
