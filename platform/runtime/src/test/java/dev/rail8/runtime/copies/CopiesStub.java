package dev.rail8.runtime.copies;

import dev.rail8.runtime.access.Caller;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The copies' seam as a test of the admin API drives it: it records each question and change with its caller's name, answers
 * what the test set, and refuses with what the test set instead.
 */
public final class CopiesStub implements Copies {

    /** Every query, change and setting asked, as {@code caller: what}. */
    public final List<String> asked = new CopyOnWriteArrayList<>();
    /** What the next answer is: a value of the question's or change's type. */
    public final AtomicReference<Object> answer = new AtomicReference<>();
    /** When set, the next call is refused with it. */
    public final AtomicReference<CopyRefused> refusal = new AtomicReference<>();
    /** What {@link #standing} answers. */
    public volatile Standing standing = Standing.OPEN;

    @Override
    @SuppressWarnings("unchecked")
    public <T> T read(Caller caller, Query<T> query) throws CopyRefused {
        return (T) answer(caller, query);
    }

    @Override
    public Changed change(Caller caller, String remote, Change change) throws CopyRefused {
        return (Changed) answer(caller, change);
    }

    @Override
    public PoolState configure(Caller caller, String remote, PoolState.Setting setting) throws CopyRefused {
        return (PoolState) answer(caller, setting);
    }

    @Override
    public Standing standing() {
        return standing;
    }

    private Object answer(Caller caller, Object what) throws CopyRefused {
        asked.add(caller.name() + ": " + what);
        CopyRefused refused = refusal.getAndSet(null);
        if (refused != null) throw refused;
        return answer.get();
    }

    /** Copy {@code id} of {@code orders} by alice at revision {@code rev}, with {@code changes}. */
    public static CopyState state(long id, long rev, List<CopyState.FileChange> changes) {
        Instant at = Instant.parse("2026-12-08T08:00:00Z");
        String commit = "a".repeat(40);
        return new CopyState(id, "orders", "alice", false, "refs/heads/main", commit, commit, at, rev, OptionalInt.of(0), 5, false, at,
                Optional.empty(), changes);
    }

    public static CopyRefused tooFast(long seconds) {
        return CopyRefused.tooFast("saves a minute of a person", seconds);
    }

    public static CopyRefused copyChanged(CopyState now) {
        return CopyRefused.copyChanged(now);
    }

    public static CopyRefused changed(String path, String tag) {
        return CopyRefused.changed(path, Map.of("tag", tag));
    }
}
