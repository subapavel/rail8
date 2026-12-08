package dev.rail8.runtime.node;

import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;

/**
 * The installation a database serves: the name the first node that starts over the database writes into its table
 * {@code installation}. Every later start compares its own name with it.
 */
final class Installation {

    private Installation() {}

    /**
     * Writes {@code name} into the database of {@code pool} when it records none yet, then reads what it records. Blocks; call it
     * on a virtual thread.
     *
     * @throws IllegalStateException when the database records another name: its message names both
     */
    static void claim(Pool pool, String name) {
        pool.preparedQuery("insert into installation(name) values ($1) on conflict do nothing").execute(Tuple.of(name)).await();
        // a statement of its own: under read committed it sees the row a node that started at the same time committed
        Row row = pool.query("select name from installation").execute().await().iterator().next();
        String recorded = row.getString("name");
        if (!recorded.equals(name)) {
            throw new IllegalStateException("this database serves the installation '" + recorded + "', and this node's RAIL8_INSTALLATION is '" + name
                    + "': a node starts only over a database of its own installation");
        }
    }
}
