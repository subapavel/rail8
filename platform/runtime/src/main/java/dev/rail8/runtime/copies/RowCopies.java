package dev.rail8.runtime.copies;

import dev.rail8.api.Timer;
import dev.rail8.core.audit.Actor;
import dev.rail8.runtime.access.Action;
import dev.rail8.runtime.access.Caller;
import dev.rail8.runtime.access.PackageRef;
import dev.rail8.runtime.copies.CopyRows.Audit;
import dev.rail8.runtime.copies.CopyRows.CopyRow;
import dev.rail8.runtime.copies.CopyRows.FileRow;
import dev.rail8.runtime.copies.CopyRows.ListKey;
import dev.rail8.runtime.copies.CopyRows.PoolRow;
import dev.rail8.runtime.copies.CopyRows.RateRow;
import dev.rail8.runtime.copies.CopyRows.Reader;
import dev.rail8.runtime.copies.CopyRows.Writer;
import dev.rail8.runtime.git.CopiesCache;
import dev.rail8.runtime.git.GitFailure;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * The copies over their rows and the node's object cache: the logic of {@link Copies} once, whatever keeps the rows. A change
 * reads what it needs from the cache first, on threads of its own and holding no row, then applies in one transaction with the
 * copy's row locked, checking again what it read; a head that moved meanwhile is 503 {@code busy}. An open and a save take the
 * person's rate row and then the pool's row last in their transaction and check the installation's limits there, exactly.
 */
final class RowCopies implements Copies, AutoCloseable {

    private static final Pattern REPOSITORY = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]{0,99}");
    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Duration HOUR = Duration.ofHours(1);
    /** What an answer spends on one entry beside its path and content: the names and the punctuation of its JSON. */
    private static final long ENTRY_BYTES = 128;
    /** The head trees a node keeps in memory. */
    private static final int TREES = 4;

    private final CopyRows rows;
    private final CopiesCache cache;
    private final CopiesLimits limits;
    private final Clock clock;
    private final Gate computing;
    private final Gate git;
    private final ExecutorService threads;
    private final Trees trees = new Trees();

    /**
     * @param rows the copies' rows
     * @param cache the node's object cache of the copies
     * @param limits the bounds
     * @param clock the node's clock
     * @param timer the node's timer, on which a wait for a computing thread or a git call ends
     */
    RowCopies(CopyRows rows, CopiesCache cache, CopiesLimits limits, Clock clock, Timer timer) {
        this.rows = Objects.requireNonNull(rows, "rows");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.limits = Objects.requireNonNull(limits, "limits");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.computing = new Gate(limits.computing(), limits.computingQueue(), limits.computingWait(), timer, "computing for working copies");
        this.git = new Gate(limits.gitCalls(), limits.gitQueue(), limits.gitWait(), timer, "calling the git host for working copies");
        AtomicInteger made = new AtomicInteger();
        ThreadFactory named = task -> {
            Thread thread = new Thread(task, "rail8-copies-compute-" + made.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.threads = Executors.newFixedThreadPool(limits.computing(), named);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T read(Caller caller, Query<T> query) throws CopyRefused {
        Objects.requireNonNull(caller, "caller");
        Objects.requireNonNull(query, "query");
        caller.require(query instanceof Query.All || query instanceof Query.Pool ? Action.COPY_LIST : Action.COPY_READ, PackageRef.ANY);
        return (T) switch (query) {
            case Query.All all -> list(caller, all);
            case Query.State state -> rows.read(r -> {
                origin(r);
                return state(r, readable(caller, existing(r, state.copy())));
            });
            case Query.Files files -> files(caller, files);
            case Query.File file -> file(caller, file);
            case Query.Texts texts -> texts(caller, texts);
            case Query.Pool pool -> rows.read(this::pool);
        };
    }

    @Override
    public Changed change(Caller caller, String remote, Change change) throws CopyRefused {
        Objects.requireNonNull(caller, "caller");
        Objects.requireNonNull(remote, "remote");
        Objects.requireNonNull(change, "change");
        Actor actor = caller.acting(Action.COPY_WRITE, PackageRef.ANY, remote);
        long user = caller.user().orElseThrow(() -> new IllegalStateException("a copy is changed by a person"));
        return switch (change) {
            case Change.Open open -> open(caller, actor, user, open.repository());
            case Change.Save save -> save(caller, user, save);
            case Change.Discard discard -> discard(caller, user, discard);
            case Change.Remove remove -> remove(caller, actor, user, remove);
        };
    }

    @Override
    public PoolState configure(Caller caller, String remote, PoolState.Setting setting) throws CopyRefused {
        Objects.requireNonNull(caller, "caller");
        Objects.requireNonNull(remote, "remote");
        Objects.requireNonNull(setting, "setting");
        Actor actor = caller.acting(Action.COPY_ADMINISTER, PackageRef.ANY, remote);
        long user = caller.user().orElseThrow(() -> new IllegalStateException("the copies' pool is set by a person"));
        if (!setting.base().equals(cache.base())) throw CopyRefused.invalid("base", "is not this node's RAIL8_GIT_BASE, " + cache.base());
        if (!setting.folder().equals(cache.folder())) throw CopyRefused.invalid("folder", "is not this node's RAIL8_GIT_PATH, " + cache.folder());
        if (!CopiesCache.isBranch(setting.branch())) {
            throw CopyRefused.invalid("branch", "a branch is named by its full name under refs/heads/ of at most 200 bytes");
        }
        return rows.write(w -> {
            Optional<PoolRow> was = w.lockPool();
            if (was.isPresent() && was.get().copies() > 0
                    && (!was.get().base().equals(setting.base()) || !was.get().folder().equals(setting.folder()))) {
                throw CopyRefused.poolInUse(was.get().copies());
            }
            Instant now = clock.instant();
            w.set(new PoolRow(setting.state(), setting.base(), setting.folder(), setting.branch(), user, actor.name(), now, 0, 0, now, 0, now, 0));
            w.audit(new Audit(actor, "copies.pool-set", "copies", new JsonObject().put("state", setting.state().id()).put("base", setting.base())
                    .put("folder", setting.folder()).put("branch", setting.branch()).put("remote", actor.remote())));
            return pool(w);
        });
    }

    /** Stops the computing threads: a request that still computes is answered 503 {@code busy}. */
    @Override
    public void close() {
        threads.shutdownNow();
    }

    // --- the pool

    @Override
    public Standing standing() throws CopyRefused {
        return rows.read(r -> r.pool().map(row -> !row.base().equals(cache.base()) || !row.folder().equals(cache.folder()) ? Standing.ORIGIN_DIFFERS
                : row.state() == PoolState.State.OPEN ? Standing.OPEN : Standing.CLOSED).orElse(Standing.OFF));
    }

    private PoolState pool(Reader r) {
        return new PoolState(r.pool().map(PoolRow::shown), cache.base(), cache.folder(), limits);
    }

    /** The pool's row when it names this node's base and folder: 404 {@code copies-off} without one, 409 {@code origin-differs}. */
    private PoolRow origin(Reader r) throws CopyRefused {
        return same(r.pool());
    }

    private PoolRow same(Optional<PoolRow> pool) throws CopyRefused {
        PoolRow row = pool.orElseThrow(CopyRefused::off);
        if (!row.base().equals(cache.base()) || !row.folder().equals(cache.folder())) throw CopyRefused.originDiffers(row.base(), row.folder());
        return row;
    }

    /** The pool's row, locked, when copies are open in it: 409 {@code copies-closed} when they are not. */
    private PoolRow open(Writer w) throws CopyRefused {
        PoolRow pool = same(w.lockPool());
        if (pool.state() != PoolState.State.OPEN) throw CopyRefused.closed();
        return pool;
    }

    // --- changes

    private Changed open(Caller caller, Actor actor, long user, String repository) throws CopyRefused {
        if (!REPOSITORY.matcher(repository).matches()) {
            throw CopyRefused.invalid("repository", "a repository's name is 1 to 100 letters, digits, '_', '.' or '-', not starting with '.' or '-'");
        }
        caller.require(Action.COPY_WRITE, packageOf(repository));
        record Before(PoolRow pool, Optional<CopyRow> mine) {}
        Before before = rows.read(r -> {
            PoolRow pool = origin(r);
            Optional<CopyRow> had = r.copyOf(repository, user);
            if (had.isEmpty()) {
                if (pool.state() != PoolState.State.OPEN) throw CopyRefused.closed();
                room(r, pool, user);
            }
            return new Before(pool, had);
        });
        if (before.mine().isPresent()) return rows.read(r -> Changed.of(state(r, existing(r, before.mine().get().id())), false));
        CopiesCache.Tip tip = fetchPackage(repository, before.pool().branch());
        return rows.write(w -> {
            w.lockRate(user, clock.instant());
            Optional<CopyRow> raced = w.copyOf(repository, user);
            if (raced.isPresent()) return Changed.of(state(w, raced.get()), false);
            PoolRow pool = open(w);
            if (!pool.branch().equals(tip.branch())) throw CopyRefused.busy("with a change of the copies' pool");
            room(w, pool, user);
            Instant now = clock.instant();
            long id = w.insert(new CopyRow(0, repository, user, actor.name(), false, tip.branch(), tip.commit(), tip.commit(), now, 0, 0, 0,
                    Optional.empty(), Optional.empty(), Optional.empty(), now, now));
            w.update(pool.counted(pool.copies() + 1, pool.bytes(), pool.minuteFrom(), pool.minuteBytes(), pool.hourFrom(), pool.hourBytes()));
            w.audit(new Audit(actor, "copy.open", subject(id), new JsonObject().put("repository", repository).put("branch", tip.branch())
                    .put("head", tip.commit()).put("remote", actor.remote())));
            return Changed.of(state(w, existing(w, id)), true);
        });
    }

    /** 409 {@code copies-full} when {@code user} keeps the most copies a person may, or the pool the most it may. */
    private void room(Reader r, PoolRow pool, long user) throws CopyRefused {
        if (r.copiesOf(user) >= limits.copiesOfPerson()) throw CopyRefused.copiesFull("copies of a person", limits.copiesOfPerson());
        if (pool.copies() >= limits.copiesOfPool()) throw CopyRefused.copiesFull("copies of the pool", limits.copiesOfPool());
    }

    /** Fetches the branch of a new copy and checks that its package folder holds {@code package.yaml}; leaves nothing when it does not. */
    private CopiesCache.Tip fetchPackage(String repository, String branch) throws CopyRefused {
        Optional<CopiesCache.Tip> fetched;
        try (Gate.Permit ignored = git.enter()) {
            fetched = calc(() -> {
                CopiesCache.Tip tip;
                try {
                    tip = cache.fetch(repository, Optional.of(branch));
                } catch (GitFailure failure) {
                    throw switch (failure.reason()) {
                        case NOT_FOUND, NOT_REACHABLE, HISTORY_INCOMPLETE, CREDENTIALS_REFUSED -> CopyRefused.noPackage(repository);
                        default -> refusal(failure);
                    };
                }
                try {
                    return cache.entry(repository, tip.commit(), "package.yaml").filter(e -> e.kind() == CopiesCache.Kind.FILE).map(e -> tip);
                } catch (CopiesCache.Unreadable unreadable) {
                    return Optional.empty();
                }
            });
        }
        if (fetched.isPresent()) return fetched.get();
        if (rows.read(r -> r.copies(Optional.of(repository), Optional.empty(), Optional.empty(), 1)).isEmpty()) cache.forget(repository);
        throw CopyRefused.noPackage(repository);
    }

    private Changed save(Caller caller, long user, Change.Save save) throws CopyRefused {
        long id = save.copy();
        String path = save.path();
        record Before(CopyRow row, boolean hadRow) {}
        Before before = rows.read(r -> {
            origin(r);
            CopyRow row = owned(caller, r, id, user);
            return new Before(row, !r.files(id, List.of(path)).isEmpty());
        });
        CopyRow seen = before.row();
        Tree head = before.hadRow() || CopiesCache.unsafePath(path).isPresent() ? null
                : tree(seen.repository(), seen.branch(), seen.head(), CopyRefused.baseGone(seen.head()));
        Optional<String> tag = save.content().isEmpty() ? Optional.empty() : Optional.of(calc(() -> save.content().get().tag()));
        long size = save.content().map(Content::size).orElse(0L);
        return rows.write(w -> {
            CopyRow row = locked(caller, w, id, user);
            if (!row.head().equals(seen.head())) throw CopyRefused.busy("with another change of this copy");
            Optional<FileRow> current = w.files(id, List.of(path)).stream().findFirst();
            if (current.isEmpty() && head == null && CopiesCache.unsafePath(path).isEmpty()) throw CopyRefused.busy("with another change of this copy");
            Optional<String> unsafe = CopiesCache.unsafePath(path);
            if (unsafe.isPresent()) throw CopyRefused.badPath(unsafe.get());
            Optional<CopiesCache.Entry> atHead = current.isPresent() ? Optional.empty() : Optional.ofNullable(head.entries().get(path));
            if (atHead.isPresent() && atHead.get().kind() != CopiesCache.Kind.FILE) throw CopyRefused.notAFile(path);
            Optional<String> now = current.isPresent() ? current.get().blob() : atHead.map(CopiesCache.Entry::id);
            if (tag.equals(now)) return saved(now, row);
            if (!now.equals(save.seen())) throw CopyRefused.changed(path, tagOf(now));
            if (tag.isPresent()) folders(w, id, path, current.isPresent(), head);
            Optional<String> base = current.isPresent() ? current.get().base() : now;
            boolean back = tag.equals(base);
            int paths = row.changed() - (current.isPresent() ? 1 : 0) + (back ? 0 : 1);
            long bytes = row.bytes() - current.map(FileRow::size).orElse(0L) + (back ? 0 : size);
            if (paths > row.changed() && paths > limits.changedPaths()) throw CopyRefused.copyFull("changed paths", limits.changedPaths());
            if (bytes > row.bytes() && bytes > limits.copyBytes()) throw CopyRefused.copyFull("bytes", limits.copyBytes());
            Instant at = clock.instant();
            RateRow rate = w.lockRate(user, at);
            PoolRow pool = open(w);
            long grown = bytes - row.bytes();
            if (grown > 0 && pool.bytes() + grown > limits.poolBytes()) throw CopyRefused.copiesFull("bytes", limits.poolBytes());
            boolean freshRate = !at.isBefore(rate.minuteFrom().plus(MINUTE));
            Instant rateFrom = freshRate ? at : rate.minuteFrom();
            int saves = (freshRate ? 0 : rate.saves()) + 1;
            long rateBytes = (freshRate ? 0 : rate.bytes()) + size;
            if (saves > limits.savesPerMinute()) throw CopyRefused.tooFast("saves a minute of a person", seconds(at, rateFrom.plus(MINUTE)));
            if (rateBytes > limits.bytesPerMinute()) throw CopyRefused.tooFast("bytes a minute of a person", seconds(at, rateFrom.plus(MINUTE)));
            boolean freshMinute = !at.isBefore(pool.minuteFrom().plus(MINUTE));
            Instant minuteFrom = freshMinute ? at : pool.minuteFrom();
            long minuteBytes = (freshMinute ? 0 : pool.minuteBytes()) + size;
            if (minuteBytes > limits.poolBytesPerMinute()) {
                throw CopyRefused.tooFast("bytes a minute of the pool", seconds(at, minuteFrom.plus(MINUTE)));
            }
            boolean freshHour = !at.isBefore(pool.hourFrom().plus(HOUR));
            Instant hourFrom = freshHour ? at : pool.hourFrom();
            long hourBytes = (freshHour ? 0 : pool.hourBytes()) + size;
            if (hourBytes > limits.poolBytesPerHour()) throw CopyRefused.tooFast("bytes an hour of the pool", seconds(at, hourFrom.plus(HOUR)));
            if (back) {
                if (current.isPresent()) w.delete(id, path);
            } else {
                w.put(id, path, save.content().map(Content::raw), tag, base);
            }
            CopyRow after = row.counted(paths, bytes, at);
            w.update(after);
            w.update(new RateRow(user, rateFrom, saves, rateBytes));
            w.update(pool.counted(pool.copies(), pool.bytes() + grown, minuteFrom, minuteBytes, hourFrom, hourBytes));
            return saved(tag, after);
        });
    }

    private static Changed saved(Optional<String> tag, CopyRow row) {
        return new Changed(Optional.empty(), false, Optional.of(new Changed.Saved(tag, row.rev(), row.changed(), row.bytes())));
    }

    /**
     * 422 {@code bad-path} when a file at {@code path} would make it, or a folder above it, a file and a folder at once at work.
     * A path with a row needs no head: while it has one, the rows alone keep that rule.
     */
    private static void folders(Reader r, long id, String path, boolean hadRow, Tree head) throws CopyRefused {
        List<String> above = above(path);
        Map<String, FileRow> rowsAbove = new HashMap<>();
        for (FileRow row : r.files(id, above)) rowsAbove.put(row.path(), row);
        for (String folder : above) {
            FileRow row = rowsAbove.get(folder);
            if (row != null ? row.blob().isPresent() : !hadRow && head.entries().containsKey(folder)) {
                throw CopyRefused.badPath(folder + " is a file, so it cannot hold " + path);
            }
        }
        List<FileRow> under = r.filesUnder(id, path + "/");
        if (under.stream().anyMatch(row -> row.blob().isPresent())) throw CopyRefused.badPath(path + " is a folder");
        if (!hadRow && head.folders().contains(path)) {
            long atHead = head.entries().keySet().stream().filter(p -> p.startsWith(path + "/")).count();
            if (under.size() < atHead) throw CopyRefused.badPath(path + " is a folder");
        }
    }

    private Changed discard(Caller caller, long user, Change.Discard discard) throws CopyRefused {
        long id = discard.copy();
        return rows.write(w -> {
            origin(w);
            CopyRow row = locked(caller, w, id, user);
            if (!row.head().equals(discard.head())) throw CopyRefused.changed("head", Map.of("head", row.head()));
            Map<String, FileRow> changed = new HashMap<>();
            for (FileRow file : w.files(id, discard.paths().stream().map(SeenPath::path).toList())) changed.put(file.path(), file);
            List<FileRow> taken = new ArrayList<>();
            for (SeenPath seen : discard.paths()) {
                FileRow file = changed.remove(seen.path());
                if (file == null) continue;
                if (!file.blob().equals(seen.tag())) throw CopyRefused.changed(seen.path(), tagOf(file.blob()));
                taken.add(file);
            }
            if (taken.isEmpty()) return Changed.of(state(w, row), false);
            Set<String> gone = new HashSet<>();
            taken.forEach(file -> gone.add(file.path()));
            for (FileRow file : taken) {
                if (file.blob().isPresent() || file.base().isEmpty()) continue;
                String path = file.path();
                for (FileRow above : w.files(id, above(path))) {
                    if (!gone.contains(above.path()) && above.blob().isPresent()) {
                        throw CopyRefused.badPath(path + " would come back under " + above.path() + ", which is a file");
                    }
                }
                for (FileRow under : w.filesUnder(id, path + "/")) {
                    if (!gone.contains(under.path()) && under.blob().isPresent()) {
                        throw CopyRefused.badPath(path + " would come back as a file while " + under.path() + " is under it");
                    }
                }
            }
            long bytes = row.bytes();
            for (FileRow file : taken) {
                w.delete(id, file.path());
                bytes -= file.size();
            }
            PoolRow pool = same(w.lockPool());
            w.update(row.counted(row.changed() - taken.size(), bytes, clock.instant()));
            w.update(pool.counted(pool.copies(), pool.bytes() - (row.bytes() - bytes), pool.minuteFrom(), pool.minuteBytes(), pool.hourFrom(),
                    pool.hourBytes()));
            return Changed.of(state(w, existing(w, id)), false);
        });
    }

    private Changed remove(Caller caller, Actor actor, long user, Change.Remove remove) throws CopyRefused {
        long id = remove.copy();
        return rows.write(w -> {
            origin(w);
            CopyRow row = locked(caller, w, id, user);
            Seen seen = remove.seen();
            if (!seen.owner().equals(row.owner()) || seen.rev() != row.rev()) throw CopyRefused.copyChanged(state(w, row));
            PoolRow pool = same(w.lockPool());
            w.remove(id);
            w.update(pool.counted(pool.copies() - 1, pool.bytes() - row.bytes(), pool.minuteFrom(), pool.minuteBytes(), pool.hourFrom(),
                    pool.hourBytes()));
            w.audit(new Audit(actor, "copy.remove", subject(id), new JsonObject().put("repository", row.repository()).put("owner", row.owner())
                    .put("head", row.head()).put("rev", row.rev()).put("changed", row.changed()).put("remote", actor.remote())));
            return new Changed(Optional.empty(), false, Optional.empty());
        });
    }

    // --- reads

    private CopyList list(Caller caller, Query.All all) throws CopyRefused {
        Optional<ListKey> after = all.after().isEmpty() ? Optional.empty() : Optional.of(listKey(all.after().get()));
        return rows.read(r -> {
            PoolRow pool = origin(r);
            List<CopyRow> found = new ArrayList<>();
            for (CopyRow row : r.copies(all.repository(), all.owner(), after, limits.copiesOfPool())) {
                if (caller.may(Action.COPY_LIST, packageOf(row.repository()))) found.add(row);
            }
            Map<Long, List<FileRow>> files = all.repository().isPresent() ? r.files(found.stream().map(CopyRow::id).toList()) : Map.of();
            List<CopyList.Item> items = new ArrayList<>();
            long bytes = 0;
            Optional<String> next = Optional.empty();
            CopyRow last = null;
            for (CopyRow row : found) {
                List<FileRow> mine = files.getOrDefault(row.id(), List.of());
                bytes += ENTRY_BYTES * 2 + utf8(row.repository()) + utf8(row.owner())
                        + mine.stream().mapToLong(f -> ENTRY_BYTES / 2 + utf8(f.path())).sum();
                if (bytes > limits.answerBytes() && last != null) {
                    next = Optional.of(cursor(last.repository(), last.owner(), Long.toString(last.id())));
                    break;
                }
                List<CopyState.FileChange> changes = mine.stream().map(f -> new CopyState.FileChange(f.path(), how(f), Optional.empty(), f.size())).toList();
                items.add(new CopyList.Item(state(row, changes), row.changed()));
                last = row;
            }
            Map<String, Long> sums = new TreeMap<>();
            r.bytesByRepository().forEach((repository, sum) -> {
                if (caller.may(Action.COPY_LIST, packageOf(repository))) sums.put(repository, sum);
            });
            return new CopyList(items, next, sums, pool.bytes(), pool.copies(), limits);
        });
    }

    private Listing files(Caller caller, Query.Files query) throws CopyRefused {
        Snapshot copy = snapshot(caller, query.copy());
        boolean work = query.rev() instanceof Rev.Work || query.against().filter(Rev.Work.class::isInstance).isPresent();
        current(copy, work ? query.at() : OptionalLong.empty());
        At commit = commit(copy, query.rev() instanceof Rev.Work ? new Rev.Head() : query.rev());
        Optional<String> from = Optional.empty();
        if (query.after().isPresent()) {
            String[] parts = part(query.after().get(), 3);
            long at;
            try {
                at = Long.parseLong(parts[0]);
            } catch (NumberFormatException e) {
                throw CopyRefused.invalid("after", "is not a cursor this API gave");
            }
            if (work ? at != copy.row().rev() : !parts[1].equals(commit.commit())) throw CopyRefused.moved(copy.row().rev());
            from = Optional.of(parts[2]);
        }
        TreeMap<String, Listing.Entry> at = entries(copy, query.rev(), commit);
        TreeMap<String, Listing.Entry> shown;
        if (query.against().isEmpty()) {
            shown = at;
        } else {
            Rev against = query.against().get();
            TreeMap<String, Listing.Entry> other = entries(copy, against, commit(copy, against instanceof Rev.Work ? new Rev.Head() : against));
            shown = new TreeMap<>();
            for (Listing.Entry entry : at.values()) {
                if (!entry.equals(other.get(entry.path()))) shown.put(entry.path(), entry);
            }
            for (Listing.Entry entry : other.values()) {
                if (!at.containsKey(entry.path())) shown.put(entry.path(), new Listing.Entry(entry.path(), Optional.empty(), Optional.empty(), 0));
            }
        }
        Collection<Listing.Entry> page = from.isEmpty() ? shown.values() : shown.tailMap(from.get(), false).values();
        List<Listing.Entry> entries = new ArrayList<>();
        long bytes = 0;
        for (Listing.Entry entry : page) {
            bytes += ENTRY_BYTES + utf8(entry.path());
            if (bytes > limits.answerBytes() && !entries.isEmpty()) {
                String last = entries.getLast().path();
                return new Listing(entries, Optional.of(cursor(Long.toString(copy.row().rev()), commit.commit(), last)), copy.row().rev(), commit.commit());
            }
            entries.add(entry);
        }
        return new Listing(entries, Optional.empty(), copy.row().rev(), commit.commit());
    }

    private FileRead file(Caller caller, Query.File query) throws CopyRefused {
        String path = safe(query.path());
        Snapshot copy = snapshot(caller, query.copy());
        boolean work = query.rev() instanceof Rev.Work;
        current(copy, work ? query.at() : OptionalLong.empty());
        long rev = copy.row().rev();
        Optional<FileRow> changed = work ? copy.files().stream().filter(f -> f.path().equals(path)).findFirst() : Optional.empty();
        if (changed.isPresent()) {
            if (changed.get().blob().isEmpty()) throw CopyRefused.noPath(path);
            return new FileRead(path, Content.wrap(contents(copy, List.of(path)).get(path)), rev, copy.row().head());
        }
        At commit = commit(copy, work ? new Rev.Head() : query.rev());
        CopiesCache.Entry entry = tree(copy.row(), commit).entries().get(path);
        if (entry == null) throw CopyRefused.noPath(path);
        if (entry.kind() != CopiesCache.Kind.FILE) throw CopyRefused.notAFile(path);
        return new FileRead(path, blobs(copy.row(), commit, List.of(entry)).get(path), rev, commit.commit());
    }

    private Contents texts(Caller caller, Query.Texts query) throws CopyRefused {
        for (String path : query.paths()) safe(path);
        Snapshot copy = snapshot(caller, query.copy());
        boolean work = query.rev() instanceof Rev.Work;
        current(copy, work ? query.at() : OptionalLong.empty());
        Map<String, FileRow> changed = new HashMap<>();
        if (work) copy.files().forEach(f -> changed.put(f.path(), f));
        At commit = commit(copy, work ? new Rev.Head() : query.rev());
        boolean needsTree = !work || query.paths().stream().anyMatch(p -> !changed.containsKey(p));
        Tree tree = needsTree ? tree(copy.row(), commit) : null;
        List<String> fromRows = new ArrayList<>();
        List<CopiesCache.Entry> fromTree = new ArrayList<>();
        List<String> order = new ArrayList<>();
        List<String> rest = new ArrayList<>();
        long bytes = 0;
        for (int i = 0; i < query.paths().size(); i++) {
            String path = query.paths().get(i);
            FileRow row = changed.get(path);
            CopiesCache.Entry entry = row == null && tree != null ? tree.entries().get(path) : null;
            long size;
            if (row != null) {
                if (row.blob().isEmpty()) continue;
                size = row.size();
            } else if (entry != null && entry.kind() == CopiesCache.Kind.FILE) {
                size = entry.size();
            } else {
                continue;
            }
            bytes += ENTRY_BYTES + utf8(path) + (size + 2) / 3 * 4;
            if (bytes > limits.answerBytes() && !order.isEmpty()) {
                rest.addAll(query.paths().subList(i, query.paths().size()));
                break;
            }
            order.add(path);
            if (row != null) fromRows.add(path);
            else fromTree.add(entry);
        }
        Map<String, Content> read = new HashMap<>();
        if (!fromRows.isEmpty()) contents(copy, fromRows).forEach((path, content) -> read.put(path, Content.wrap(content)));
        if (!fromTree.isEmpty()) read.putAll(blobs(copy.row(), commit, fromTree));
        List<Contents.File> files = order.stream().map(path -> new Contents.File(path, read.get(path))).toList();
        return new Contents(files, rest, copy.row().rev(), commit.commit());
    }

    /** 409 {@code moved} when the caller reads work at a revision the copy has left. */
    private static void current(Snapshot copy, OptionalLong at) throws CopyRefused {
        if (at.isPresent() && at.getAsLong() != copy.row().rev()) throw CopyRefused.moved(copy.row().rev());
    }

    /** The contents of changed {@code paths} of the copy, read at the snapshot's revision: 409 {@code moved} when it left it. */
    private Map<String, byte[]> contents(Snapshot copy, List<String> paths) throws CopyRefused {
        long id = copy.row().id();
        return rows.read(r -> {
            CopyRow now = existing(r, id);
            if (now.rev() != copy.row().rev()) throw CopyRefused.moved(now.rev());
            Map<String, byte[]> contents = r.contents(id, paths);
            if (contents.size() != paths.size()) throw new IllegalStateException("a changed file of copy " + id + " has no content at its revision");
            return contents;
        });
    }

    /** The entries of the package folder at {@code rev}, by path; {@code commit} is the commit it names, head for work. */
    private TreeMap<String, Listing.Entry> entries(Snapshot copy, Rev rev, At commit) throws CopyRefused {
        TreeMap<String, Listing.Entry> entries = new TreeMap<>();
        for (CopiesCache.Entry entry : tree(copy.row(), commit).entries().values()) entries.put(entry.path(), listed(entry));
        if (rev instanceof Rev.Work) {
            for (FileRow file : copy.files()) {
                if (file.blob().isPresent()) {
                    entries.put(file.path(), new Listing.Entry(file.path(), Optional.of(Listing.Kind.FILE), file.blob(), file.size()));
                } else {
                    entries.remove(file.path());
                }
            }
            if (entries.size() > CopiesCache.MAX_ENTRIES) throw CopyRefused.listingTooLong(CopiesCache.MAX_ENTRIES);
        }
        return entries;
    }

    private static Listing.Entry listed(CopiesCache.Entry entry) {
        Listing.Kind kind = switch (entry.kind()) {
            case FILE -> Listing.Kind.FILE;
            case LINK -> Listing.Kind.LINK;
            case SUBMODULE -> Listing.Kind.SUBMODULE;
            case FOLDER -> throw new IllegalStateException("a listing holds no folder");
        };
        return new Listing.Entry(entry.path(), Optional.of(kind), Optional.of(entry.id()), entry.size());
    }

    /** A commit a read is of, with the refusal when the node cannot get it. */
    private record At(String commit, CopyRefused gone) {}

    private At commit(Snapshot copy, Rev rev) throws CopyRefused {
        CopyRow row = copy.row();
        return switch (rev) {
            case Rev.Work work -> new At(row.head(), CopyRefused.baseGone(row.head()));
            case Rev.Head head -> new At(row.head(), CopyRefused.baseGone(row.head()));
            case Rev.Upstream upstream -> new At(row.upstream(), CopyRefused.baseGone(row.upstream()));
            case Rev.At at -> {
                String id = at.commit();
                if (!COMMIT.matcher(id).matches()) throw CopyRefused.invalid("rev", "a commit is named by its 40 hexadecimal digits");
                if (id.equals(row.head())) yield new At(id, CopyRefused.baseGone(id));
                if (id.equals(row.upstream())) yield new At(id, CopyRefused.baseGone(id));
                CopyRefused none = CopyRefused.noCommit(id);
                CopiesCache.History found = CopiesCache.History.NOT_IN;
                boolean limited = false;
                for (String tip : row.head().equals(row.upstream()) ? List.of(row.head()) : List.of(row.head(), row.upstream())) {
                    ensure(row, tip, none);
                    found = calc(() -> {
                        try {
                            return cache.inHistory(row.repository(), tip, id);
                        } catch (GitFailure failure) {
                            throw absent(failure) ? none : refusal(failure);
                        }
                    });
                    if (found == CopiesCache.History.IN) break;
                    if (found == CopiesCache.History.PAST_THE_LIMIT) limited = true;
                }
                if (found != CopiesCache.History.IN) throw limited ? CopyRefused.historyLimit(id, CopiesCache.MAX_WALK) : none;
                yield new At(id, none);
            }
        };
    }

    // --- the object cache, on threads of the copies' own

    /** The tree of {@code commit} of the copy's repository, filled into the cache when it lacks it. */
    private Tree tree(CopyRow row, At at) throws CopyRefused {
        return tree(row.repository(), row.branch(), at.commit(), at.gone());
    }

    private Tree tree(String repository, String branch, String commit, CopyRefused gone) throws CopyRefused {
        Tree known = trees.get(repository, commit);
        if (known != null) return known;
        for (int attempt = 1; ; attempt++) {
            ensure(repository, branch, commit, gone);
            try {
                Tree tree = compute(() -> Tree.of(cache.tree(repository, commit)));
                trees.put(repository, commit, tree);
                return tree;
            } catch (GitFailure failure) {
                // the cache dropped the repository between the fill and the read: once more, then the commit is not there
                if (!absent(failure)) throw refusal(failure);
                if (attempt == 2) throw gone;
            } catch (CopiesCache.Unreadable unreadable) {
                switch (unreadable.why()) {
                    case TOO_MANY_ENTRIES -> throw CopyRefused.listingTooLong(CopiesCache.MAX_ENTRIES);
                    case NOT_UTF8 -> throw CopyRefused.badPath("a file name at " + commit + " is not UTF-8");
                    case TOO_LARGE -> throw new IllegalStateException("a tree reads no blob", unreadable);
                    case NO_FOLDER -> {
                        // a commit of the history from before the package was there: the folder is empty
                        Tree empty = Tree.of(List.of());
                        trees.put(repository, commit, empty);
                        return empty;
                    }
                }
            }
        }
    }

    private void ensure(CopyRow row, String commit, CopyRefused gone) throws CopyRefused {
        ensure(row.repository(), row.branch(), commit, gone);
    }

    /** Makes the cache hold {@code commit}, fetching the copy's branch when it lacks it; {@code gone} when the branch did not bring it. */
    private void ensure(String repository, String branch, String commit, CopyRefused gone) throws CopyRefused {
        if (cache.holds(repository, commit)) return;
        try (Gate.Permit ignored = git.enter()) {
            compute(() -> {
                cache.fill(repository, branch, commit);
                return null;
            });
        } catch (GitFailure failure) {
            throw absent(failure) ? gone : refusal(failure);
        }
    }

    /** The contents of {@code files} at {@code at}, each a file of at most {@link Content#MAX_BYTES}. */
    private Map<String, Content> blobs(CopyRow row, At at, List<CopiesCache.Entry> files) throws CopyRefused {
        for (int attempt = 1; ; attempt++) {
            try {
                return compute(() -> {
                    Map<String, Content> read = new HashMap<>();
                    for (CopiesCache.Entry file : files) {
                        try {
                            read.put(file.path(), Content.wrap(cache.blob(row.repository(), file.id())));
                        } catch (CopiesCache.Unreadable tooLarge) {
                            throw CopyRefused.tooLarge(Content.MAX_BYTES);
                        }
                    }
                    return read;
                });
            } catch (GitFailure failure) {
                if (!absent(failure)) throw refusal(failure);
                if (attempt == 2) throw at.gone();
                ensure(row, at.commit(), at.gone());
            }
        }
    }

    /** Work that computes: JGit, hashing, a tree walk. */
    @FunctionalInterface
    private interface Computation<T> {
        T run() throws CopyRefused, GitFailure;
    }

    /** {@code work} on one of the copies' computing threads, after waiting at most the bound for one. */
    private <T> T compute(Computation<T> work) throws CopyRefused, GitFailure {
        try (Gate.Permit ignored = computing.enter()) {
            Future<T> running;
            try {
                running = threads.submit(work::run);
            } catch (RejectedExecutionException stopping) {
                throw CopyRefused.busy("stopping");
            }
            try {
                return running.get();
            } catch (ExecutionException e) {
                switch (e.getCause()) {
                    case CopyRefused refused -> throw refused;
                    case GitFailure failure -> throw failure;
                    case RuntimeException failure -> throw failure;
                    case Error failure -> throw failure;
                    default -> throw new IllegalStateException(e.getCause());
                }
            } catch (InterruptedException e) {
                running.cancel(true);
                Thread.currentThread().interrupt();
                throw CopyRefused.busy("stopping");
            }
        }
    }

    /** {@link #compute}, with a failure of git that {@code work} did not answer itself refused as such. */
    private <T> T calc(Computation<T> work) throws CopyRefused {
        try {
            return compute(work);
        } catch (GitFailure failure) {
            throw refusal(failure);
        }
    }

    /** Whether a failure of the cache means the commit or object is not there, rather than that git failed. */
    private static boolean absent(GitFailure failure) {
        return switch (failure.reason()) {
            case NOT_FOUND, NOT_REACHABLE, HISTORY_INCOMPLETE -> true;
            default -> false;
        };
    }

    /** The fixed refusal of a failure of git: never the transport's own words. */
    private static CopyRefused refusal(GitFailure failure) {
        return switch (failure.reason()) {
            case TIMED_OUT -> CopyRefused.gitTimedOut();
            case CACHE_FULL -> CopyRefused.gitFailed("the copies' git cache is full (RAIL8_COPIES_CACHE_MAX_BYTES)");
            case CREDENTIALS_REFUSED -> CopyRefused.gitFailed("the git host refused the pool's read credentials (rail8.git)");
            case CREDENTIALS_UNREADABLE -> CopyRefused.gitFailed("the secret store's rail8.git is unreadable on this node");
            case NOT_FOUND, NOT_REACHABLE, HISTORY_INCOMPLETE -> CopyRefused.gitFailed("the git host does not have what the copy needs");
            case TRANSPORT_FAILED -> CopyRefused.gitFailed("the git host could not be reached");
        };
    }

    // --- rows

    /** A copy's row with its changed paths, read from one snapshot. */
    private record Snapshot(CopyRow row, List<FileRow> files) {}

    private Snapshot snapshot(Caller caller, long id) throws CopyRefused {
        return rows.read(r -> {
            origin(r);
            CopyRow row = readable(caller, existing(r, id));
            return new Snapshot(row, r.files(id));
        });
    }

    private static CopyRow existing(Reader r, long id) throws CopyRefused {
        return r.copy(id).orElseThrow(() -> CopyRefused.noCopy(id));
    }

    /** {@code row} when the caller may read its package. */
    private static CopyRow readable(Caller caller, CopyRow row) {
        caller.require(Action.COPY_READ, packageOf(row.repository()));
        return row;
    }

    private static CopyRow owned(Caller caller, Reader r, long id, long user) throws CopyRefused {
        CopyRow row = existing(r, id);
        caller.require(Action.COPY_WRITE, packageOf(row.repository()));
        if (row.ownerId() != user) throw CopyRefused.notOwner(id);
        return row;
    }

    private static CopyRow locked(Caller caller, Writer w, long id, long user) throws CopyRefused {
        CopyRow row = w.lock(id).orElseThrow(() -> CopyRefused.noCopy(id));
        caller.require(Action.COPY_WRITE, packageOf(row.repository()));
        if (row.ownerId() != user) throw CopyRefused.notOwner(id);
        return row;
    }

    /** The package of a repository: its permission is asked with the repository's name. */
    private static PackageRef packageOf(String repository) {
        return new PackageRef(Optional.of(repository));
    }

    private CopyState state(Reader r, CopyRow row) {
        return state(row, r.files(row.id()).stream().map(f -> new CopyState.FileChange(f.path(), how(f), f.blob(), f.size())).toList());
    }

    private CopyState state(CopyRow row, List<CopyState.FileChange> changes) {
        Instant now = clock.instant();
        Optional<CopyState.Handed> handed = row.handedAt().map(at -> new CopyState.Handed(row.handedFrom().orElse(""), row.handedBy().orElse(""), at));
        return new CopyState(row.id(), row.repository(), row.owner(), row.ownerBlocked(), row.branch(), row.head(), row.upstream(), row.fetchedAt(),
                row.rev(), row.head().equals(row.upstream()) ? OptionalInt.of(0) : OptionalInt.empty(), row.bytes(),
                !now.isBefore(row.touchedAt().plus(CopyState.IDLE_AFTER)), row.touchedAt(), handed, changes);
    }

    private static CopyState.How how(FileRow file) {
        if (file.blob().isEmpty()) return CopyState.How.DELETED;
        return file.base().isEmpty() ? CopyState.How.ADDED : CopyState.How.MODIFIED;
    }

    // --- small things

    private static String subject(long id) {
        return "copy/" + id;
    }

    private static Map<String, Object> tagOf(Optional<String> tag) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("tag", tag.orElse(null));
        return values;
    }

    private static String safe(String path) throws CopyRefused {
        Optional<String> unsafe = CopiesCache.unsafePath(path);
        if (unsafe.isPresent()) throw CopyRefused.badPath(unsafe.get());
        return path;
    }

    /** The folders above {@code path}: {@code a} and {@code a/b} for {@code a/b/c}. */
    private static List<String> above(String path) {
        List<String> folders = new ArrayList<>();
        for (int at = path.indexOf('/'); at >= 0; at = path.indexOf('/', at + 1)) folders.add(path.substring(0, at));
        return folders;
    }

    private static long utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    /** An opaque cursor of {@code parts}: base64url of them, one a line. */
    private static String cursor(String... parts) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(String.join("\n", parts).getBytes(StandardCharsets.UTF_8));
    }

    /** The {@code count} parts of a cursor, the last one holding the rest; 422 when it is not one this API gave. */
    private static String[] part(String cursor, int count) throws CopyRefused {
        String text;
        try {
            text = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw CopyRefused.invalid("after", "is not a cursor this API gave");
        }
        String[] parts = text.split("\n", count);
        if (parts.length != count) throw CopyRefused.invalid("after", "is not a cursor this API gave");
        return parts;
    }

    /** The copy a page of the list ended at: its repository, its owner's name and its id, the owner's name in the middle. */
    private static ListKey listKey(String cursor) throws CopyRefused {
        String[] parts = part(cursor, 2);
        int last = parts[1].lastIndexOf('\n');
        if (last < 0) throw CopyRefused.invalid("after", "is not a cursor this API gave");
        try {
            return new ListKey(parts[0], parts[1].substring(0, last), Long.parseLong(parts[1].substring(last + 1)));
        } catch (NumberFormatException e) {
            throw CopyRefused.invalid("after", "is not a cursor this API gave");
        }
    }

    /** The whole seconds from {@code now} to {@code until}, at least 1. */
    private static long seconds(Instant now, Instant until) {
        long millis = Duration.between(now, until).toMillis();
        return Math.max(1, (millis + 999) / 1000);
    }

    /**
     * The entries of a commit's package folder, by path, and the folders that hold them.
     *
     * @param entries every file, link and submodule
     * @param folders every folder above an entry
     */
    private record Tree(Map<String, CopiesCache.Entry> entries, Set<String> folders) {
        static Tree of(Collection<CopiesCache.Entry> listed) {
            Map<String, CopiesCache.Entry> entries = new HashMap<>();
            Set<String> folders = new HashSet<>();
            for (CopiesCache.Entry entry : listed) {
                entries.put(entry.path(), entry);
                folders.addAll(above(entry.path()));
            }
            return new Tree(Map.copyOf(entries), Set.copyOf(folders));
        }
    }

    /** The trees the node read last, a few of them, by repository and commit. */
    private static final class Trees {
        private final ReentrantLock lock = new ReentrantLock();
        private final LinkedHashMap<String, Tree> recent = new LinkedHashMap<>(TREES, 0.75f, true);

        Tree get(String repository, String commit) {
            lock.lock();
            try {
                return recent.get(repository + "@" + commit);
            } finally {
                lock.unlock();
            }
        }

        void put(String repository, String commit, Tree tree) {
            lock.lock();
            try {
                recent.put(repository + "@" + commit, tree);
                while (recent.size() > TREES) recent.remove(recent.keySet().iterator().next());
            } finally {
                lock.unlock();
            }
        }
    }
}
