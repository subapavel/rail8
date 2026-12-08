package dev.rail8.runtime.feed;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The feed's ClickHouse in memory: keeps rows by table, drops an insert whose token it saw among the last {@link #window} tokens
 * and keeps copies beyond that, as ClickHouse's deduplication window does. It can be told to refuse every insert, to hang (the
 * insert's future completes only when the test releases it), or to store the rows and then answer a failure, as a node that
 * crashed after ClickHouse took the batch sees it. As ClickHouse does, it refuses a line that is not a JSON object, and a row the
 * test names, with an exception code of {@link TargetFailure#REFUSING} and the row's number; fails an insert into a table no
 * statement created; and runs the two mutations the feed sends, deleting the rows above a {@code tx} and zeroing {@code tx}.
 */
final class FakeFeedTarget implements FeedTarget {

    enum Mode { OK, REFUSE, HANG, FAIL_AFTER_APPLIED, WRONG_PASSWORD }

    private static final Pattern CREATE = Pattern.compile("(?is)create table if not exists ([a-z_][a-z0-9_]*)\\b.*");
    private static final Pattern DELETE = Pattern.compile("(?is)alter table ([a-z_][a-z0-9_]*) delete where tx > (\\d+)");
    private static final Pattern ZERO = Pattern.compile("(?is)alter table ([a-z_][a-z0-9_]*) update tx = 0 where tx > 0");

    /** One call of {@link #insert}: what it carried and whether it stored rows. */
    record Insert(String table, String token, List<String> lines, boolean stored) {}

    private final int window;
    private volatile Mode mode = Mode.OK;
    private volatile boolean schemaDown;
    private final List<Insert> inserts = new ArrayList<>();
    private final Map<String, List<JsonObject>> tables = new LinkedHashMap<>();
    private final ArrayDeque<String> tokens = new ArrayDeque<>();
    private final List<Hung> hung = new ArrayList<>();
    private final List<String> applied = new ArrayList<>();
    private final Set<String> created = new java.util.HashSet<>(Set.of("schema_version"));
    private final List<String> mutations = new ArrayList<>();
    private volatile Predicate<JsonObject> refusing = row -> false;
    private volatile Consumer<Insert> after = insert -> { };
    private volatile Consumer<String> afterApplied = statement -> { };
    private int version;

    FakeFeedTarget(int window) {
        this.window = window;
    }

    FakeFeedTarget() {
        this(1000);
    }

    void mode(Mode mode) {
        this.mode = mode;
    }

    /** While {@code down}, reading and applying the schema fail as a refused connection does; inserts follow {@link #mode}. */
    void schemaDown(boolean down) {
        this.schemaDown = down;
    }

    /** From now on {@code then} sees each insert the target took (not one refused or for a missing table), after it was recorded. */
    void after(Consumer<Insert> then) {
        this.after = then;
    }

    /** From now on {@code then} sees each statement {@link #apply} ran, after it ran. */
    void afterApplied(Consumer<String> then) {
        this.afterApplied = then;
    }

    /** From now on an insert that holds a row {@code which} accepts is refused as a row of the wrong type. */
    void refuse(Predicate<JsonObject> which) {
        this.refusing = which;
    }

    @Override public synchronized Future<Void> insert(String table, String token, Buffer rows) {
        List<String> lines = rows.toString(StandardCharsets.UTF_8).lines().toList();
        Mode now = mode;
        if (now == Mode.WRONG_PASSWORD) return wrongPassword();
        if (!created.contains(table)) {
            inserts.add(new Insert(table, token, lines, false));
            return Future.failedFuture(new TargetFailure("ClickHouse answered 404 with exception code 60: Unknown table " + table, 60));
        }
        for (int i = 0; i < lines.size(); i++) {
            JsonObject row;
            try {
                row = new JsonObject(lines.get(i));
            } catch (RuntimeException notJson) {
                inserts.add(new Insert(table, token, lines, false));
                return Future.failedFuture(new TargetFailure("ClickHouse answered 400 with exception code 27: Cannot parse input: expected '{': (at row " + (i + 1) + ")", 27));
            }
            if (refusing.test(row)) {
                inserts.add(new Insert(table, token, lines, false));
                return Future.failedFuture(new TargetFailure("ClickHouse answered 400 with exception code 53: Type mismatch: (at row " + (i + 1) + ")", 53));
            }
        }
        boolean stored = (now == Mode.OK || now == Mode.FAIL_AFTER_APPLIED) && store(table, token, lines);
        Insert done = new Insert(table, token, lines, stored);
        inserts.add(done);
        after.accept(done);
        return switch (now) {
            case OK -> Future.succeededFuture();
            case REFUSE -> Future.failedFuture(new TargetFailure("ClickHouse did not answer: connection refused", 0));
            case FAIL_AFTER_APPLIED -> Future.failedFuture(new TargetFailure("ClickHouse did not answer: the connection broke", 0));
            case HANG -> {
                Hung h = new Hung(Promise.promise(), table, token, lines);
                hung.add(h);
                yield h.answer().future();
            }
            case WRONG_PASSWORD -> wrongPassword();
        };
    }

    private boolean store(String table, String token, List<String> lines) {
        if (tokens.contains(token)) return false;
        tokens.addLast(token);
        if (tokens.size() > window) tokens.removeFirst();
        List<JsonObject> rows = tables.computeIfAbsent(table, t -> new ArrayList<>());
        lines.forEach(l -> rows.add(new JsonObject(l)));
        return true;
    }

    private record Hung(Promise<Void> answer, String table, String token, List<String> lines) {}

    /** Answers every insert that hangs now: stores its rows and succeeds, or fails as a time-out does. */
    synchronized void releaseHung(boolean succeed) {
        for (Hung h : hung) {
            if (succeed) {
                store(h.table(), h.token(), h.lines());
                h.answer().tryComplete();
            } else {
                h.answer().tryFail(new TargetFailure("ClickHouse did not answer within the time-out", 0));
            }
        }
        hung.clear();
    }

    synchronized int hanging() {
        return hung.size();
    }

    @Override public synchronized Future<Void> apply(List<String> statements) {
        if (schemaDown) return Future.failedFuture(new TargetFailure("ClickHouse did not answer: connection refused", 0));
        if (mode == Mode.WRONG_PASSWORD) return wrongPassword();
        for (String s : statements) {
            applied.add(s);
            Matcher create = CREATE.matcher(s.strip());
            Matcher delete = DELETE.matcher(s.strip());
            Matcher zero = ZERO.matcher(s.strip());
            if (create.matches()) {
                created.add(create.group(1));
            } else if (delete.matches()) {
                long above = Long.parseLong(delete.group(2));
                mutate(s, delete.group(1), row -> row.getLong("tx") > above, rows -> rows.removeIf(row -> row.getLong("tx") > above));
            } else if (zero.matches()) {
                mutate(s, zero.group(1), row -> row.getLong("tx") > 0, rows -> rows.forEach(row -> { if (row.getLong("tx") > 0) row.put("tx", 0L); }));
            } else if (s.startsWith("insert into schema_version values (")) {
                version = Integer.parseInt(s.replaceAll("\\D*(\\d+).*", "$1"));
            }
            afterApplied.accept(s);
        }
        return Future.succeededFuture();
    }

    /** Submits {@code statement} only when a row of {@code table} {@code matches}, and then runs it at once. */
    private void mutate(String statement, String table, Predicate<JsonObject> matches, java.util.function.Consumer<List<JsonObject>> run) {
        List<JsonObject> rows = tables.getOrDefault(table, new ArrayList<>());
        if (rows.stream().noneMatch(matches)) return;
        mutations.add(statement);
        run.accept(rows);
    }

    @Override public synchronized Future<Integer> schemaVersion() {
        if (schemaDown) return Future.failedFuture(new TargetFailure("ClickHouse did not answer: connection refused", 0));
        if (mode == Mode.WRONG_PASSWORD) return wrongPassword();
        return Future.succeededFuture(version);
    }

    @Override public synchronized Future<Long> maxTx(String table) {
        if (mode == Mode.WRONG_PASSWORD) return wrongPassword();
        return Future.succeededFuture(tables.getOrDefault(table, List.of()).stream().mapToLong(r -> r.getLong("tx")).max().orElse(0));
    }

    private static <T> Future<T> wrongPassword() {
        return Future.failedFuture(new TargetFailure("ClickHouse answered 516 with exception code 516: Authentication failed", 516));
    }

    /** The mutations submitted, in order. */
    synchronized List<String> mutations() {
        return List.copyOf(mutations);
    }

    synchronized List<Insert> inserts() {
        return List.copyOf(inserts);
    }

    synchronized List<JsonObject> rows(String table) {
        return List.copyOf(tables.getOrDefault(table, List.of()));
    }

    synchronized List<String> applied() {
        return List.copyOf(applied);
    }
}
