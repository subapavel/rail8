package dev.rail8.runtime.access;

import java.util.List;
import java.util.Objects;

/**
 * An object a permission is decided over: its kind and its name. A message, a work item and a DLQ row are decided as their
 * {@code flow}.
 *
 * @param kind the object's kind
 * @param name the object's name, of the kind's form
 */
public record Ref(ObjectKind kind, String name) {

    public Ref {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(name, "name");
        if (!kind.names().name(name)) throw new IllegalArgumentException("'" + name + "' is not the name of a " + kind.id());
    }

    /** The flow of a qualified flow id, {@code <package>/<flow>}. */
    public static Ref ofFlow(String qualifiedFlow) {
        return new Ref(ObjectKind.FLOW, qualifiedFlow);
    }

    /** The object itself and then its parent, when its kind has one: at most two. */
    public List<Ref> lineage() {
        return kind.parentOf(name).map(parent -> List.of(this, parent)).orElse(List.of(this));
    }
}
