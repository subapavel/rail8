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

/**
 * The feed's ClickHouse in memory: keeps rows by table, drops an insert whose token it saw among the last {@link #window} tokens
 * and keeps copies beyond that, as ClickHouse's deduplication window does. It can be told to refuse every insert, to hang (the
 * insert's future completes only when the test releases it), or to store the rows and then answer a failure, as a node that
 * crashed after ClickHouse took the batch sees it.
 */
final class FakeFeedTarget implements FeedTarget {

    enum Mode { OK, REFUSE, HANG, FAIL_AFTER_APPLIED }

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

    @Override public synchronized Future<Void> insert(String table, String token, Buffer rows) {
        List<String> lines = rows.toString(StandardCharsets.UTF_8).lines().toList();
        Mode now = mode;
        boolean stored = (now == Mode.OK || now == Mode.FAIL_AFTER_APPLIED) && store(table, token, lines);
        inserts.add(new Insert(table, token, lines, stored));
        return switch (now) {
            case OK -> Future.succeededFuture();
            case REFUSE -> Future.failedFuture(new TargetFailure("ClickHouse did not answer: connection refused", 0));
            case FAIL_AFTER_APPLIED -> Future.failedFuture(new TargetFailure("ClickHouse did not answer: the connection broke", 0));
            case HANG -> {
                Hung h = new Hung(Promise.promise(), table, token, lines);
                hung.add(h);
                yield h.answer().future();
            }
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
        applied.addAll(statements);
        for (String s : statements) {
            if (s.startsWith("insert into schema_version values (")) version = Integer.parseInt(s.replaceAll("\\D*(\\d+).*", "$1"));
        }
        return Future.succeededFuture();
    }

    @Override public synchronized Future<Integer> schemaVersion() {
        if (schemaDown) return Future.failedFuture(new TargetFailure("ClickHouse did not answer: connection refused", 0));
        return Future.succeededFuture(version);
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
