package dev.rail8.runtime.access;

import java.util.Objects;
import java.util.Set;

/**
 * An action a node's module registers, {@code <module>.<name>}: no built-in role holds it, a role of one's own may, and it needs
 * neither a session nor the bridge.
 *
 * @param module the module's id
 * @param name the action's name within the module
 * @param over the kinds it takes a scope over
 * @param changes whether it changes an object's definition or existence
 */
public record ModuleAction(String module, String name, Set<ObjectKind> over, boolean changes) implements ActionSpec {

    public ModuleAction {
        Objects.requireNonNull(module, "module");
        Objects.requireNonNull(name, "name");
        over = Set.copyOf(over);
    }

    @Override public String id() {
        return module + "." + name;
    }

    @Override public boolean ownRole() {
        return true;
    }

    @Override public boolean needsSession() {
        return false;
    }

    @Override public boolean emergencyKey() {
        return false;
    }

    @Override public boolean beforeStepOne() {
        return false;
    }

    @Override public Who who() {
        return Who.ROLES;
    }

    @Override public Set<Role> roles() {
        return Set.of();
    }
}
