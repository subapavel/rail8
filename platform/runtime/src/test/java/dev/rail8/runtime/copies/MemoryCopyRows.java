package dev.rail8.runtime.copies;

import io.vertx.core.json.JsonObject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The copies' rows as maps under one lock: a write works on a copy of them and replaces them only when it returns, so nothing of a
 * refused change is seen. The users a copy names are registered by the test.
 */
final class MemoryCopyRows implements CopyRows {

    /** Paths in the order Postgres sorts them under {@code collate "C"}: by code point. */
    static final Comparator<String> CODE_POINTS = (a, b) -> {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int x = a.codePointAt(i);
            int y = b.codePointAt(j);
            if (x != y) return Integer.compare(x, y);
            i += Character.charCount(x);
            j += Character.charCount(y);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    };

    private record User(String name, boolean blocked) {}

    private record Stored(byte[] content, Optional<String> blob, Optional<String> base) {}

    private record Tables(TreeMap<Long, CopyRow> copies, Map<Long, TreeMap<String, Stored>> files, Optional<PoolRow> pool,
                          Map<Long, RateRow> rates, List<JsonObject> audit, long next) {
        Tables copy() {
            Map<Long, TreeMap<String, Stored>> files = new HashMap<>();
            this.files.forEach((id, rows) -> files.put(id, new TreeMap<>(rows)));
            return new Tables(new TreeMap<>(copies), files, pool, new HashMap<>(rates), new ArrayList<>(audit), next);
        }

        Tables with(Optional<PoolRow> pool, long next) {
            return new Tables(copies, files, pool, rates, audit, next);
        }
    }

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<Long, User> users = new HashMap<>();
    private final java.util.function.Supplier<Instant> clock;
    private Tables tables = new Tables(new TreeMap<>(), new HashMap<>(), Optional.empty(), new HashMap<>(), new ArrayList<>(), 1);
    private long nextUser = 1;

    MemoryCopyRows(java.util.function.Supplier<Instant> clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** A new user's id. */
    long user(String name) {
        lock.lock();
        try {
            long id = nextUser++;
            users.put(id, new User(name, false));
            return id;
        } finally {
            lock.unlock();
        }
    }

    void block(long id) {
        lock.lock();
        try {
            users.put(id, new User(users.get(id).name(), true));
        } finally {
            lock.unlock();
        }
    }

    /** The audit rows, oldest first. */
    List<JsonObject> audit() {
        lock.lock();
        try {
            return List.copyOf(tables.audit());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public <T> T read(Work<Reader, T> work) throws CopyRefused {
        lock.lock();
        try {
            return work.run(new Statements(tables));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public <T> T write(Work<Writer, T> work) throws CopyRefused {
        lock.lock();
        try {
            Statements statements = new Statements(tables.copy());
            T result = work.run(statements);
            tables = statements.tables;
            return result;
        } finally {
            lock.unlock();
        }
    }

    /** The installation's pool row as a test sets it beside the seam, and the rate row of each person. */
    Optional<PoolRow> pool() {
        lock.lock();
        try {
            return tables.pool();
        } finally {
            lock.unlock();
        }
    }

    Map<Long, RateRow> rates() {
        lock.lock();
        try {
            return Map.copyOf(tables.rates());
        } finally {
            lock.unlock();
        }
    }

    private final class Statements implements Writer {

        Tables tables;

        Statements(Tables tables) {
            this.tables = tables;
        }

        /** The row as it reads now: with its owner's name and block. */
        private CopyRow named(CopyRow row) {
            User owner = users.get(row.ownerId());
            return new CopyRow(row.id(), row.repository(), row.ownerId(), owner.name(), owner.blocked(), row.branch(), row.head(), row.upstream(),
                    row.fetchedAt(), row.rev(), row.changed(), row.bytes(), row.handedFrom(), row.handedBy(), row.handedAt(), row.createdAt(),
                    row.touchedAt());
        }

        private TreeMap<String, Stored> of(long copy) {
            return tables.files().getOrDefault(copy, new TreeMap<>());
        }

        private static FileRow row(String path, Stored stored) {
            return new FileRow(path, stored.blob(), stored.base(), stored.content() == null ? 0 : stored.content().length);
        }

        private List<FileRow> sorted(Map<String, Stored> files) {
            return files.entrySet().stream().sorted(Map.Entry.comparingByKey(CODE_POINTS)).map(e -> row(e.getKey(), e.getValue())).toList();
        }

        private PoolRow named(PoolRow row) {
            return new PoolRow(row.state(), row.base(), row.folder(), row.branch(), row.setBy(), users.get(row.setBy()).name(), row.setAt(),
                    row.copies(), row.bytes(), row.minuteFrom(), row.minuteBytes(), row.hourFrom(), row.hourBytes());
        }

        @Override
        public Optional<PoolRow> pool() {
            return tables.pool().map(this::named);
        }

        @Override
        public Optional<CopyRow> copy(long id) {
            return Optional.ofNullable(tables.copies().get(id)).map(this::named);
        }

        @Override
        public Optional<CopyRow> copyOf(String repository, long owner) {
            return tables.copies().values().stream().filter(c -> c.repository().equals(repository) && c.ownerId() == owner).findFirst().map(this::named);
        }

        @Override
        public List<CopyRow> copies(Optional<String> repository, Optional<String> owner, Optional<ListKey> after, int limit) {
            Comparator<ListKey> order = Comparator.comparing(ListKey::repository, CODE_POINTS).thenComparing(ListKey::owner, CODE_POINTS)
                    .thenComparingLong(ListKey::id);
            return tables.copies().values().stream().map(this::named)
                    .filter(c -> repository.map(c.repository()::equals).orElse(true) && owner.map(c.owner()::equals).orElse(true))
                    .filter(c -> after.map(key -> order.compare(new ListKey(c.repository(), c.owner(), c.id()), key) > 0).orElse(true))
                    .sorted(Comparator.comparing(CopyRow::repository, CODE_POINTS).thenComparing(CopyRow::owner, CODE_POINTS).thenComparingLong(CopyRow::id))
                    .limit(limit).toList();
        }

        @Override
        public Map<String, Long> bytesByRepository() {
            Map<String, Long> bytes = new HashMap<>();
            tables.copies().values().forEach(c -> bytes.merge(c.repository(), c.bytes(), Long::sum));
            return bytes;
        }

        @Override
        public List<FileRow> files(long copy) {
            return sorted(of(copy));
        }

        @Override
        public Map<Long, List<FileRow>> files(Collection<Long> copies) {
            Map<Long, List<FileRow>> files = new LinkedHashMap<>();
            for (long copy : copies) {
                List<FileRow> rows = files(copy);
                if (!rows.isEmpty()) files.put(copy, rows);
            }
            return files;
        }

        @Override
        public List<FileRow> files(long copy, Collection<String> paths) {
            Map<String, Stored> found = new HashMap<>();
            for (String path : paths) {
                Stored stored = of(copy).get(path);
                if (stored != null) found.put(path, stored);
            }
            return sorted(found);
        }

        @Override
        public List<FileRow> filesUnder(long copy, String prefix) {
            Map<String, Stored> found = new HashMap<>();
            of(copy).forEach((path, stored) -> {
                if (path.startsWith(prefix)) found.put(path, stored);
            });
            return sorted(found);
        }

        @Override
        public Map<String, byte[]> contents(long copy, Collection<String> paths) {
            Map<String, byte[]> contents = new HashMap<>();
            for (String path : paths) {
                Stored stored = of(copy).get(path);
                if (stored != null && stored.content() != null) contents.put(path, stored.content().clone());
            }
            return contents;
        }

        @Override
        public int copiesOf(long owner) {
            return (int) tables.copies().values().stream().filter(c -> c.ownerId() == owner).count();
        }

        @Override
        public Optional<CopyRow> lock(long id) {
            return copy(id);
        }

        @Override
        public RateRow lockRate(long owner, Instant now) {
            return tables.rates().computeIfAbsent(owner, id -> new RateRow(id, now, 0, 0));
        }

        @Override
        public Optional<PoolRow> lockPool() {
            return pool();
        }

        @Override
        public long insert(CopyRow row) {
            long id = tables.next();
            tables = tables.with(tables.pool(), id + 1);
            tables.copies().put(id, new CopyRow(id, row.repository(), row.ownerId(), row.owner(), false, row.branch(), row.head(), row.upstream(),
                    row.fetchedAt(), row.rev(), row.changed(), row.bytes(), row.handedFrom(), row.handedBy(), row.handedAt(), row.createdAt(),
                    row.touchedAt()));
            return id;
        }

        @Override
        public void put(long copy, String path, Optional<byte[]> content, Optional<String> blob, Optional<String> base) {
            if (content.isPresent() != blob.isPresent() || blob.equals(base)) throw new IllegalStateException("a row the table refuses: " + path);
            tables.files().computeIfAbsent(copy, id -> new TreeMap<>()).put(path, new Stored(content.map(byte[]::clone).orElse(null), blob, base));
        }

        @Override
        public void delete(long copy, String path) {
            TreeMap<String, Stored> files = tables.files().get(copy);
            if (files != null) files.remove(path);
        }

        @Override
        public void update(CopyRow row) {
            if (row.changed() < 0 || row.changed() > 1000 || row.bytes() < 0 || row.bytes() > 32L << 20) {
                throw new IllegalStateException("a row the table refuses: " + row);
            }
            CopyRow was = tables.copies().get(row.id());
            tables.copies().put(row.id(), new CopyRow(was.id(), was.repository(), was.ownerId(), was.owner(), was.ownerBlocked(), was.branch(),
                    was.head(), was.upstream(), was.fetchedAt(), row.rev(), row.changed(), row.bytes(), was.handedFrom(), was.handedBy(),
                    was.handedAt(), was.createdAt(), row.touchedAt()));
        }

        @Override
        public void update(RateRow row) {
            tables.rates().put(row.ownerId(), row);
        }

        @Override
        public void update(PoolRow row) {
            if (row.copies() < 0 || row.copies() > 1000 || row.bytes() < 0) throw new IllegalStateException("a row the table refuses: " + row);
            PoolRow was = tables.pool().orElseThrow();
            tables = tables.with(Optional.of(was.counted(row.copies(), row.bytes(), row.minuteFrom(), row.minuteBytes(), row.hourFrom(),
                    row.hourBytes())), tables.next());
        }

        @Override
        public void set(PoolRow row) {
            PoolRow was = tables.pool().orElse(row.counted(0, 0, row.setAt(), 0, row.setAt(), 0));
            tables = tables.with(Optional.of(new PoolRow(row.state(), row.base(), row.folder(), row.branch(), row.setBy(), row.setByName(),
                    row.setAt(), was.copies(), was.bytes(), was.minuteFrom(), was.minuteBytes(), was.hourFrom(), was.hourBytes())), tables.next());
        }

        @Override
        public void remove(long copy) {
            tables.copies().remove(copy);
            tables.files().remove(copy);
        }

        @Override
        public void audit(Audit row) {
            tables.audit().add(new JsonObject().put("at", clock.get().toString()).put("actor", row.actor().name()).put("action", row.action())
                    .put("subject", row.subject()).put("detail", row.detail()).put("user", row.actor().userOrNull()).put("via", row.actor().via())
                    .put("credential", row.actor().credential().orElse(null)));
        }
    }
}
