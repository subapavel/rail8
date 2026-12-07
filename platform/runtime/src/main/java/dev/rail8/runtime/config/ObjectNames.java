package dev.rail8.runtime.config;

import io.vertx.core.json.JsonObject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

/**
 * The names of the objects a {@code names} table holds, filled in where the table has {@code {name: null}} and no state: what a screen shows
 * for a connection, a system, a partner, a flow or a package a phrase names.
 *
 * <p>A connection, a system or a partner gives {@code {name}}; a removed one keeps its last name with {@code state: "removed"},
 * and one the configuration does not hold is {@code {name: null, state: "missing"}}. A system also gives its partner's name as
 * {@code partner}. A flow or a package gives its title as {@code {name}}; one the node no longer keeps is
 * {@code {name: null, state: "removed"}}, and a package kept without a title stays {@code {name: null}}. A connection, system or
 * partner key that is no key of its kind, such as one the node cut, stays {@code {name: null}}. Every object of the configuration
 * is read in one call of {@code labels}, and none when the table names none.
 *
 * @since 0.5
 */
public final class ObjectNames {

    /** The state of an object the configuration does not hold; the screen shows its noun instead of a name. */
    private static final String MISSING = "missing";
    /** The state of an object whose removal is in force, or of a flow or package the node no longer keeps. */
    private static final String REMOVED = "removed";

    /**
     * The titles the node keeps, each built only when the table names one.
     *
     * @param flows    the title of each flow deployed, by its qualified id
     * @param packages the title of each package deployed, by its name; empty for one deployed without a title
     */
    public record Titles(Supplier<Map<String, String>> flows, Supplier<Map<String, Optional<String>>> packages) {}

    private ObjectNames() {
    }

    /**
     * Fills in the objects of {@code names}, reading those of the configuration through {@code labels} in one call.
     *
     * @param labels the labels of a set of objects, as {@link ConfigStore#labels} reads them; null for a node that serves no
     *               configuration, whose objects keep {@code {name: null}}
     */
    public static void name(JsonObject names, @Nullable Function<Set<Ref>, Map<Ref, ConfigStore.Label>> labels, Titles titles) {
        fill(names, labels == null ? null : read(names, Set.of(), labels), titles);
    }

    /**
     * The labels of the objects of the configuration {@code names} holds and of {@code more}, read in one call of {@code labels};
     * none, and no call, when there are none.
     */
    public static Map<Ref, ConfigStore.Label> read(JsonObject names, Set<Ref> more, Function<Set<Ref>, Map<Ref, ConfigStore.Label>> labels) {
        Set<Ref> refs = new HashSet<>(more);
        for (String at : names.fieldNames()) {
            Ref ref = ref(at);
            if (ref != null && unnamed(names, at)) refs.add(ref);
        }
        return refs.isEmpty() ? Map.of() : labels.apply(refs);
    }

    /**
     * Fills in the objects of {@code names} from {@code labels}, read by {@link #read}, and {@code titles}.
     *
     * @param labels null for a node that serves no configuration, whose objects keep {@code {name: null}}
     */
    public static void fill(JsonObject names, @Nullable Map<Ref, ConfigStore.Label> labels, Titles titles) {
        Map<String, String> flows = null;
        Map<String, Optional<String>> packages = null;
        Map<String, JsonObject> named = new HashMap<>();
        for (String at : names.fieldNames()) {
            if (!unnamed(names, at)) continue;
            if (at.startsWith("flow:")) {
                if (flows == null) flows = titles.flows().get();
                String title = flows.get(at.substring("flow:".length()));
                named.put(at, title == null ? gone() : new JsonObject().put("name", title));
            } else if (at.startsWith("package:")) {
                if (packages == null) packages = titles.packages().get();
                Optional<String> title = packages.get(at.substring("package:".length()));
                named.put(at, title == null ? gone() : new JsonObject().put("name", title.orElse(null)));
            } else if (labels != null) {
                Ref ref = ref(at);
                if (ref != null) named.put(at, named(labels.get(ref)));
            }
        }
        named.forEach(names::put);
    }

    private static JsonObject gone() {
        return new JsonObject().putNull("name").put("state", REMOVED);
    }

    private static JsonObject named(ConfigStore.@Nullable Label label) {
        if (label == null) return new JsonObject().putNull("name").put("state", MISSING);
        JsonObject name = new JsonObject().put("name", label.name());
        if (label.removed()) name.put("state", REMOVED);
        label.partner().ifPresent(partner -> name.put("partner", partner.name()));
        return name;
    }

    private static boolean unnamed(JsonObject names, String at) {
        return names.getValue(at) instanceof JsonObject entry && entry.containsKey("name") && entry.getValue("name") == null && !entry.containsKey("state");
    }

    /** The object of the configuration the table's key {@code at} names; null for another kind or a key that is no key. */
    private static @Nullable Ref ref(String at) {
        int colon = at.indexOf(':');
        if (colon < 0) return null;
        String key = at.substring(colon + 1);
        try {
            return switch (at.substring(0, colon)) {
                case "connection" -> Ref.connection(key);
                case "system" -> Ref.system(key);
                case "partner" -> Ref.partner(key);
                default -> null;
            };
        } catch (IllegalArgumentException notAKey) {
            return null;
        }
    }
}
