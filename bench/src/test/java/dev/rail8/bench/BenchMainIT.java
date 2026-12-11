package dev.rail8.bench;

import dev.rail8.testkit.PostgresImage;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The harness end to end on a container (numbers are not recorded from here — only native runs count, CLAUDE.md). */
class BenchMainIT {

    static final SharedPostgres pg = SharedPostgres.database();

    @BeforeAll static void start() { pg.start(); }

    @AfterAll static void stop() { pg.stop(); }

    @Test
    void runsMigratesWritesEveryMessageAndReportsItsJson() throws Exception {
        Path out = Files.createTempDirectory("bench").resolve("it.json");
        int code = BenchMain.run(new String[] {"--host", pg.getHost(), "--port", String.valueOf(pg.getMappedPort(5432)),
                "--db", pg.getDatabaseName(), "--user", pg.getUsername(), "--password", pg.getPassword(),
                "--messages", "500", "--warmup", "50", "--concurrency", "8", "--batch-size", "50", "--window-ms", "5",
                "--commit-concurrency", "2", "--sync-commit", "off", "--name", "it", "--out", out.toString(), "--commit", "test"});
        assertEquals(0, code);
        JsonObject json = new JsonObject(Files.readString(out));
        assertEquals(500, json.getInteger("saved"));
        assertEquals(0, json.getInteger("failed"));
        assertEquals(500L, json.getLong("rowsInMessages"));
        assertEquals("51", json.getString("schemaVersion"), "V1 m1 schema + V2 snapshot columns + V3 DLQ by reference + V4 work attempts + V5 admin paging + V6 bodies + V7 deployments + V8 processed_ids + V9 deployment dependencies + V10 retention indexes + V11 payloads dropped + V12 body journal + V13 journal losses + V14 node lease + V15 work key index + V16 audit + V17 work.max_attempts, dlq.partition_key + V18 nodes.peer_address + V19 messages.attempt + V20 work.stopped_at + V21 work.cancel_audit + V22 processed_ids dropped + V23 messages.log + V24 the index messages_flow_step + V25 the message list + V26 deployments from git + V27 the pool's generation + V28 the marks of retired flows + V29 the users, sessions and login limits + V30 the named tokens and their ceiling + V31 what each node of the pool runs + V32 the devices of the login limit + V33 the secret store + V34 the store as the only source + V35 the configuration store + V36 what each node holds of the configuration + V37 the indexes of the counts by status + V38 the record of what runs per flow + V39 the stored bodies of the configuration are objects + V40 every row of the configuration is one the store reads + V41 the token of a deploy's write + V42 the exclusive right to receive on an input + V43 the rounds of an input + V44 the tag of the row a fast path took + V45 the names of the configuration's objects + V46 the phrases of failures + V47 the party in place of the partner + V48 the feed's transaction column and streams + V49 the end of what the feed shipped before a rebuild + V50 the step paths and their labels + V51 the installation's name");
        assertEquals(false, json.getBoolean("syncCommit"), "observed with show synchronous_commit on a pooled connection, not echoed from the flag");
        // the major of the image this run started (PostgresImage), not a literal: the record reads it from the server
        String major = PostgresImage.name().replaceFirst("^.*:(\\d+).*$", "$1") + ".";
        assertTrue(json.getString("postgres").startsWith(major), "server_version of the container: " + json.getString("postgres"));
        assertEquals("test", json.getString("commit"));
        assertTrue(json.getDouble("p99Ms") >= json.getDouble("p50Ms"));
        assertTrue(json.getDouble("throughputPerSecond") > 0);
        assertTrue(json.getJsonObject("machine").getInteger("cpus") > 0);
    }

    @Test
    void aSecondRunOnTheSameDatabaseStartsFromEmptyTables() throws Exception {
        Path out = Files.createTempDirectory("bench").resolve("again.json");
        int code = BenchMain.run(new String[] {"--host", pg.getHost(), "--port", String.valueOf(pg.getMappedPort(5432)),
                "--db", pg.getDatabaseName(), "--user", pg.getUsername(), "--password", pg.getPassword(),
                "--messages", "100", "--warmup", "0", "--concurrency", "4", "--name", "again", "--out", out.toString()});
        assertEquals(0, code);
        JsonObject json = new JsonObject(Files.readString(out));
        assertEquals(100L, json.getLong("rowsInMessages"), "truncated before the run, no leftovers");
        assertEquals(true, json.getBoolean("syncCommit"), "default is synchronous_commit=on, observed on the server");
    }
}
