package dev.rail8.runtime.access;

import dev.rail8.runtime.refusal.RefusalCode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** What {@link Caller#decide} answers: granted, or refused with why. */
public sealed interface Decision {

    /**
     * Granted.
     *
     * @param through the grants that give it; empty when the caller's credential or who the caller is gives it
     */
    record Granted(List<Grant> through) implements Decision {
        public Granted {
            through = List.copyOf(through);
        }
    }

    /**
     * Refused.
     *
     * @param code {@code not-allowed} when no counted grant holds the action, {@code out-of-scope} when none covers the object,
     *             {@code protected} when the object is protected and none names it; for a credential that may not do it
     *             {@code password-change-required} or {@code session-required}
     * @param needs the ids of the built-in roles that hold the action
     * @param near each grant that holds the action and did not give it, with why
     */
    record Refused(RefusalCode code, Set<String> needs, Map<Grant, Why> near) implements Decision {
        public Refused {
            Objects.requireNonNull(code, "code");
            needs = Set.copyOf(needs);
            near = Map.copyOf(near);
        }
    }
}
