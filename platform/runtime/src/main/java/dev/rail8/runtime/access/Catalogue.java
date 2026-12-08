package dev.rail8.runtime.access;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The kinds of object and the actions a node knows, fixed when it starts: the platform's and those its modules register. Postgres
 * stores ids as text; an id the catalogue does not know gives nothing on this node.
 */
public final class Catalogue {

    /** The most kinds a catalogue holds. */
    public static final int KINDS_MAX = 64;
    /** The most actions a catalogue holds. */
    public static final int ACTIONS_MAX = 512;

    private static final Catalogue BUILT_IN = of(ObjectKind.BUILT_IN, Arrays.asList(Action.values()));

    private final Map<String, ObjectKind> kinds;
    private final Map<String, ActionSpec> actions;

    private Catalogue(Map<String, ObjectKind> kinds, Map<String, ActionSpec> actions) {
        this.kinds = kinds;
        this.actions = actions;
    }

    /**
     * The catalogue of {@code kinds} and {@code actions}, in their order.
     *
     * @throws IllegalArgumentException for an id given twice, a parent or a kind of an action's scope that is not one of
     *                                  {@code kinds}, or more than {@link #KINDS_MAX} kinds or {@link #ACTIONS_MAX} actions
     */
    public static Catalogue of(Collection<ObjectKind> kinds, Collection<? extends ActionSpec> actions) {
        if (kinds.size() > KINDS_MAX) throw new IllegalArgumentException("at most " + KINDS_MAX + " kinds, were " + kinds.size());
        if (actions.size() > ACTIONS_MAX) throw new IllegalArgumentException("at most " + ACTIONS_MAX + " actions, were " + actions.size());
        Map<String, ObjectKind> k = new LinkedHashMap<>();
        for (ObjectKind kind : kinds) {
            if (k.put(kind.id(), kind) != null) throw new IllegalArgumentException("the kind " + kind.id() + " is given twice");
        }
        for (ObjectKind kind : kinds) {
            kind.parent().filter(p -> k.get(p.id()) != p).ifPresent(p -> {
                throw new IllegalArgumentException("the kind " + kind.id() + " has the parent " + p.id() + ", which is no kind of the catalogue");
            });
        }
        Map<String, ActionSpec> a = new LinkedHashMap<>();
        for (ActionSpec action : actions) {
            if (a.put(action.id(), action) != null) throw new IllegalArgumentException("the action " + action.id() + " is given twice");
            for (ObjectKind over : action.over()) {
                if (k.get(over.id()) != over) {
                    throw new IllegalArgumentException("the action " + action.id() + " takes a scope over " + over.id() + ", which is no kind of the catalogue");
                }
            }
        }
        return new Catalogue(k, a);
    }

    /** The platform's kinds and actions. */
    public static Catalogue builtIn() {
        return BUILT_IN;
    }

    /** The kind of {@code id}, or empty for one this node does not know. */
    public Optional<ObjectKind> kind(String id) {
        return Optional.ofNullable(kinds.get(id));
    }

    /** The action of {@code id}, or empty for one this node does not know. */
    public Optional<ActionSpec> action(String id) {
        return Optional.ofNullable(actions.get(id));
    }

    /** Every kind, in the catalogue's order. */
    public List<ObjectKind> kinds() {
        return List.copyOf(kinds.values());
    }

    /** Every action, in the catalogue's order. */
    public List<ActionSpec> actions() {
        return List.copyOf(actions.values());
    }

    /** The actions the built-in {@code role} holds, in the catalogue's order. */
    public Set<ActionSpec> actionsOf(Role role) {
        List<ActionSpec> held = new ArrayList<>();
        for (ActionSpec action : actions.values()) if (action.roles().contains(role)) held.add(action);
        return Set.copyOf(held);
    }
}
