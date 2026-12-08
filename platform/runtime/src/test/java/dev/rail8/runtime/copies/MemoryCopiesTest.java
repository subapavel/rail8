package dev.rail8.runtime.copies;

import io.vertx.core.json.JsonObject;
import java.util.List;

/** {@link CopiesContract} for the copies over {@link MemoryCopyRows}: the tables as maps under one lock. */
class MemoryCopiesTest extends CopiesContract {

    private final MemoryCopyRows rows = new MemoryCopyRows(clock::instant);

    @Override
    CopyRows rows() {
        return rows;
    }

    @Override
    long person(String name) {
        return rows.user(name);
    }

    @Override
    List<JsonObject> audit() {
        return rows.audit();
    }
}
