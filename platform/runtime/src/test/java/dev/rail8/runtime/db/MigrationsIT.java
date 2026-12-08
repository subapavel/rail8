package dev.rail8.runtime.db;

import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-08: a fresh Postgres → migrated → the milestone-1 tables and indexes exist; migrating again changes nothing.
 * FIX-5: every case runs on a database of its own, created on the class's container before the case. P2-07: V10 indexes the
 * retention job's scans by age. P2-07c (D-097, F-23): V11 moves the hash algorithm onto {@code messages} and drops {@code payloads}.
 * CORE-4c1 (D-105, CORE-3 item 5): V12 adds the body journal's tables and the work row's body ref; the counts below moved from 11
 * to 12 because V12 is one more packaged version (a changed expectation, not a weakened one). CORE-4c3: V13 adds
 * {@code work.lost_at} and {@code journal_losses}; the counts moved from 12 to 13 for the same reason, and the fresh table set
 * gained {@code journal_losses}. P2-15a: V14 adds {@code nodes} and {@code work.doubts}; the counts moved from 13 to 14 for the
 * same reason, and the fresh table set gained {@code nodes}. P2-16a: V15 adds the index {@code work_flow_key_seq}; the counts moved
 * from 14 to 15 for the same reason, the table set unchanged. FIX-141 (D-126): V16 adds {@code audit}; the counts moved from 15 to
 * 16 for the same reason, and the fresh table set gained {@code audit}. CORE-14b (D-135): V17 adds {@code work.max_attempts} and {@code dlq.partition_key}; the counts
 * moved from 16 to 17 for the same reason, the table set unchanged. CORE-5a: V18 adds {@code nodes.peer_address}; the counts moved
 * from 17 to 18 for the same reason, the table set unchanged. FIX-175 (P1): V19 adds {@code messages.attempt} and keys the table by
 * (id, step, attempt); the counts moved from 18 to 19 for the same reason, the table set unchanged. V20 adds {@code work.stopped_at},
 * the mark of a row that stops its key; the counts moved from 19 to 20 for the same reason, the table set unchanged. V21 adds
 * {@code work.cancel_audit}, the mark of an operator's cancel on a row; the counts moved from 20 to 21 for the same reason, the
 * table set unchanged. V22 drops {@code processed_ids}, which no save reads or writes any more; the counts moved from 21 to 22,
 * and the table set lost it. V23 adds {@code messages.log}, the lines a step's code logged; the counts moved from 22 to 23 for the
 * same reason, the table set unchanged. V24 adds the index {@code messages_flow_step}, the search by step; the counts moved
 * from 23 to 24, the table set unchanged. V25 adds the indexes {@code messages_arrivals} and {@code audit_message_cancel}, the
 * list of recent messages; the counts moved from 24 to 25, the table set unchanged. V26 replaces the archive columns of
 * {@code deployments} with the repository, commit and content of a deploy from git, and deletes the rows that named an archive;
 * the counts moved from 25 to 26, the table set unchanged. V27 adds {@code deploy_pool}, the pool's generation, and
 * {@code deployments.at_least_once}, deleting the rows written before it; the counts moved from 26 to 27, and the table set gained
 * {@code deploy_pool}. V28 adds {@code retiring}, the marks of the flows the pool retires; the counts moved from 27 to 28, and the
 * table set gained {@code retiring}. V29 adds the users, their role assignments, sessions and login limits, the bridge marker and
 * the audit's caller columns; the counts moved from 28 to 29, and the table set gained {@code users}, {@code role_assignments},
 * {@code sessions}, {@code login_limits} and {@code admin_bridge}. V30 adds the named tokens and their ceiling; the counts moved from
 * 29 to 30, and the table set gained {@code tokens} and {@code token_ceiling}. V31 adds {@code node_packages}, what each node of
 * the pool runs; the counts moved from 30 to 31, and the table set gained {@code node_packages}. V32 adds {@code devices}, the
 * device credentials of the login limit; the counts moved from 31 to 32, and the table set gained {@code devices}. V33 adds the
 * secret store; the counts moved from 32 to 33, and the table set gained {@code secret_store}, {@code secrets} and
 * {@code secret_uses}. V34 drops {@code nodes.secret_variables} and marks every record's secret uses unknown; the counts moved
 * from 33 to 34, the table set unchanged. V35 adds the configuration store and the empty tables a deploy fills with what it
 * names; the counts moved from 34 to 35, and the table set gained {@code config_store}, {@code config_objects},
 * {@code config_history}, {@code deployment_systems} and {@code deployment_connection_uses}. V36 adds what each node holds of
 * the configuration to {@code nodes} and the connection and partner administrators to the roles; the counts moved from 35 to 36,
 * the table set unchanged. V37 builds the arrivals index again with the flow and the step name, adds the index of failed and
 * retried rows and sets the table's autovacuum after inserts; the counts moved from 36 to 37, the table set unchanged. V38 adds
 * the record of what runs per flow beside the record per package and {@code deploy_pool.ran_since}; the counts moved from 37 to
 * 38, and the table set gained {@code deployed_flows}, {@code draining_flows}, {@code flow_connection_uses}, {@code ran},
 * {@code node_flows} and {@code node_reports}. V39 holds every stored body of the configuration to SQL NULL or a JSON object, and
 * a body of the history to SQL NULL exactly when its format is; the counts moved from 38 to 39, the table set unchanged. V40 bounds
 * the size of each stored body of the configuration and requires the time of each draft, version in force and consent; the
 * counts moved from 39 to 40, the table set unchanged. V41 adds {@code deploy_pool.write_token}, the token of the last write of the
 * record per package; the counts moved from 40 to 41, the table set unchanged. V42 adds {@code inputs}, the exclusive right to
 * receive on an input, and the sequence of its tokens; the counts moved from 41 to 42, and the table set gained {@code inputs}. V43
 * drops {@code inputs.round_regular} and adds {@code inputs.round_run_now}; the counts moved from 42 to 43, the table set unchanged. V44
 * adds {@code work.taken_after_seq} and {@code work.taken_after_attempts}, the completion that handed a row out by the same-key fast
 * path; the counts moved from 43 to 44, the table set unchanged. V45 adds the names of the configuration's objects,
 * their descriptions, a system's partner and the kind {@code partner}, with one unique index of the names; the counts moved from 44
 * to 45, the table set unchanged. V46 adds {@code message_phrases}, a failed row's phrase, and {@code dlq.phrase}, the parked
 * failure's; the counts moved from 45 to 46, and the table set gained {@code message_phrases}. V47 renames the stored values of
 * the partner to the party: a role, the kind of configuration objects and the audit's action and subjects; the counts moved from
 * 46 to 47, the table set unchanged. V48 adds {@code messages.tx}, the transaction that wrote a row, and {@code feed_streams}, how
 * far each stream of the feed to ClickHouse has shipped; the counts moved from 47 to 48, and the table set gained {@code feed_streams}.
 * V49 adds {@code feed_streams.rebuilt}, the end of what the feed shipped before a rebuild. V50 renames {@code messages.step_name}
 * to {@code step_path}, every row kept as it was, and adds {@code step_labels}, the labels of each flow's steps per commit; the
 * counts moved from 48 to 50, and the table set gained {@code step_labels}. V51 renames {@code role_assignments} to
 * {@code direct_roles}, giving each row an id from {@code assignment_ids} and a note, renames {@code admin_bridge} to
 * {@code bridge_marker} and adds {@code access_format}; V52 adds the access model: roles of one's own, teams with their
 * administrators and owner marks, groups with their members and mappings, the directory's age, assignments, protected objects
 * and {@code audit.team}; the counts moved from 50 to 52, and the table set lost {@code role_assignments} and
 * {@code admin_bridge} and gained {@code direct_roles}, {@code bridge_marker}, {@code access_format}, {@code roles},
 * {@code teams}, {@code team_administrators}, {@code groups}, {@code group_members}, {@code group_mappings},
 * {@code directory_age}, {@code assignments}, {@code protected_objects} and {@code owner_marks}.
 */
// the order that failed in P1-04 (FIX-5): the fresh case leaves V3 applied, the empty location then sees it as current and throws nothing
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MigrationsIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static final AtomicInteger cases = new AtomicInteger();
    static Vertx vertx;

    /** The case's own database: its JDBC URL (for Flyway) and its pool (for the assertions). */
    String url;
    Pool pool;

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stop() { vertx.close().await(); pg.stop(); }

    @BeforeEach
    void createTheCaseDatabase() throws SQLException {
        String database = "case_" + cases.incrementAndGet();
        try (Connection admin = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             Statement create = admin.createStatement()) {
            create.execute("CREATE DATABASE \"" + database + "\"");
        }
        // getJdbcUrl() is jdbc:postgresql://host:port/<db> followed by its query string, if it has one
        String base = pg.getJdbcUrl();
        int query = base.indexOf('?');
        String path = query < 0 ? base : base.substring(0, query);
        String suffix = "/" + pg.getDatabaseName();
        String casePath = path.endsWith(suffix) ? path.substring(0, path.length() - suffix.length()) + "/" + database : path;
        assertNotEquals(path, casePath, "the container URL's database segment is replaced by the case's database: " + base);
        url = casePath + (query < 0 ? "" : base.substring(query));
        pool = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(database).setUser(pg.getUsername()).setPassword(pg.getPassword()))
                .with(new PoolOptions().setMaxSize(2)).using(vertx).build();
    }

    @AfterEach
    void closeThePool() { if (pool != null) pool.close().await(); }

    private Set<String> tables() {
        Set<String> names = new TreeSet<>();
        for (Row r : pool.query("select tablename from pg_tables where schemaname = 'public'").execute().await()) names.add(r.getString(0));
        return names;
    }

    @Test
    @Order(1)
    void freshDatabaseIsMigratedToV1AndASecondRunIsANoOp() {
        Set<String> app = Set.of("bodies", "deployments", "dlq", "message_keys", "messages", "payloads", "processed_ids", "work", "body_refs", "journal_keys",
                "journal_nodes", "journal_segments", "journal_losses", "nodes", "audit");
        assertTrue(java.util.Collections.disjoint(tables(), app), "fresh database has none of the application tables: " + tables());
        Migrations.Result first = Migrations.migrate(url, pg.getUsername(), pg.getPassword());
        assertEquals(52, first.migrationsExecuted(), "V1 to V52, each once");
        assertEquals("52", first.schemaVersion());
        assertEquals(Set.of("access_format", "assignments", "audit", "bridge_marker", "direct_roles", "directory_age", "group_mappings", "group_members", "groups", "owner_marks", "protected_objects", "roles", "team_administrators", "teams", "body_refs", "bodies", "config_history", "config_objects", "config_store", "deploy_pool", "deployed_flows", "deployment_connection_uses", "deployment_systems", "deployments", "devices", "dlq", "draining_flows", "feed_streams", "flow_connection_uses", "flyway_schema_history", "inputs", "journal_keys", "journal_losses", "journal_nodes", "journal_segments", "node_flows", "node_reports", "ran",
                "login_limits", "message_keys", "message_phrases", "messages", "node_packages", "nodes", "retiring", "secret_store", "secret_uses", "secrets", "sessions", "step_labels", "token_ceiling", "tokens", "users", "work"), tables(), "V11 dropped payloads (D-097); V12 added the journal's four tables (CORE-3 item 5); V13 journal_losses (CORE-4c3); V14 nodes (P2-15a); V16 audit (FIX-141)");
        Set<String> indexes = new TreeSet<>();
        for (Row r : pool.query("select indexname from pg_indexes where schemaname = 'public'").execute().await()) indexes.add(r.getString(0));
        assertTrue(indexes.containsAll(List.of("message_keys_name_value", "work_flow_seq", "dlq_parked_at", "messages_pkey", "dlq_pkey", "work_pkey")), indexes.toString());
        assertTrue(!indexes.contains("payloads_pkey"), "V11: payloads' key went with the table: " + indexes);
        java.util.Map<String, String> defs = new java.util.HashMap<>();
        for (Row r : pool.query("select indexname, indexdef from pg_indexes where schemaname = 'public'").execute().await()) defs.put(r.getString(0), r.getString(1));
        assertTrue(defs.get("message_keys_name_value").endsWith("(name, value, seq)"), "V5: key search in seq order: " + defs.get("message_keys_name_value"));
        assertTrue(defs.get("message_keys_name_value_message").startsWith("CREATE UNIQUE INDEX") && defs.get("message_keys_name_value_message").endsWith("(name, value, message_id)"),
                "V5: one key row per (name, value, message): " + defs.get("message_keys_name_value_message"));
        assertTrue(String.valueOf(defs.get("work_held")).endsWith("(seq) WHERE (held_at IS NOT NULL)"), "V5: held work rows, partial: " + defs.get("work_held"));
        assertTrue(String.valueOf(defs.get("work_flow_key_seq")).endsWith("(flow, partition_key, seq) WHERE (partition_key IS NOT NULL)"),
                "V15 (P2-16a): the keyed rows of a flow by key and seq, partial: " + defs.get("work_flow_key_seq"));
        assertTrue(String.valueOf(defs.get("messages_flow_step")).endsWith("(flow, step_path, started_at, id)"),
                "V24: the rows of a flow's step by start and id, for the search by step: " + defs.get("messages_flow_step"));
        assertEquals(V37_ARRIVALS, defs.get("messages_arrivals"),
                "V37 (first V25): the arrivals of first attempts by start and id, with the flow and the step name: " + defs.get("messages_arrivals"));
        assertEquals(V37_ATTEMPTS, defs.get("messages_attempts"), "V37: the failed and retried rows by start: " + defs.get("messages_attempts"));
        assertTrue(String.valueOf(defs.get("audit_message_cancel")).endsWith("(subject) WHERE (action = 'message.cancel'::text)"),
                "V25: the operators' cancels by subject, for the status in the list: " + defs.get("audit_message_cancel"));
        assertBodiesTable();
        Migrations.Result second = Migrations.migrate(url, pg.getUsername(), pg.getPassword());
        assertEquals(0, second.migrationsExecuted(), "already at V52");
        assertEquals("52", second.schemaVersion());
        long applied = pool.query("select count(*) from flyway_schema_history where success").execute().await().iterator().next().getLong(0);
        assertEquals(52, applied);
    }

    /**
     * V6 (D-058, D-061): {@code bodies} keyed by message id, step and part — never by content — with the bytes not null and
     * stored out of line uncompressed (storage {@code external}: bodies are mostly compressed or small, and a read is a slice).
     */
    private void assertBodiesTable() {
        java.util.Map<String, String> columns = new java.util.LinkedHashMap<>();
        for (Row r : pool.query("select column_name, data_type, is_nullable, column_default from information_schema.columns "
                + "where table_schema = 'public' and table_name = 'bodies' order by ordinal_position").execute().await()) {
            columns.put(r.getString(0), r.getString(1) + (r.getString(2).equals("NO") ? " not null" : "") + (r.getString(3) == null ? "" : " default " + r.getString(3)));
        }
        assertEquals(java.util.Map.of("message_id", "text not null", "step", "integer not null", "part", "text not null", "bytes", "bytea not null",
                "created_at", "timestamp with time zone not null default now()"), columns, "V6: the bodies columns");
        assertEquals(List.of("message_id", "step", "part", "bytes", "created_at"), List.copyOf(columns.keySet()), "in this order");
        String pk = pool.query("select pg_get_constraintdef(oid) from pg_constraint where conrelid = 'bodies'::regclass and contype = 'p'")
                .execute().await().iterator().next().getString(0);
        assertEquals("PRIMARY KEY (message_id, step, part)", pk, "V6: one row per message, step and part");
        Row bytes = pool.query("select attnotnull, attstorage::text from pg_attribute where attrelid = 'bodies'::regclass and attname = 'bytes'")
                .execute().await().iterator().next();
        assertTrue(bytes.getBoolean(0), "V6: bytes not null");
        assertEquals("e", bytes.getString(1), "V6: bytes storage external (out of line, not compressed)");
    }

    @Test
    @Order(2)
    void aLocationWithoutMigrationsIsAMisconfigurationNotASilentSuccess() {
        IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> Migrations.migrate(url, pg.getUsername(), pg.getPassword(), "classpath:db/nowhere"));
        assertTrue(e.getMessage().contains("db/nowhere"), e.getMessage());
    }

    @Test
    @Order(3)
    void migrationsAreReadFromTheRuntimeClasspath() {
        assertTrue(Migrations.class.getResource("/db/migration/V1__m1_schema.sql") != null,
                "deploy/postgres/V*.sql is packaged under db/migration on the runtime classpath");
    }

    /**
     * V5 (D-057 a) on a database that already holds key rows: V1..V4 wrote one row per (message, step) carrying a key, so a
     * message has duplicates. V5 numbers the rows in the order they were written, deletes each duplicate (name, value,
     * message_id) keeping the lowest number — the first row — and makes the triple unique.
     */
    @Test
    @Order(4)
    void v5KeepsTheFirstKeyRowOfEachDuplicate() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("4").load().migrate();
        String[][] rows = {
                {"invoiceId", "4711", "m-2", "3"},
                {"invoiceId", "4711", "m-1", "0"},
                {"invoiceId", "4711", "m-2", "1"},   // m-2 again, a lower step: the first row (step 3) stays
                {"invoiceId", "4711", "m-1", "2"},
                {"orderNo", "o-1", "m-1", "0"},
                {"invoiceId", "4711", "m-2", "3"},   // an exact duplicate
                {"invoiceId", "4712", "m-3", "5"}};
        for (String[] r : rows) {
            pool.preparedQuery("insert into message_keys(name, value, message_id, step) values ($1, $2, $3, $4)")
                    .execute(io.vertx.sqlclient.Tuple.of(r[0], r[1], r[2], Integer.parseInt(r[3]))).await();
        }
        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());
        assertEquals(48, r.migrationsExecuted(), "V5, V6, V7, V8, V9, V10, V11, V12, V13, V14, V15, V16, V17, V18, V19, V20, V21, V22, V23, V24, V25, V26, V27, V28, V29, V30, V31, V32, V33, V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V4");
        assertEquals("52", r.schemaVersion());
        List<String> kept = new java.util.ArrayList<>();
        for (Row row : pool.query("select name, value, message_id, step from message_keys order by seq").execute().await()) {
            kept.add(row.getString(0) + "=" + row.getString(1) + " " + row.getString(2) + "@" + row.getInteger(3));
        }
        assertEquals(List.of("invoiceId=4711 m-2@3", "invoiceId=4711 m-1@0", "orderNo=o-1 m-1@0", "invoiceId=4712 m-3@5"), kept,
                "the first row of each (name, value, message) survives, numbered in the order the rows were written");
        Exception duplicate = org.junit.jupiter.api.Assertions.assertThrows(Exception.class, () -> pool.query(
                "insert into message_keys(name, value, message_id, step) values ('invoiceId', '4711', 'm-1', 9)").execute().await(), "the triple is unique now");
        assertTrue(duplicate.getMessage().contains("duplicate key"), duplicate.getMessage());
        pool.query("insert into message_keys(name, value, message_id, step) values ('invoiceId', '4711', 'm-4', 0)").execute().await();
        List<String> order = new java.util.ArrayList<>();
        for (Row row : pool.query("select message_id from message_keys where name = 'invoiceId' and value = '4711' order by seq").execute().await()) {
            order.add(row.getString(0));
        }
        assertEquals(List.of("m-2", "m-1", "m-4"), order, "a row written after V5 is numbered after the migrated ones");
    }

    /**
     * V7 (D-070, P1-09c3a): {@code deployments} holds one row per package — its name the primary key, shared by every node of the
     * pool — with the version, the revision (nullable), the archive's SHA-256 (64 lower-case hex digits, checked by the database)
     * and when it was deployed; and no bytes: the archive lives in the archive store, keyed by that SHA-256.
     */
    @Test
    @Order(5)
    void v7DeploymentsHoldsTheRecordAndNoBytes() {
        // V26 replaces the archive columns; its own case reads what it made of them
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("25").load().migrate();
        java.util.Map<String, String> columns = new java.util.LinkedHashMap<>();
        for (Row c : pool.query("select column_name, data_type, is_nullable from information_schema.columns "
                + "where table_schema = 'public' and table_name = 'deployments' order by ordinal_position").execute().await()) {
            columns.put(c.getString(0), c.getString(1) + (c.getString(2).equals("NO") ? " not null" : ""));
        }
        assertEquals(java.util.Map.of("package", "text not null", "version", "text not null", "revision", "text", "archive_sha256", "text not null",
                "deployed_at", "timestamp with time zone not null", "dependencies", "jsonb not null"), columns, "V7: the deployments columns, V9's dependencies");
        assertEquals(List.of("package", "version", "revision", "archive_sha256", "deployed_at", "dependencies"), List.copyOf(columns.keySet()), "in this order");
        assertTrue(columns.values().stream().noneMatch(t -> t.startsWith("bytea")), "no bytes in the record: the archive is in the archive store");
        String pk = pool.query("select pg_get_constraintdef(oid) from pg_constraint where conrelid = 'deployments'::regclass and contype = 'p'")
                .execute().await().iterator().next().getString(0);
        assertEquals("PRIMARY KEY (package)", pk, "V7: one row per package");

        String sha = "0123456789abcdef".repeat(4);
        String insert = "insert into deployments(package, version, revision, archive_sha256, deployed_at) values ($1, $2, $3, $4, now())";
        pool.preparedQuery(insert).execute(io.vertx.sqlclient.Tuple.of("shop", "1.0.0", null, sha)).await();   // no revision: null
        assertEquals("23505", sqlState(() -> pool.preparedQuery(insert).execute(io.vertx.sqlclient.Tuple.of("shop", "2.0.0", "r2", sha)).await()),
                "a second row for a package is a unique violation");
        for (String bad : List.of(sha.toUpperCase(java.util.Locale.ROOT), sha.substring(1), sha + "0", sha.substring(0, 63) + "g", "sha256:" + sha.substring(7))) {
            assertEquals("23514", sqlState(() -> pool.preparedQuery(insert).execute(io.vertx.sqlclient.Tuple.of("other", "1.0.0", null, bad)).await()),
                    "archive_sha256 '" + bad + "' is refused by the check: 64 lower-case hex digits only");
        }
        long rows = pool.query("select count(*) from deployments").execute().await().iterator().next().getLong(0);
        assertEquals(1L, rows, "only the valid row was written");
    }

    /**
     * V22 drops {@code processed_ids} and its index: on a database at V21 holding a row there, the migration leaves neither.
     */
    @Test
    @Order(6)
    void v22DropsProcessedIds() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("21").load().migrate();
        pool.preparedQuery("insert into processed_ids(scope, key_hash, message_id, created_at) values ($1, $2, $3, now())")
                .execute(io.vertx.sqlclient.Tuple.of("shop/orders", io.vertx.core.buffer.Buffer.buffer(new byte[32]), "m-1")).await();
        assertTrue(tables().contains("processed_ids"), "fixture: V21 has the table, with a row");

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(31, r.migrationsExecuted(), "V22, V23, V24, V25, V26, V27, V28, V29, V30, V31, V32, V33, V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V21");
        assertEquals("52", r.schemaVersion());
        assertFalse(tables().contains("processed_ids"), "V22: the table is gone: " + tables());
        long indexes = pool.query("select count(*) from pg_indexes where schemaname = 'public' and indexname = 'processed_ids_created_at'")
                .execute().await().iterator().next().getLong(0);
        assertEquals(0L, indexes, "V22: and its index");
    }

    /**
     * V9 (D-087, P2-02b): {@code deployments.dependencies} is jsonb, not null, default {@code '[]'::jsonb}: a row written before it
     * reads as no pins, an insert that names no dependencies gets an empty array, an explicit null is refused.
     */
    @Test
    @Order(7)
    void v9DependenciesDefaultToAnEmptyArray() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("8").load().migrate();
        String sha = "0123456789abcdef".repeat(4);
        String v7Insert = "insert into deployments(package, version, revision, archive_sha256, deployed_at) values ($1, $2, $3, $4, now())";
        pool.preparedQuery(v7Insert).execute(io.vertx.sqlclient.Tuple.of("before", "1.0.0", null, sha)).await();

        // V26 deletes every row that named an archive; its own case shows it
        org.flywaydb.core.api.output.MigrateResult r = org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword())
                .locations(Migrations.LOCATION).target("25").load().migrate();

        assertEquals(17, r.migrationsExecuted, "V9, V10, V11, V12, V13, V14, V15, V16, V17, V18, V19, V20, V21, V22, V23, V24 and V25 on top of V8");
        assertEquals("25", r.targetSchemaVersion);
        Row column = pool.query("select column_default, is_nullable, data_type from information_schema.columns where table_schema = 'public' "
                + "and table_name = 'deployments' and column_name = 'dependencies'").execute().await().iterator().next();
        assertEquals("'[]'::jsonb", column.getString(0), "V9: the default");
        assertEquals("NO", column.getString(1), "V9: not null");
        assertEquals("jsonb", column.getString(2));
        pool.preparedQuery(v7Insert).execute(io.vertx.sqlclient.Tuple.of("after", "1.0.0", null, sha)).await();
        List<String> rows = new java.util.ArrayList<>();
        for (Row row : pool.query("select package, dependencies::text from deployments order by package").execute().await()) {
            rows.add(row.getString(0) + " " + row.getString(1));
        }
        assertEquals(List.of("after []", "before []"), rows, "the row written before V9 and one naming no dependencies: an empty array each");
        assertEquals("23502", sqlState(() -> pool.preparedQuery("insert into deployments(package, version, revision, archive_sha256, deployed_at, dependencies) "
                + "values ('nulled', '1.0.0', null, '" + sha + "', now(), null)").execute().await()), "an explicit null is refused: not null");
    }

    /**
     * V10 (D-088, P2-07): the retention job's keyset scans by age — one plain btree index per table it deletes from, led by
     * {@code created_at} and ending in the table's key, so a batch's cursor {@code (created_at, key) > (...)} is one index range.
     */
    @Test
    @Order(8)
    void v10IndexesTheRetentionScansByAge() {
        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());
        assertEquals("52", r.schemaVersion());
        java.util.Map<String, String> expected = java.util.Map.of(
                "messages", " USING btree (created_at, id, step)",
                "bodies", " USING btree (created_at, message_id, step, part)");
        for (java.util.Map.Entry<String, String> e : expected.entrySet()) {
            List<String> defs = new java.util.ArrayList<>();
            for (Row row : pool.preparedQuery("select indexdef from pg_indexes where schemaname = 'public' and tablename = $1")
                    .execute(io.vertx.sqlclient.Tuple.of(e.getKey())).await()) {
                defs.add(row.getString(0));
            }
            List<String> byAge = defs.stream().filter(d -> d.endsWith(e.getValue())).toList();
            assertEquals(1, byAge.size(), "V10: one index on " + e.getKey() + e.getValue() + ", among " + defs);
            assertTrue(byAge.get(0).startsWith("CREATE INDEX "), "a plain index, not unique, not partial: " + byAge.get(0));
        }
    }

    /**
     * V11 (D-097, F-23, P2-07c) on a database at V10 holding payloads rows of two algorithms and messages rows naming each: every
     * messages row keeps its own algorithm in {@code messages.hash_algorithm} (text, not null, default {@code 'sha256-64'}), its
     * body_hash and body_size unchanged; {@code payloads} is gone, and with it the messages → payloads foreign key — a row naming
     * a hash no table holds is written, one naming no algorithm gets the default, an explicit null is refused.
     */
    @Test
    @Order(9)
    void v11MovesTheHashAlgorithmOntoMessagesAndDropsPayloads() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("10").load().migrate();
        pool.query("insert into payloads(hash, size, algorithm) values ('\\x0000000000000001'::bytea, 10, 'sha256-64'), ('\\x0000000000000002'::bytea, 20, 'xxh3-64')")
                .execute().await();
        pool.query("insert into messages(id, step, flow, body_hash, body_size) values "
                + "('m-1', 0, 'shop/orders', '\\x0000000000000001'::bytea, 10), "
                + "('m-2', 0, 'shop/orders', '\\x0000000000000002'::bytea, 20), "
                + "('m-2', 1, 'shop/orders', '\\x0000000000000002'::bytea, 20), "
                + "('m-3', 0, 'shop/orders', '\\x0000000000000001'::bytea, 10)").execute().await();
        assertTrue(tables().contains("payloads"), "fixture: V10 still has payloads");

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(42, r.migrationsExecuted(), "V11, V12, V13, V14, V15, V16, V17, V18, V19, V20, V21, V22, V23, V24, V25, V26, V27, V28, V29, V30, V31, V32, V33, V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V10");
        assertEquals("52", r.schemaVersion());
        List<String> rows = new java.util.ArrayList<>();
        for (Row row : pool.query("select id, step, hash_algorithm, encode(body_hash, 'hex'), body_size from messages order by id, step").execute().await()) {
            rows.add(row.getString(0) + "@" + row.getInteger(1) + " " + row.getString(2) + ":" + row.getString(3) + " " + row.getLong(4));
        }
        assertEquals(List.of("m-1@0 sha256-64:0000000000000001 10", "m-2@0 xxh3-64:0000000000000002 20", "m-2@1 xxh3-64:0000000000000002 20",
                "m-3@0 sha256-64:0000000000000001 10"), rows, "each row keeps the algorithm its payloads row named; hash and size unchanged");
        assertTrue(!tables().contains("payloads"), "V11 dropped payloads: " + tables());
        List<String> foreign = new java.util.ArrayList<>();
        for (Row c : pool.query("select conname, pg_get_constraintdef(oid) from pg_constraint where conrelid = 'messages'::regclass and contype = 'f'").execute().await()) {
            foreign.add(c.getString(0) + " " + c.getString(1));
        }
        assertEquals(List.of(), foreign, "V11: no foreign key on messages");
        Row column = pool.query("select data_type, is_nullable, column_default from information_schema.columns where table_schema = 'public' "
                + "and table_name = 'messages' and column_name = 'hash_algorithm'").execute().await().iterator().next();
        assertEquals(List.of("text", "NO", "'sha256-64'::text"), List.of(column.getString(0), column.getString(1), column.getString(2)),
                "V11: hash_algorithm text not null default 'sha256-64'");
        pool.query("insert into messages(id, step, flow, body_hash) values ('m-4', 0, 'shop/orders', '\\x00000000000000ff'::bytea)").execute().await();
        assertEquals("sha256-64", pool.query("select hash_algorithm from messages where id = 'm-4'").execute().await().iterator().next().getString(0),
                "a row naming a hash no table holds is written (no foreign key) and, naming no algorithm, gets the default");
        assertEquals("23502", sqlState(() -> pool.query("insert into messages(id, step, flow, body_hash, hash_algorithm) values "
                + "('m-5', 0, 'shop/orders', '\\x0000000000000001'::bytea, null)").execute().await()), "an explicit null is refused: not null");
    }

    /**
     * V12 (CORE-3 item 5, CORE-4c1, D-105): the body journal's tables — {@code journal_nodes(node pk, journal_id uuid)},
     * {@code journal_segments(node, segment, copies text[], created_at, pk(node, segment))}, {@code body_refs(message_id, step,
     * part, node, segment, position, length, archived_at, lost_at, created_at, pk(message_id, step, part))} with no keep and no
     * hash column, {@code journal_keys(key_id, tenant, wrapped bytea, created_at)} — and the work row's body ref
     * {@code work.body_node text, body_segment, body_position, body_length bigint}, all nullable (null = pre-V12). Indexes: the
     * partial {@code body_refs (node, segment, created_at) where archived_at is null} and the retention index by age (V10's
     * pattern); none on work's body columns (no index before CORE-GATE measures the need). No bytea in the new tables but the
     * wrapped tenant key: bytes live in the journal (D-105). {@code bodies} unchanged ({@link #assertBodiesTable} after V12).
     */
    @Test
    @Order(10)
    void v12AddsTheJournalTablesAndTheWorkRowsBodyRefWithoutBodyBytes() {
        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());
        assertEquals("52", r.schemaVersion());

        assertEquals(java.util.Map.of("node", "text not null", "journal_id", "uuid not null"), columnsOf("journal_nodes"),
                "V12: journal_nodes, one journal id per node");
        java.util.Map<String, String> segments = columnsOf("journal_segments");
        assertEquals(Set.of("node", "segment", "copies", "created_at"), segments.keySet(), "V12: the journal_segments columns");
        assertEquals("text not null", segments.get("node"));
        assertEquals("bigint not null", segments.get("segment"), "a per-node u64 segment number");
        assertTrue(segments.get("copies").startsWith("text[]"), "copies is a text array: " + segments.get("copies"));
        assertEquals("timestamp with time zone not null", segments.get("created_at"));
        assertEquals(java.util.Map.ofEntries(
                java.util.Map.entry("message_id", "text not null"), java.util.Map.entry("step", "integer not null"),
                java.util.Map.entry("part", "text not null"), java.util.Map.entry("node", "text not null"),
                java.util.Map.entry("segment", "bigint not null"), java.util.Map.entry("position", "bigint not null"),
                java.util.Map.entry("length", "bigint not null"), java.util.Map.entry("archived_at", "timestamp with time zone"),
                java.util.Map.entry("lost_at", "timestamp with time zone"), java.util.Map.entry("created_at", "timestamp with time zone not null")),
                columnsOf("body_refs"), "V12: body_refs — no keep column (every row is a kept ref), no hash column (FIX-35 compares bytes)");
        assertEquals(java.util.Map.of("key_id", "integer not null", "tenant", "text not null", "wrapped", "bytea not null",
                "created_at", "timestamp with time zone not null"), columnsOf("journal_keys"), "V12: journal_keys, a tenant key wrapped under the master");

        java.util.Map<String, String> work = columnsOf("work");
        for (String c : List.of("body_node", "body_segment", "body_position", "body_length")) assertTrue(work.containsKey(c), "V12: work." + c + ": " + work);
        assertEquals(List.of("text", "bigint", "bigint", "bigint"),
                List.of(work.get("body_node"), work.get("body_segment"), work.get("body_position"), work.get("body_length")),
                "V12: work's body ref, every column nullable (null = a pre-V12 item, its body in bodies)");

        assertEquals("PRIMARY KEY (node)", primaryKey("journal_nodes"));
        assertEquals("PRIMARY KEY (node, segment)", primaryKey("journal_segments"));
        assertEquals("PRIMARY KEY (message_id, step, part)", primaryKey("body_refs"));
        assertEquals("PRIMARY KEY (key_id)", primaryKey("journal_keys"));

        List<String> refIndexes = indexDefs("body_refs");
        List<String> unarchived = refIndexes.stream().filter(d -> d.endsWith(" USING btree (node, segment, created_at) WHERE (archived_at IS NULL)")).toList();
        assertEquals(1, unarchived.size(), "V12: the partial index of unarchived refs by segment, among " + refIndexes);
        List<String> byAge = refIndexes.stream().filter(d -> d.endsWith(" USING btree (created_at, message_id, step, part)")).toList();
        assertEquals(1, byAge.size(), "V12: the retention index by age ending in the key (V10's pattern), among " + refIndexes);
        assertTrue(byAge.get(0).startsWith("CREATE INDEX "), "a plain index, not unique, not partial: " + byAge.get(0));
        List<String> onBodyRef = indexDefs("work").stream().filter(d -> d.contains("body_node") || d.contains("body_segment")).toList();
        assertEquals(List.of(), onBodyRef, "V12: no index on work's body ref until CORE-GATE measures the need (CORE-3 item 5)");

        List<String> bytea = new java.util.ArrayList<>();
        for (Row c : pool.query("select table_name, column_name from information_schema.columns where table_schema = 'public' and data_type = 'bytea' "
                + "and (table_name in ('journal_nodes', 'journal_segments', 'body_refs', 'journal_keys') or (table_name = 'work' and column_name like 'body\\_%')) "
                + "order by table_name, column_name").execute().await()) {
            bytea.add(c.getString(0) + "." + c.getString(1));
        }
        assertEquals(List.of("journal_keys.wrapped"), bytea, "no body bytes in the new tables: the one bytea column is a wrapped 32-byte key");
        assertBodiesTable();
    }

    /**
     * V12 on a database at V11 holding a work row and its body: the row keeps every column it had and reads a null body ref —
     * a pre-V12 item, its body read from {@code bodies} (CORE-3 item 5) — and the bodies row is untouched.
     */
    @Test
    @Order(11)
    void v12LeavesAnEarlierWorkRowWithoutABodyRefAndItsBodyInBodies() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("11").load().migrate();
        long seq = pool.query("insert into work(id, flow, step, partition_key, attempts) values ('m-1', 'shop/orders', 0, 'K', 2) returning seq")
                .execute().await().iterator().next().getLong(0);
        pool.query("insert into bodies(message_id, step, part, bytes) values ('m-1', 0, 'body', '\\x0102ff'::bytea)").execute().await();

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(41, r.migrationsExecuted(), "V12, V13, V14, V15, V16, V17, V18, V19, V20, V21, V22, V23, V24, V25, V26, V27, V28, V29, V30, V31, V32, V33, V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V11");
        assertEquals("52", r.schemaVersion());
        Row row = pool.preparedQuery("select id, flow, step, partition_key, attempts, body_node, body_segment, body_position, body_length from work where seq = $1")
                .execute(io.vertx.sqlclient.Tuple.of(seq)).await().iterator().next();
        assertEquals(List.of("m-1", "shop/orders", "0", "K", "2"), List.of(row.getString(0), row.getString(1), String.valueOf(row.getInteger(2)),
                row.getString(3), String.valueOf(row.getInteger(4))), "the row keeps what it had");
        assertEquals(java.util.Arrays.asList(null, null, null, null), java.util.Arrays.asList(row.getValue(5), row.getValue(6), row.getValue(7), row.getValue(8)),
                "a pre-V12 row has no body ref");
        assertEquals("0102ff", pool.query("select encode(bytes, 'hex') from bodies where message_id = 'm-1'").execute().await().iterator().next().getString(0),
                "its body stays in bodies");
    }

    /**
     * V13 (CORE-4c3, CORE-3 "Review r2 additions"): {@code work.lost_at timestamptz}, nullable (null = not lost: an item an
     * accepted {@code RAIL8_JOURNAL_ACCEPT_LOSS} held gets the time), and {@code journal_losses(node text, journal_id uuid,
     * digest text, accepted_at timestamptz, pk(node, journal_id, digest))} — each accepted loss once; no bytea. On a database at
     * V12 holding a work row the row keeps what it had and reads a null {@code lost_at}.
     */
    @Test
    @Order(12)
    void v13AddsTheWorkRowsLostAtAndTheAcceptedLosses() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("12").load().migrate();
        long seq = pool.query("insert into work(id, flow, step, partition_key, body_node, body_segment, body_position, body_length) "
                + "values ('m-1', 'shop/orders', 1, 'K', 'node-1', 3, 64, 400) returning seq").execute().await().iterator().next().getLong(0);

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(40, r.migrationsExecuted(), "V13, V14, V15, V16, V17, V18, V19, V20, V21, V22, V23, V24, V25, V26, V27, V28, V29, V30, V31, V32, V33, V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V12");
        assertEquals("52", r.schemaVersion());
        assertEquals("timestamp with time zone", columnsOf("work").get("lost_at"), "V13: work.lost_at, nullable: " + columnsOf("work"));
        Row row = pool.preparedQuery("select id, body_node, body_segment, body_position, body_length, lost_at from work where seq = $1")
                .execute(io.vertx.sqlclient.Tuple.of(seq)).await().iterator().next();
        assertEquals(java.util.Arrays.asList("m-1", "node-1", 3L, 64L, 400L, null),
                java.util.Arrays.asList(row.getString(0), row.getString(1), row.getLong(2), row.getLong(3), row.getLong(4), row.getValue(5)),
                "an item of V12 keeps its ref and is not lost");
        assertEquals(java.util.Map.of("node", "text not null", "journal_id", "uuid not null", "digest", "text not null",
                "accepted_at", "timestamp with time zone not null"), columnsOf("journal_losses"), "V13: journal_losses, one row per accepted loss");
        assertEquals("PRIMARY KEY (node, journal_id, digest)", primaryKey("journal_losses"));
        assertEquals("23505", sqlState(() -> pool.query("insert into journal_losses(node, journal_id, digest, accepted_at) values "
                + "('node-1', '00000000-0000-0000-0000-000000000001', 'd1', now()), ('node-1', '00000000-0000-0000-0000-000000000001', 'd1', now())")
                .execute().await()), "a loss is recorded once");
        long bytea = pool.query("select count(*) from information_schema.columns where table_schema = 'public' and table_name = 'journal_losses' "
                + "and data_type = 'bytea'").execute().await().iterator().next().getLong(0);
        assertEquals(0, bytea, "no bytes in journal_losses");
    }

    /**
     * V16 (FIX-141, D-126 L4): {@code audit(id bigserial, at timestamptz, actor text, action text, subject text, detail jsonb)} in
     * this order, keyed by its id; no bytea. On a database at V15 holding a work row the row keeps what it had. V29 adds who
     * acted after them: {@code user_id bigint} and {@code credential text}, nullable, and {@code via text not null}.
     */
    @Test
    @Order(13)
    void v16AddsTheAuditTable() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("15").load().migrate();
        long seq = pool.query("insert into work(id, flow, step, partition_key) values ('m-1', 'shop/orders', 1, 'K') returning seq")
                .execute().await().iterator().next().getLong(0);

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(37, r.migrationsExecuted(), "V16, V17, V18, V19, V20, V21, V22, V23, V24, V25, V26, V27, V28, V29, V30, V31, V32, V33, V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V15");
        assertEquals("52", r.schemaVersion());
        java.util.Map<String, String> columns = columnsOf("audit");
        assertEquals(List.of("id", "at", "actor", "action", "subject", "detail", "user_id", "credential", "via", "team"), List.copyOf(columns.keySet()),
                "V16: the audit columns in order, then V29's and V52's: " + columns);
        java.util.Map<String, String> expected = new java.util.LinkedHashMap<>();
        expected.put("id", "bigint not null");
        expected.put("at", "timestamp with time zone not null");
        expected.put("actor", "text not null");
        expected.put("action", "text not null");
        expected.put("subject", "text not null");
        expected.put("detail", "jsonb not null");
        expected.put("user_id", "bigint");
        expected.put("credential", "text");
        expected.put("via", "text not null");
        expected.put("team", "text");
        assertEquals(expected, columns, "V16: every audit column typed and not null (an entry always says when, who, what, on what and its detail);"
                + " V29: the user and the credential only when a user acted, the way in always; V52: the team only on a team's administration: " + columns);
        assertEquals("PRIMARY KEY (id)", primaryKey("audit"));
        List<String> lostIndex = new java.util.ArrayList<>();
        for (Row row : pool.query("select indexdef from pg_indexes where schemaname = 'public' and indexname = 'work_lost'").execute().await()) {
            lostIndex.add(row.getString(0));
        }
        assertEquals(List.of("CREATE INDEX work_lost ON public.work USING btree (seq) WHERE (lost_at IS NOT NULL)"), lostIndex,
                "V16: the lost work rows by seq, partial (the work_held pattern): the lost page's scan");
        long first = pool.query("insert into audit(at, actor, action, subject, detail) values (now(), 'a', 'x', 's', '{}') returning id")
                .execute().await().iterator().next().getLong(0);
        long second = pool.query("insert into audit(at, actor, action, subject, detail) values (now(), 'a', 'x', 's', '{}') returning id")
                .execute().await().iterator().next().getLong(0);
        assertTrue(second > first, "the id is a sequence: " + first + ", " + second);
        assertEquals(1, pool.preparedQuery("select count(*) from work where seq = $1").execute(io.vertx.sqlclient.Tuple.of(seq)).await().iterator().next().getLong(0),
                "a work row of V15 is kept");
    }

    /**
     * V17 (CORE-14b P8, D-135): {@code work.max_attempts int}, nullable — a row's own bound on its hand-outs, which a restart writes
     * (k + 1); null = the flow's bound. On a database at V16 holding a work row the row keeps what it had and its bound is null. O7:
     * {@code dlq.partition_key text}, nullable — the parked item's key; a DLQ row of V16 keeps what it had and its key is null.
     */
    @Test
    @Order(14)
    void v17AddsTheWorkRowsMaxAttemptsAndTheDlqRowsPartitionKeyNullForEveryEarlierRow() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("16").load().migrate();
        long seq = pool.query("insert into work(id, flow, step, partition_key, attempts) values ('m-1', 'shop/orders', 1, 'K', 2) returning seq")
                .execute().await().iterator().next().getLong(0);
        pool.query("insert into dlq(id, flow, stage, step, error) values ('m-0', 'shop/orders', 'a', 1, 'partner down')").execute().await();

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(36, r.migrationsExecuted(), "V17, V18, V19, V20, V21, V22, V23, V24, V25, V26, V27, V28, V29, V30, V31, V32, V33, V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V16");
        assertEquals("text", columnsOf("dlq").get("partition_key"), "O7: dlq.partition_key text, nullable: " + columnsOf("dlq"));
        Row parked = pool.query("select id, step, error, partition_key from dlq").execute().await().iterator().next();
        assertEquals(java.util.Arrays.asList("m-0", 1, "partner down", null),
                java.util.Arrays.asList(parked.getString(0), parked.getInteger(1), parked.getString(2), parked.getValue(3)),
                "a DLQ row of V16 keeps what it had; its key is null (parked before its key was kept)");
        assertEquals("52", r.schemaVersion());
        assertEquals("integer", columnsOf("work").get("max_attempts"), "V17: work.max_attempts int, nullable: " + columnsOf("work"));
        Row row = pool.preparedQuery("select id, attempts, max_attempts from work where seq = $1").execute(io.vertx.sqlclient.Tuple.of(seq)).await().iterator().next();
        assertEquals(java.util.Arrays.asList("m-1", 2, null), java.util.Arrays.asList(row.getString(0), row.getInteger(1), row.getValue(2)),
                "a row of V16 keeps its attempts; its bound is null: the flow's");
        long fresh = pool.query("insert into work(id, flow, step) values ('m-2', 'shop/orders', 1) returning seq").execute().await().iterator().next().getLong(0);
        assertEquals(null, pool.preparedQuery("select max_attempts from work where seq = $1").execute(io.vertx.sqlclient.Tuple.of(fresh)).await()
                .iterator().next().getValue(0), "no default: a row inserted without one has the flow's bound");
    }

    /**
     * V18 (CORE-5a, packet S1): {@code nodes.peer_address text}, nullable — where a node's peer link listens ({@code host:port}),
     * written by its join; null for a node that joined before V18 until its next join. On a database at V17 holding a
     * {@code nodes} row the row keeps what it had and its address is null; no default.
     */
    @Test
    @Order(15)
    void v18AddsTheNodesPeerAddressNullForEveryEarlierRow() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("17").load().migrate();
        pool.query("insert into nodes(node, epoch, lease_until) values ('n-old', 3, now() + interval '30 seconds')").execute().await();

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(35, r.migrationsExecuted(), "V18, V19, V20, V21, V22, V23, V24, V25, V26, V27, V28, V29, V30, V31, V32, V33, V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V17");
        assertEquals("52", r.schemaVersion());
        assertEquals("text", columnsOf("nodes").get("peer_address"), "V18: nodes.peer_address text, nullable: " + columnsOf("nodes"));
        assertEquals(List.of("node", "epoch", "lease_until", "peer_address", "secret_key", "secret_key_previous", "secret_epoch",
                "config_generation", "config_stamp", "config_epoch", "config_read_at", "config_refused", "config_refused_count"),
                List.copyOf(columnsOf("nodes").keySet()), "V18 added it last, nothing else; V33 the secret store's columns after it, less the one"
                        + " V34 drops; V36 the columns of the configuration");
        Row old = pool.query("select node, epoch, lease_until is not null, peer_address from nodes").execute().await().iterator().next();
        assertEquals(java.util.Arrays.asList("n-old", 3L, true, null),
                java.util.Arrays.asList(old.getString(0), old.getLong(1), old.getBoolean(2), old.getValue(3)),
                "a row of V17 keeps its epoch and lease; its address is null");
        pool.query("insert into nodes(node, epoch) values ('n-new', 1)").execute().await();
        assertEquals(null, pool.query("select peer_address from nodes where node = 'n-new'").execute().await().iterator().next().getValue(0),
                "no default: a row inserted without one has none");
    }

    /**
     * FIX-175 A5 (P1): V19 adds {@code messages.attempt int not null default 1} and keys {@code messages} by (id, step, attempt). On
     * a database at V18 holding a {@code messages} row the row reads as attempt 1; the same (id, step) of attempt 2 is then a row of
     * its own, and a second row of the same (id, step, attempt) — a row inserted without an attempt is attempt 1 — is a unique
     * violation (23505).
     */
    @Test
    @Order(16)
    void v19KeysMessagesByIdStepAndAttemptAndAnEarlierRowIsAttemptOne() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("18").load().migrate();
        pool.query("insert into messages(id, step, flow, step_name, body_hash) values ('m-old', 1, 'shop/orders', 'partner', '\\x01')").execute().await();

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(34, r.migrationsExecuted(), "V19, V20, V21, V22, V23, V24, V25, V26, V27, V28, V29, V30, V31, V32, V33, V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V18");
        assertEquals("52", r.schemaVersion());
        assertEquals("integer not null", columnsOf("messages").get("attempt"), "V19: messages.attempt int not null: " + columnsOf("messages"));
        assertEquals("PRIMARY KEY (id, step, attempt)", primaryKey("messages"));
        Row old = pool.query("select id, step, step_path, attempt from messages").execute().await().iterator().next();
        assertEquals(java.util.Arrays.asList("m-old", 1, "partner", 1), java.util.Arrays.asList(old.getString(0), old.getInteger(1), old.getString(2), old.getInteger(3)),
                "a row of V18 keeps what it had and is attempt 1");
        pool.query("insert into messages(id, step, flow, step_path, body_hash, attempt) values ('m-old', 1, 'shop/orders', 'partner', '\\x02', 2)").execute().await();
        assertEquals(2L, pool.query("select count(*) from messages where id = 'm-old' and step = 1").execute().await().iterator().next().getLong(0),
                "the same (id, step) of attempt 2 is a row of its own");
        assertEquals("23505", sqlState(() -> pool.query("insert into messages(id, step, flow, body_hash) values ('m-old', 1, 'shop/orders', '\\x03')").execute().await()),
                "a row inserted without an attempt is attempt 1: the same (id, step, attempt) as the V18 row");
        assertEquals("23505", sqlState(() -> pool.query("insert into messages(id, step, flow, body_hash, attempt) values ('m-old', 1, 'shop/orders', '\\x04', 2)").execute().await()),
                "a second row of attempt 2");
        assertEquals(Set.of("access_format", "assignments", "audit", "bridge_marker", "direct_roles", "directory_age", "group_mappings", "group_members", "groups", "owner_marks", "protected_objects", "roles", "team_administrators", "teams", "body_refs", "bodies", "config_history", "config_objects", "config_store", "deploy_pool", "deployed_flows", "deployment_connection_uses", "deployment_systems", "deployments", "devices", "dlq", "draining_flows", "feed_streams", "flow_connection_uses", "flyway_schema_history", "inputs", "journal_keys", "journal_losses", "journal_nodes", "journal_segments", "node_flows", "node_reports", "ran",
                "login_limits", "message_keys", "message_phrases", "messages", "node_packages", "nodes", "retiring", "secret_store", "secret_uses", "secrets", "sessions", "step_labels", "token_ceiling", "tokens", "users", "work"), tables(), "the table set of the latest version: V19 changed none");
    }

    /**
     * FIX-175 r2 (R2): V19 copies a pre-V19 row's attempt from its props before the key swap — only a JSON number that is an int of at
     * least 1; a string (FIX-47's collision, even "2"), a 0 or no attempt stays 1 — and the migration does not fail on any of them.
     * Through the store each row reads with that attempt (R3: the column, not the props), its props as they were.
     */
    @Test
    @Order(17)
    void v19CopiesANumericPropsAttemptIntoTheColumnAndLeavesAnyOtherValueAtOne() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("18").load().migrate();
        String insert = "insert into messages(id, step, flow, step_name, outcome, props, body_hash, body_size) values ($1, 1, 'shop/orders', 'partner', 'ok', $2::jsonb, "
                + "'\\x0000000000000001'::bytea, 1)";
        java.util.Map<String, io.vertx.core.json.JsonObject> props = java.util.Map.of("m-num", new io.vertx.core.json.JsonObject().put("attempt", 2),
                "m-str", new io.vertx.core.json.JsonObject().put("attempt", "x"), "m-two", new io.vertx.core.json.JsonObject().put("attempt", "2"),
                "m-zero", new io.vertx.core.json.JsonObject().put("attempt", 0), "m-none", new io.vertx.core.json.JsonObject());
        for (var row : props.entrySet()) pool.preparedQuery(insert).execute(io.vertx.sqlclient.Tuple.of(row.getKey(), row.getValue())).await();
        assertEquals(java.util.List.of("object"), pool.query("select distinct jsonb_typeof(props) from messages").execute().await().stream().map(x -> x.getString(0)).toList(),
                "fixture: every row's props is a JSON object");

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(34, r.migrationsExecuted(), "V19, V20, V21, V22, V23, V24, V25, V26, V27, V28, V29, V30, V31, V32, V33, V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V18, whatever the props held");
        java.util.Map<String, Integer> column = new java.util.TreeMap<>();
        for (Row row : pool.query("select id, attempt from messages").execute().await()) column.put(row.getString(0), row.getInteger(1));
        assertEquals(java.util.Map.of("m-num", 2, "m-str", 1, "m-two", 1, "m-zero", 1, "m-none", 1), column,
                "a numeric props attempt of at least 1 is copied; a string, a 0 or none stays 1");
        dev.rail8.runtime.store.PgMessageStore store = new dev.rail8.runtime.store.PgMessageStore(pool, new dev.rail8.runtime.time.VertxTimer(vertx),
                new dev.rail8.core.batch.BatchingWriter.Options(100, java.time.Duration.ofMillis(10), 2, 1000));
        try {
            dev.rail8.core.record.Snapshot num = store.timeline("m-num").await().getFirst();
            assertEquals(2, num.attempt(), "m-num's timeline shows attempt 2");
            dev.rail8.core.record.Snapshot str = store.timeline("m-str").await().getFirst();
            assertEquals(1, str.attempt(), "m-str's timeline reads, attempt 1");
            assertEquals("x", str.props().asMap().get("attempt"), "its props as they were");
            assertEquals(1, store.timeline("m-two").await().getFirst().attempt());
        } finally {
            store.close();
        }
    }

    /** FIX-175 r2 (R2, implementer's case): V19's {@code check (attempt >= 1)} refuses an attempt below 1 (23514); witness: 1 and 2 are taken. */
    @Test
    @Order(18)
    void v19RefusesAMessagesRowWhoseAttemptIsBelowOne() {
        Migrations.migrate(url, pg.getUsername(), pg.getPassword());
        String insert = "insert into messages(id, step, flow, body_hash, attempt) values ('m-a', 1, 'shop/orders', '\\x01', $1)";
        for (int below : new int[] {0, -1}) {
            assertEquals("23514", sqlState(() -> pool.preparedQuery(insert).execute(io.vertx.sqlclient.Tuple.of(below)).await()), "attempt " + below + " is a check violation");
        }
        for (int ok : new int[] {1, 2}) pool.preparedQuery(insert).execute(io.vertx.sqlclient.Tuple.of(ok)).await();
        assertEquals(2L, pool.query("select count(*) from messages where id = 'm-a'").execute().await().iterator().next().getLong(0), "witness: attempts 1 and 2 are rows");
    }

    /**
     * V20 adds {@code work.stopped_at timestamptz}, nullable: on a database at V19 a held keyed row and an unkeyed row keep what they
     * had and are not stopped. Only a held keyed row may be stopped: the check refuses the mark on a row that is not held or has no
     * key (23514), and the partial index {@code work_stopped} holds the stopped rows by seq.
     */
    @Test
    @Order(19)
    void v20AddsTheWorkRowsStoppedAtNullForEveryEarlierRowAndStopsOnlyAHeldKeyedRow() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("19").load().migrate();
        long held = pool.query("insert into work(id, flow, step, partition_key, attempts, held_at) values ('m-1', 'shop/orders', 1, 'K', 2, now()) returning seq")
                .execute().await().iterator().next().getLong(0);
        long unkeyed = pool.query("insert into work(id, flow, step, attempts) values ('m-2', 'shop/orders', 1, 1) returning seq")
                .execute().await().iterator().next().getLong(0);

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(33, r.migrationsExecuted(), "V20, V21, V22, V23, V24, V25, V26, V27, V28, V29, V30, V31, V32, V33, V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V19");
        assertEquals("52", r.schemaVersion());
        assertEquals("timestamp with time zone", columnsOf("work").get("stopped_at"), "V20: work.stopped_at timestamptz, nullable: " + columnsOf("work"));
        assertEquals(2L, pool.query("select count(*) from work where stopped_at is null").execute().await().iterator().next().getLong(0),
                "a row of V19 is not stopped");
        String stop = "update work set stopped_at = now() where seq = $1";
        assertEquals("23514", sqlState(() -> pool.preparedQuery(stop).execute(io.vertx.sqlclient.Tuple.of(unkeyed)).await()), "an unkeyed row stops no key");
        pool.preparedQuery("update work set partition_key = 'J' where seq = $1").execute(io.vertx.sqlclient.Tuple.of(unkeyed)).await();
        assertEquals("23514", sqlState(() -> pool.preparedQuery(stop).execute(io.vertx.sqlclient.Tuple.of(unkeyed)).await()), "nor a keyed row that is not held");
        assertEquals(1, pool.preparedQuery(stop).execute(io.vertx.sqlclient.Tuple.of(held)).await().rowCount(), "witness: a held keyed row is stopped");
        assertEquals("23514", sqlState(() -> pool.preparedQuery("update work set held_at = null where seq = $1").execute(io.vertx.sqlclient.Tuple.of(held)).await()),
                "a stopped row stays held: a release of it is refused");
        java.util.Map<String, String> defs = new java.util.HashMap<>();
        for (Row x : pool.query("select indexname, indexdef from pg_indexes where schemaname = 'public'").execute().await()) defs.put(x.getString(0), x.getString(1));
        assertTrue(String.valueOf(defs.get("work_stopped")).endsWith("(seq) WHERE (stopped_at IS NOT NULL)"), "the stopped rows by seq, partial: " + defs.get("work_stopped"));
    }

    /**
     * V23 adds {@code messages.log jsonb}, nullable: on a database at V22 a {@code messages} row keeps what it had and has no
     * lines; a row written with lines keeps them.
     */
    @Test
    @Order(20)
    void v23AddsMessagesLogNullForEveryEarlierRow() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("22").load().migrate();
        pool.query("insert into messages(id, step, flow, step_name, body_hash) values ('m-old', 1, 'shop/orders', 'partner', '\\x01')").execute().await();

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(30, r.migrationsExecuted(), "V23, V24, V25, V26, V27, V28, V29, V30, V31, V32, V33, V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V22");
        assertEquals("52", r.schemaVersion());
        assertEquals("jsonb", columnsOf("messages").get("log"), "V23: messages.log jsonb, nullable: " + columnsOf("messages"));
        assertEquals(1L, pool.query("select count(*) from messages where id = 'm-old' and log is null").execute().await().iterator().next().getLong(0),
                "a row of V22 has no lines");
        pool.query("insert into messages(id, step, flow, step_path, body_hash, log) values ('m-new', 1, 'shop/orders', 'partner', '\\x01', "
                + "'{\"lines\": [], \"dropped\": 1}')").execute().await();
        assertEquals(1L, pool.query("select (log->>'dropped')::bigint from messages where id = 'm-new'").execute().await().iterator().next().getLong(0));
    }

    /**
     * V26 moves {@code deployments} to deploys from git: on a database at V25 holding a row that names an archive, the migration
     * deletes it, drops {@code revision} and {@code archive_sha256}, and adds {@code repository}, {@code commit} (40 lower-case hex
     * digits) and {@code content} ({@code sha256:} and 64 lower-case hex digits), each not null and the last two checked.
     */
    @Test
    @Order(21)
    void v26DeletesTheArchiveRowsAndRecordsTheRepositoryCommitAndContent() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("25").load().migrate();
        String sha = "0123456789abcdef".repeat(4);
        pool.preparedQuery("insert into deployments(package, version, revision, archive_sha256, deployed_at) values ($1, $2, $3, $4, now())")
                .execute(io.vertx.sqlclient.Tuple.of("shop", "1.0.0", "r1", sha)).await();

        org.flywaydb.core.api.output.MigrateResult r = org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword())
                .locations(Migrations.LOCATION).target("26").load().migrate();

        assertEquals(1, r.migrationsExecuted, "V26 on top of V25");
        assertEquals("26", r.targetSchemaVersion);
        assertEquals(0L, pool.query("select count(*) from deployments").execute().await().iterator().next().getLong(0), "the row that named an archive is gone");
        assertEquals(List.of("package", "version", "deployed_at", "dependencies", "repository", "commit", "content"), List.copyOf(columnsOf("deployments").keySet()),
                "V26: the archive's columns gone, the commit's added");
        for (String column : List.of("repository", "commit", "content")) assertEquals("text not null", columnsOf("deployments").get(column), column);
        String commit = "0123456789abcdef0123456789abcdef01234567";
        String content = "sha256:" + sha;
        String insert = "insert into deployments(package, version, repository, commit, content, deployed_at) values ($1, '1.0.0', 'shop', $2, $3, now())";
        pool.preparedQuery(insert).execute(io.vertx.sqlclient.Tuple.of("shop", commit, content)).await();
        for (String bad : List.of(commit.toUpperCase(java.util.Locale.ROOT), commit.substring(1), commit + "0", "main")) {
            assertEquals("23514", sqlState(() -> pool.preparedQuery(insert).execute(io.vertx.sqlclient.Tuple.of("other", bad, content)).await()),
                    "commit '" + bad + "' is refused by the check: 40 lower-case hex digits only");
        }
        for (String bad : List.of(sha, "sha256:" + sha.toUpperCase(java.util.Locale.ROOT), "sha256:" + sha.substring(1), "sha512:" + sha)) {
            assertEquals("23514", sqlState(() -> pool.preparedQuery(insert).execute(io.vertx.sqlclient.Tuple.of("other", commit, bad)).await()),
                    "content '" + bad + "' is refused by the check");
        }
        assertEquals(1L, pool.query("select count(*) from deployments").execute().await().iterator().next().getLong(0), "only the valid row was written");
    }

    /**
     * V30 adds {@code tokens} and {@code token_ceiling}, one row of 365 days. A token's id is 16 lower-case hex digits, its name a
     * lower-case word, its fingerprint 32 bytes, and it expires after its issue and 8,760 hours after it at the latest, in any
     * session's time zone (23514); its name is unique among the user's unrevoked tokens (23505). The ceiling is one row of 1 to
     * 365 days.
     */
    @Test
    @Order(22)
    void v30AddsTheTokensAndTheirCeiling() {
        Migrations.migrate(url, pg.getUsername(), pg.getPassword());
        Row ceiling = pool.query("select only_row, max_days from token_ceiling").execute().await().iterator().next();
        assertEquals(List.of(true, 365), List.of(ceiling.getBoolean(0), ceiling.getInteger(1)));
        long user = pool.query("insert into users (name, kind, source, created_at, created_by) values ('ci-deploy', 'technical', 'rail8', now(), 'root')"
                + " returning id").execute().await().iterator().next().getLong(0);
        java.time.OffsetDateTime issued = java.time.OffsetDateTime.parse("2026-03-28T11:00:00Z");   // Prague's clocks go forward within its year
        java.time.OffsetDateTime year = issued.plusHours(8760);
        String fingerprint = "ab".repeat(32);
        java.util.function.Consumer<io.vertx.sqlclient.Tuple> insert = row -> pool.withTransaction(c -> c.query("set local time zone 'Europe/Prague'")
                .execute().compose(x -> c.preparedQuery("insert into tokens (id, user_id, name, fingerprint, created_at, created_by, expires_at, revoked_at)"
                        + " values ($1, $2, $3, decode($4, 'hex'), $5, 'root', $6, $7)").execute(row))).await();

        insert.accept(io.vertx.sqlclient.Tuple.of("00000000000000a1", user, "pipeline", fingerprint, issued, year, null));
        insert.accept(io.vertx.sqlclient.Tuple.of("00000000000000a2", user, "pipeline", fingerprint, issued, year, issued));
        assertEquals("23505", sqlState(() -> insert.accept(io.vertx.sqlclient.Tuple.of("00000000000000a3", user, "pipeline", fingerprint, issued, year, null))),
                "a second unrevoked token of the name");
        List<io.vertx.sqlclient.Tuple> refused = List.of(
                io.vertx.sqlclient.Tuple.of("00000000000000A4", user, "nightly", fingerprint, issued, year, null),
                io.vertx.sqlclient.Tuple.of("00000000000000a4", user, "-nightly", fingerprint, issued, year, null),
                io.vertx.sqlclient.Tuple.of("00000000000000a4", user, "nightly", "ab".repeat(31), issued, year, null),
                io.vertx.sqlclient.Tuple.of("00000000000000a4", user, "nightly", fingerprint, issued, issued, null),
                io.vertx.sqlclient.Tuple.of("00000000000000a4", user, "nightly", fingerprint, issued, year.plusSeconds(1), null));
        for (io.vertx.sqlclient.Tuple row : refused) assertEquals("23514", sqlState(() -> insert.accept(row)), row.deepToString());
        assertEquals(2L, pool.query("select count(*) from tokens").execute().await().iterator().next().getLong(0), "only the valid rows were written");

        for (int days : new int[] {0, 366}) {
            assertEquals("23514", sqlState(() -> pool.query("update token_ceiling set max_days = " + days).execute().await()), days + " days");
        }
        assertEquals("23514", sqlState(() -> pool.query("insert into token_ceiling values (false, 30)").execute().await()), "a second row");
        assertEquals("23505", sqlState(() -> pool.query("insert into token_ceiling values (true, 30)").execute().await()), "a second row");
    }

    /**
     * V34 leaves the store as the only source of a secret: on a database at V33 with a node that recorded its variables and a
     * record whose uses are known, the migration drops {@code nodes.secret_variables} and marks every record's uses unknown, so the
     * node's next restore of each package writes them anew.
     */
    @Test
    @Order(23)
    void v34DropsTheNodesVariablesAndMarksEveryRecordsUsesUnknown() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("33").load().migrate();
        pool.query("insert into nodes(node, epoch, lease_until, secret_variables) values ('node-1', 1, now(), '{RAIL8_SECRET_X}')").execute().await();
        pool.preparedQuery("insert into deployments (package, version, repository, commit, content, deployed_at, at_least_once, secret_uses_known)"
                + " values ('shop', '1.0.0', 'shop', $1, $2, now(), '{}', true)").execute(io.vertx.sqlclient.Tuple.of("0".repeat(40), "sha256:" + "0".repeat(64))).await();

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(19, r.migrationsExecuted(), "V34, V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V33");
        assertEquals("52", r.schemaVersion());
        assertFalse(columnsOf("nodes").containsKey("secret_variables"), "V34 drops the node's variables: " + columnsOf("nodes"));
        assertEquals(1L, pool.query("select count(*) from nodes").execute().await().iterator().next().getLong(0), "the node's row stays");
        assertEquals(false, pool.query("select secret_uses_known from deployments").execute().await().iterator().next().getBoolean(0),
                "the record's uses are unknown until the next restore writes them");
    }

    /**
     * V35 adds the configuration store: on a database at V34 with a record, {@code config_store} holds its one row at generation
     * 0 with mocks not allowed, the record's {@code config_generation} is null, and the tables a deploy fills are empty.
     */
    @Test
    @Order(24)
    void v35AddsTheConfigurationStoreAndLeavesEveryRecordUnchecked() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("34").load().migrate();
        pool.preparedQuery("insert into deployments (package, version, repository, commit, content, deployed_at, at_least_once)"
                + " values ('shop', '1.0.0', 'shop', $1, $2, now(), '{}')").execute(io.vertx.sqlclient.Tuple.of("0".repeat(40), "sha256:" + "0".repeat(64))).await();

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(18, r.migrationsExecuted(), "V35, V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V34");
        Row head = pool.query("select count(*), min(generation), bool_or(mocks_allowed) from config_store").execute().await().iterator().next();
        assertEquals(1L, head.getLong(0), "one row");
        assertEquals(0L, head.getLong(1));
        assertEquals(false, head.getBoolean(2), "mocks are not allowed until an administrator allows them");
        assertTrue(pool.query("select config_generation from deployments").execute().await().iterator().next().getValue(0) == null,
                "a record written before it was checked against no configuration");
        assertEquals(0L, pool.query("select (select count(*) from deployment_systems) + (select count(*) from deployment_connection_uses)")
                .execute().await().iterator().next().getLong(0));
    }

    /**
     * V36 adds what each node holds of the configuration: on a database at V35 with a node, the node's row stays with the six
     * columns empty, and a user may now hold the connection administrator and the party administrator (V36's partner
     * administrator, named so by V47), nothing else new.
     */
    @Test
    @Order(25)
    void v36AddsWhatEachNodeHoldsOfTheConfigurationAndTheTwoRoles() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("35").load().migrate();
        pool.query("insert into nodes(node, epoch, lease_until) values ('node-1', 1, now())").execute().await();
        long user = pool.query("insert into users(name, kind, source, created_at, created_by) values ('ops', 'technical', 'rail8', now(), 'root') returning id").execute().await()
                .iterator().next().getLong(0);

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(17, r.migrationsExecuted(), "V36, V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V35");
        java.util.Map<String, String> nodes = columnsOf("nodes");
        assertEquals(java.util.Map.of("config_generation", "bigint", "config_stamp", "bigint", "config_epoch", "bigint",
                "config_read_at", "timestamp with time zone", "config_refused", "text[]", "config_refused_count", "integer"),
                nodes.entrySet().stream().filter(e -> e.getKey().startsWith("config_"))
                        .collect(java.util.stream.Collectors.toMap(java.util.Map.Entry::getKey, java.util.Map.Entry::getValue)),
                "the nodes' columns of the configuration: " + nodes);
        Row node = pool.query("select config_generation, config_refused from nodes").execute().await().iterator().next();
        assertTrue(node.getValue(0) == null && node.getValue(1) == null, "a node reports once it has read the store");
        String grant = "insert into direct_roles(user_id, role, scope, granted_at, granted_by, granted_via) values ($1, $2, 'installation', now(), 'root', 'session')";
        for (String role : List.of("connection-administrator", "party-administrator")) {
            pool.preparedQuery(grant).execute(io.vertx.sqlclient.Tuple.of(user, role)).await();
        }
        assertEquals("23514", sqlState(() -> pool.preparedQuery(grant).execute(io.vertx.sqlclient.Tuple.of(user, "partner")).await()),
                "a role the platform does not know is still refused");
    }

    static final String V37_ARRIVALS = "CREATE INDEX messages_arrivals ON public.messages USING btree (started_at, id) INCLUDE (flow, step_path) "
            + "WHERE ((step = 0) AND (attempt = 1))";
    static final String V37_ATTEMPTS = "CREATE INDEX messages_attempts ON public.messages USING btree (started_at, id, attempt) INCLUDE (outcome) "
            + "WHERE ((outcome = 'failed'::text) OR (attempt > 1))";

    /**
     * V37 on a database at V36 with a row in every set the status reads: the indexes of {@code messages} are those of V36 with the
     * arrivals index built again with its two included columns and the index of failed and retried rows added, nothing else
     * changed, the table's autovacuum after inserts is set, and every row is still there.
     */
    @Test
    @Order(26)
    void v37BuildsTheArrivalsIndexAgainAndAddsTheAttemptsIndexAndTheTablesAutovacuumSetting() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("36").load().migrate();
        java.util.Map<String, String> before = indexesOf("messages");
        pool.query("insert into messages(id, step, attempt, flow, step_name, outcome, started_at, body_hash) values "
                + "('m1', 0, 1, 'f', 'ingress', 'ok', now(), '\\x00'), ('m1', 1, 1, 'f', 'send', 'failed', now(), '\\x00'), "
                + "('m1', 0, 2, 'f', 'ingress', 'ok', now(), '\\x00')").execute().await();
        pool.query("insert into dlq(id, flow, stage, step, error) values ('m2', 'f', 'send', 1, 'down')").execute().await();
        pool.query("insert into work(id, flow, step) values ('m3', 'f', 0)").execute().await();
        pool.query("insert into audit(at, actor, action, subject, detail) values (now(), 'ops', 'message.cancel', 'message/m4', '{}')").execute().await();

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(16, r.migrationsExecuted(), "V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V36");
        java.util.Map<String, String> expected = new java.util.TreeMap<>();
        before.forEach((name, def) -> expected.put(name, def.replace("step_name", "step_path")));   // V50 renames the column
        expected.put("messages_arrivals", V37_ARRIVALS);
        expected.put("messages_attempts", V37_ATTEMPTS);
        assertEquals(expected, indexesOf("messages"), "the arrivals index built again, the attempts index added, nothing else");
        assertEquals(List.of("autovacuum_vacuum_insert_scale_factor=0", "autovacuum_vacuum_insert_threshold=500000"), options("messages"));
        assertEquals(3, pool.query("select count(*) from messages").execute().await().iterator().next().getLong(0), "every row kept");
    }

    /** V37 on an empty database at V36 ends as on one with rows. */
    @Test
    @Order(27)
    void v37OnAnEmptyDatabaseEndsTheSame() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("36").load().migrate();

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(16, r.migrationsExecuted(), "V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51 and V52 on top of V36");
        assertEquals(V37_ARRIVALS, indexesOf("messages").get("messages_arrivals"));
        assertEquals(V37_ATTEMPTS, indexesOf("messages").get("messages_attempts"));
        assertEquals(List.of("autovacuum_vacuum_insert_scale_factor=0", "autovacuum_vacuum_insert_threshold=500000"), options("messages"));
    }

    /**
     * V37 drops only the arrivals index of the {@code messages} it migrates. Two installations share the database, {@code a} and
     * {@code b}, each at V36, and the role's search path is {@code a, b}. A's history is at V36 but its {@code messages} has neither
     * {@code messages_arrivals} nor {@code messages_attempts}, as a committed prefix of V37 leaves it; B has V25's index. The node's
     * migration run fails with V37's message, B keeps its {@code messages_arrivals}, and A's indexes are unchanged.
     */
    @Test
    @Order(28)
    void v37FailsWhereItsMessagesHasNoArrivalsIndexAndLeavesAnotherSchemasIndexAlone() throws SQLException {
        pool.query("create schema a").execute().await();
        pool.query("create schema b").execute().await();
        for (String schema : List.of("a", "b")) {
            org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).schemas(schema).locations(Migrations.LOCATION).target("36").load().migrate();
        }
        pool.query("drop index a.messages_arrivals").execute().await();
        String database = url.substring(url.lastIndexOf('/') + 1).replaceFirst("\\?.*", "");
        try (Connection admin = DriverManager.getConnection(url, pg.getUsername(), pg.getPassword()); Statement set = admin.createStatement()) {
            set.execute("alter role \"" + pg.getUsername() + "\" in database \"" + database + "\" set search_path = a, b");
        }
        java.util.Map<String, String> aBefore = indexesOf("a", "messages");
        java.util.Map<String, String> bBefore = indexesOf("b", "messages");
        assertTrue(bBefore.containsKey("messages_arrivals"), "fixture: B has V25's index: " + bBefore);

        org.flywaydb.core.api.FlywayException failed = org.junit.jupiter.api.Assertions.assertThrows(org.flywaydb.core.api.FlywayException.class,
                () -> Migrations.migrate(url, pg.getUsername(), pg.getPassword()));

        assertTrue(String.valueOf(failed.getMessage()).contains("messages has no index messages_arrivals: this database is not at V36 as V37 expects; "
                + "rebuild it (docker compose down -v)"), String.valueOf(failed.getMessage()));
        assertEquals(bBefore, indexesOf("b", "messages"), "B keeps its messages_arrivals");
        assertEquals(aBefore, indexesOf("a", "messages"), "A's indexes are unchanged");
        assertEquals(List.of(), options("a.messages"), "nothing of V37 stays on A");
    }

    /**
     * V47 on a database at V46 that holds no party: a user's partner administrator is the party administrator, the audit's
     * action {@code config.partners} is {@code config.parties} and its subject {@code config/partner/acme} is
     * {@code config/party/acme}, any other row unchanged; afterwards the old role and the old kind are refused and the new ones taken.
     */
    @Test
    @Order(29)
    void v47RenamesThePartnerToTheParty() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("46").load().migrate();
        long user = pool.query("insert into users(name, kind, source, created_at, created_by) values ('ops', 'technical', 'rail8', now(), 'root') returning id").execute().await()
                .iterator().next().getLong(0);
        String grant = "insert into role_assignments(user_id, role, scope, granted_at, granted_by, granted_via) values ($1, $2, 'installation', now(), 'root', 'session')";
        for (String role : List.of("partner-administrator", "operator")) pool.preparedQuery(grant).execute(io.vertx.sqlclient.Tuple.of(user, role)).await();
        String audit = "insert into audit(at, actor, action, subject, detail) values (now(), 'ops', $1, $2, '{}')";
        pool.preparedQuery(audit).execute(io.vertx.sqlclient.Tuple.of("config.partners", "config/partner/acme")).await();
        pool.preparedQuery(audit).execute(io.vertx.sqlclient.Tuple.of("config.connections", "config/system/acme/erp")).await();

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(6, r.migrationsExecuted(), "V47, V48, V49, V50, V51 and V52 on top of V46");
        List<String> roles = new java.util.ArrayList<>();
        for (Row row : pool.query("select role from direct_roles order by role").execute().await()) roles.add(row.getString(0));
        assertEquals(List.of("operator", "party-administrator"), roles);
        List<String> audited = new java.util.ArrayList<>();
        for (Row row : pool.query("select action || ' ' || subject from audit order by id").execute().await()) audited.add(row.getString(0));
        assertEquals(List.of("config.parties config/party/acme", "config.connections config/system/acme/erp"), audited);
        String renamed = grant.replace("role_assignments", "direct_roles");
        assertEquals("23514", sqlState(() -> pool.preparedQuery(renamed).execute(io.vertx.sqlclient.Tuple.of(user, "partner-administrator")).await()),
                "the old role is refused");
        String party = "insert into config_objects(kind, key, incarnation, revision, name, name_fold, scope) values ($1, 'acme', 1, 0, 'ACME', 'acme', '')";
        assertEquals("23514", sqlState(() -> pool.preparedQuery(party).execute(io.vertx.sqlclient.Tuple.of("partner")).await()), "the old kind is refused");
        pool.preparedQuery(party).execute(io.vertx.sqlclient.Tuple.of("party")).await();
    }

    /** V47 on a database at V46 that holds a party: it stops, saying how to rebuild the database, and the party keeps its kind. */
    @Test
    @Order(30)
    void v47StopsOnADatabaseThatHoldsAParty() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("46").load().migrate();
        pool.query("insert into config_objects(kind, key, incarnation, revision, name, name_fold, scope) values ('partner', 'acme', 1, 0, 'ACME', 'acme', '')")
                .execute().await();

        org.flywaydb.core.api.FlywayException failed = org.junit.jupiter.api.Assertions.assertThrows(org.flywaydb.core.api.FlywayException.class,
                () -> Migrations.migrate(url, pg.getUsername(), pg.getPassword()));

        assertTrue(String.valueOf(failed.getMessage()).contains("rebuild the database. The quickstart, from the repository root: docker compose down -v"),
                String.valueOf(failed.getMessage()));
        assertEquals("partner", pool.query("select kind from config_objects").execute().await().iterator().next().getString(0));
    }

    /**
     * V50 on a database at V49: {@code messages.step_name} becomes {@code step_path} with every row as it was, the old run name
     * kept, and the indexes over it keep their columns; {@code step_labels} is keyed by flow and commit.
     */
    @Test
    @Order(31)
    void v50RenamesTheStepColumnKeepingEveryRowAndAddsTheLabels() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("49").load().migrate();
        pool.query("insert into messages(id, step, flow, step_name, started_at, body_hash) values ('m-old', 0, 'shop/orders', 'ingress', now(), '\\x01'),"
                + " ('m-old', 1, 'shop/orders', 'enrich/map', now(), '\\x01')").execute().await();
        java.util.Map<String, String> before = indexesOf("messages");

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(3, r.migrationsExecuted(), "V50, V51 and V52 on top of V49");
        List<String> kept = new java.util.ArrayList<>();
        for (Row row : pool.query("select step_path from messages order by step").execute().await()) kept.add(row.getString(0));
        assertEquals(List.of("ingress", "enrich/map"), kept, "a row written before keeps the name of its time");
        assertTrue(!columnsOf("messages").containsKey("step_name"), columnsOf("messages").toString());
        java.util.Map<String, String> after = indexesOf("messages");
        assertEquals(before.keySet(), after.keySet(), "no index is added or dropped");
        assertTrue(after.get("messages_flow_step").endsWith("(flow, step_path, started_at, id)"), after.get("messages_flow_step"));
        assertEquals("PRIMARY KEY (flow, commit)", primaryKey("step_labels"));
        assertEquals(java.util.Set.of("flow", "commit", "labels", "written_at", "retired_at"), columnsOf("step_labels").keySet());
    }

    /**
     * V51 and V52 on a database at V50: every direct role is kept with an id of the assignments' sequence, the bridge's marker
     * keeps its state, the format is 0 and the directory's age 24 hours; an assignment refuses the shape of a direct role, a
     * name without its kind and a team's administration without its team part.
     */
    @Test
    @Order(32)
    void v51AndV52KeepEveryDirectRoleAndAddTheAccessModel() {
        org.flywaydb.core.Flyway.configure().dataSource(url, pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("50").load().migrate();
        long user = pool.query("insert into users(name, kind, source, created_at, created_by) values ('ops', 'person', 'rail8', now(), 'root') returning id").execute().await()
                .iterator().next().getLong(0);
        String grant = "insert into role_assignments(user_id, role, scope, granted_at, granted_by, granted_via) values ($1, $2, 'installation', now(), 'root', 'session')";
        for (String role : List.of("operator", "developer")) pool.preparedQuery(grant).execute(io.vertx.sqlclient.Tuple.of(user, role)).await();
        pool.query("update admin_bridge set open = false").execute().await();

        Migrations.Result r = Migrations.migrate(url, pg.getUsername(), pg.getPassword());

        assertEquals(2, r.migrationsExecuted(), "V51 and V52 on top of V50");
        List<String> roles = new java.util.ArrayList<>();
        java.util.Set<Long> ids = new java.util.HashSet<>();
        for (Row row : pool.query("select role, id from direct_roles order by role").execute().await()) {
            roles.add(row.getString(0));
            ids.add(row.getLong(1));
        }
        assertEquals(List.of("developer", "operator"), roles, "nobody's rights change");
        assertEquals(2, ids.size(), "each its own id");
        assertEquals(false, pool.query("select open from bridge_marker").execute().await().iterator().next().getBoolean(0));
        assertEquals(0, pool.query("select format from access_format").execute().await().iterator().next().getInteger(0));
        assertEquals(86400L, pool.query("select extract(epoch from max_age)::bigint from directory_age").execute().await().iterator().next().getLong(0));
        long fresh = pool.query("insert into direct_roles(user_id, role, scope, granted_at, granted_by, granted_via) values (" + user
                + ", 'message-bodies', 'installation', now(), 'root', 'session') returning id").execute().await().iterator().next().getLong(0);
        assertTrue(!ids.contains(fresh), "a new direct role takes the sequence's next id");

        String assign = "insert into assignments(user_id, role, team, kind, pattern, managed_by, not_after, granted_at, granted_by)"
                + " values (" + user + ", $1, $2, $3, $4, $5, $6, now(), 'root')";
        java.util.function.Function<Object[], io.vertx.sqlclient.Tuple> args = v -> io.vertx.sqlclient.Tuple.from(v);
        long scoped = pool.preparedQuery(assign + " returning id").execute(args.apply(new Object[] {"developer", null, "package", "czint-orders", null, null}))
                .await().iterator().next().getLong(0);
        assertTrue(scoped > fresh, "assignments and direct roles share one sequence");
        assertEquals("23514", sqlState(() -> pool.preparedQuery(assign).execute(args.apply(new Object[] {"developer", null, null, "*", null, null})).await()),
                "that shape is a direct role");
        assertEquals("23514", sqlState(() -> pool.preparedQuery(assign).execute(args.apply(new Object[] {"developer", null, null, "czint-orders", null, null})).await()),
                "a name needs its kind");
        assertEquals("23514", sqlState(() -> pool.preparedQuery(assign).execute(args.apply(new Object[] {"administrator", null, "package", "x", null, null})).await()),
                "the administrator only as a direct role");
        pool.query("insert into teams(name, created_at, created_by) values ('czint', now(), 'root')").execute().await();
        assertEquals("23514", sqlState(() -> pool.preparedQuery(assign).execute(args.apply(new Object[] {"developer", null, "package", "x", "czint", null})).await()),
                "a team's administration keeps the team part");
        assertEquals("23505", sqlState(() -> pool.preparedQuery(assign).execute(args.apply(new Object[] {"developer", null, "package", "czint-orders", null, null})).await()),
                "the same assignment twice");
        String role = "insert into roles(id, title, actions, changed_at, changed_by) values ($1, 'a role', $2, now(), 'root')";
        pool.preparedQuery(role).execute(io.vertx.sqlclient.Tuple.tuple().addString("sixty-four")
                .addArrayOfString(java.util.Collections.nCopies(64, "message.read").toArray(String[]::new))).await();
        assertEquals("23514", sqlState(() -> pool.preparedQuery(role).execute(io.vertx.sqlclient.Tuple.tuple().addString("sixty-five")
                .addArrayOfString(java.util.Collections.nCopies(65, "message.read").toArray(String[]::new))).await()),
                "a role of one's own holds at most 64 actions");
        assertEquals("text", columnsOf("audit").get("team"));
        assertTrue(indexesOf("audit").containsKey("audit_team_at"));
        assertTrue(indexesOf("direct_roles").containsKey("direct_roles_id"));
    }

    /** The indexes of {@code table} in {@code public}: name → definition. */
    private java.util.Map<String, String> indexesOf(String table) {
        return indexesOf("public", table);
    }

    /** The indexes of {@code schema.table}: name → definition. */
    private java.util.Map<String, String> indexesOf(String schema, String table) {
        java.util.Map<String, String> defs = new java.util.TreeMap<>();
        for (Row row : pool.preparedQuery("select indexname, indexdef from pg_indexes where schemaname = $1 and tablename = $2")
                .execute(io.vertx.sqlclient.Tuple.of(schema, table)).await()) {
            defs.put(row.getString(0), row.getString(1));
        }
        return defs;
    }

    /** The storage options of {@code table}, sorted. */
    private List<String> options(String table) {
        Object[] options = pool.preparedQuery("select coalesce(reloptions, '{}') from pg_class where oid = $1::regclass")
                .execute(io.vertx.sqlclient.Tuple.of(table)).await().iterator().next().getArrayOfStrings(0);
        return java.util.Arrays.stream(options).map(String::valueOf).sorted().toList();
    }

    /** {@code table}'s columns in order: name → {@code format_type} and {@code not null} when the column is. */
    private java.util.Map<String, String> columnsOf(String table) {
        java.util.Map<String, String> columns = new java.util.LinkedHashMap<>();
        for (Row c : pool.preparedQuery("select attname::text, format_type(atttypid, atttypmod), attnotnull from pg_attribute "
                + "where attrelid = $1::regclass and attnum > 0 and not attisdropped order by attnum").execute(io.vertx.sqlclient.Tuple.of(table)).await()) {
            columns.put(c.getString(0), c.getString(1) + (c.getBoolean(2) ? " not null" : ""));
        }
        return columns;
    }

    private String primaryKey(String table) {
        return pool.preparedQuery("select pg_get_constraintdef(oid) from pg_constraint where conrelid = $1::regclass and contype = 'p'")
                .execute(io.vertx.sqlclient.Tuple.of(table)).await().iterator().next().getString(0);
    }

    private List<String> indexDefs(String table) {
        List<String> defs = new java.util.ArrayList<>();
        for (Row row : pool.preparedQuery("select indexdef from pg_indexes where schemaname = 'public' and tablename = $1")
                .execute(io.vertx.sqlclient.Tuple.of(table)).await()) {
            defs.add(row.getString(0));
        }
        return defs;
    }

    /** The SQLSTATE of the Postgres error {@code call} fails with. */
    private static String sqlState(org.junit.jupiter.api.function.Executable call) {
        io.vertx.pgclient.PgException e = org.junit.jupiter.api.Assertions.assertThrows(io.vertx.pgclient.PgException.class, call);
        return e.getSqlState();
    }
}
