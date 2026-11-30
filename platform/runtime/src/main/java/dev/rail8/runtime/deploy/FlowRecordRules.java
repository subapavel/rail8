package dev.rail8.runtime.deploy;

import dev.rail8.runtime.deploy.FlowRecordStore.Deployed;
import dev.rail8.runtime.deploy.FlowRecordStore.Line;
import dev.rail8.runtime.deploy.FlowRecordStore.NodeFlow;
import io.vertx.core.json.JsonObject;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** What both {@link FlowRecordStore}s check of a write and of a node's pass, and the detail of a line's audit row. */
final class FlowRecordRules {

    private FlowRecordRules() {
    }

    /** Refuses a write of no line, of more than {@link FlowRecordStore#LINES_MAX}, or with a flow twice. */
    static void checkLines(List<Line> lines) {
        if (lines.isEmpty()) throw new IllegalArgumentException("a write has at least one line");
        if (lines.size() > FlowRecordStore.LINES_MAX) throw new IllegalArgumentException("a write has at most " + FlowRecordStore.LINES_MAX + " lines");
        Set<String> seen = new HashSet<>();
        for (Line l : lines) {
            if (!seen.add(l.flow())) throw new IllegalArgumentException("flow " + l.flow() + " twice in one write");
        }
    }

    /** Refuses a pass of more than {@link FlowRecordStore#NODE_ROWS_MAX} rows or with one flow's part twice. */
    static void checkPass(List<NodeFlow> rows) {
        if (rows.size() > FlowRecordStore.NODE_ROWS_MAX) throw new IllegalArgumentException("a node writes at most " + FlowRecordStore.NODE_ROWS_MAX + " rows in one pass");
        Set<String> seen = new HashSet<>();
        for (NodeFlow r : rows) {
            if (!seen.add(r.flow() + " " + r.part())) throw new IllegalArgumentException("the " + r.part().id() + " of " + r.flow() + " twice in one pass");
        }
    }

    /** The detail of line {@code l}'s audit row: the request's id, the generation it writes, the commit, its author, {@code expect} and {@code replaces}. */
    static JsonObject detail(String request, long generation, Line l) {
        return new JsonObject().put("request", request).put("generation", generation).put("commit", l.deployed().map(Deployed::commit).orElse(null))
                .put("author", l.author().orElse(null)).put("expect", l.expect()).put("replaces", l.replaces().orElse(null));
    }
}
