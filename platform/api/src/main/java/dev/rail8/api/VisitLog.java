package dev.rail8.api;

import java.util.function.Supplier;
import java.util.concurrent.Callable;

/** The current invocation's lazy logger. A host binds it around an invocation and its owned continuations. */
public final class VisitLog {
    private static final ScopedValue<System.Logger> CURRENT = ScopedValue.newInstance();
    private static final System.Logger DEFAULT = System.getLogger(VisitLog.class.getName());

    private VisitLog() {}

    public static System.Logger current() { return CURRENT.orElse(DEFAULT); }

    public static <T> T during(System.Logger logger, Supplier<T> action) {
        return ScopedValue.where(CURRENT, logger).call(action::get);
    }

    public static <T> T call(System.Logger logger, Callable<T> action) throws Exception {
        return ScopedValue.where(CURRENT, logger).call(action::call);
    }

    /** Captures the visit for a task submitted by an adapter or another thread-owning component. */
    public static Runnable carry(Runnable action) {
        if (!CURRENT.isBound()) return action;
        var binding = ScopedValue.where(CURRENT, CURRENT.get());
        return () -> binding.run(action);
    }
}
