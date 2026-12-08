package dev.rail8.runtime.feed;

import io.vertx.core.json.JsonObject;

import java.util.List;

/** The tests' ClickHouse in memory passes the contract the real one passes. */
class FakeFeedTargetTest extends FeedTargetContract {

    private FakeFeedTarget target;

    @Override FeedTarget target() {
        if (target == null) {
            target = new FakeFeedTarget();
            for (String file : Feed.SCHEMA) target.apply(Feed.statements(file)).await();
        }
        return target;
    }

    @Override FeedTarget withWrongPassword() {
        FakeFeedTarget wrong = new FakeFeedTarget();
        wrong.mode(FakeFeedTarget.Mode.WRONG_PASSWORD);
        return wrong;
    }

    @Override List<JsonObject> rows(String table) {
        return ((FakeFeedTarget) target()).rows(table);
    }

    @Override long mutations(String table) {
        return ((FakeFeedTarget) target()).mutations().stream().filter(m -> m.startsWith("alter table " + table + " ")).count();
    }
}
