package dev.rail8.bench;

import dev.rail8.api.StepFactory;
import dev.rail8.api.Timer;
import dev.rail8.components.http.HttpAdapter;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.node.Node;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.time.VertxTimer;
import dev.rail8.steps.mapping.MappingStepFactory;
import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.testkit.Ports;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.PersonIdent;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The node bench (P1-10a, {@code bench/run.sh} with {@code BENCH_SCENARIOS}): an in-process {@link Node} (env dev, the dir
 * archive store in a temp data directory) over the given Postgres, a bench package committed to a git repository there and
 * deployed through its admin API, and a raw Vert.x
 * HTTP echo on 127.0.0.1 as the partner (it answers every request with the request's bytes). One scenario per run, one JSON
 * document to {@code --out}:
 * <ul>
 *   <li>{@code sync}: HTTP → the sync flow → the echo → the reply, against {@code raw} (the same client straight to the echo,
 *       measured first); the record carries both distributions and {@code overheadP50Ms = p50(sync) − p50(raw)};</li>
 *   <li>{@code ack}: the at-least-once flow's 202 latency (the durable save — the ingress body's journal record forced, then
 *       its rows — included, D-061, CORE-4c2);</li>
 *   <li>{@code worker}: the same flow's items, queued through the ingress and run by its worker: the distribution is each
 *       item's claim → complete, from triggers on {@code work} into an unlogged {@code bench_work_log}; the window runs from
 *       the first request until the queue is empty, and the record adds the ingress' own distribution ({@code ingress}) and
 *       {@code drainTailMs} (the last 202 → the queue empty);</li>
 *   <li>{@code at-most-once}: the at-most-once flow's 202s and the runs behind them: the distribution is every answer's
 *       (202 and 503), the window runs from the first request until every accepted message was recorded, so its throughput
 *       is the runs'; an accepted run that never reached the partner was dropped and counts as an error. The record adds
 *       {@code drainTailMs} (the last 202 → the last message recorded) and {@code commitsPerMessage} and
 *       {@code walSyncsPerMessage} as an ack record does.</li>
 *   <li>{@code exclusive}, {@code exclusive-mixed} and {@code exclusive-fenced}: the at-least-once flow {@code feed} from the
 *       bench's own input that receives on one node at a time ({@link FeedAdapter}), whose messages the bench pushes until the
 *       flow accepts each: alone, beside the http input with half the messages and half the concurrency each, and the same with
 *       the node's fence closed once a third into the feed's messages. The record is the feed input's window, as an ack record
 *       is, with the deliveries and arrivals refused {@code BUSY}, and the http input's window beside it
 *       ({@link Harness#exclusive}).</li>
 * </ul>
 * The flow is {@code [xslt or mapping?, to partner]} ({@code --step}; xslt and mapping send a ~100 KB generated invoice and turn
 * it into the same partner invoice, passthrough sends a one-line one)
 * under {@code --recording}. Its {@code maxInFlight} is {@code --max-in-flight}, by default {@code --concurrency} for
 * at-least-once (the ingress permit is back when the 202 is decided, and the worker runs at most that many items) and
 * {@value #SYNC_PERMITS_PER_CLIENT} times it for sync: a sync message holds its permit until its recording closed, after the
 * reply, so a client's next request comes while earlier ones still hold theirs. At-most-once takes {@code --concurrency} too,
 * so its runs' calls fit the partner's pool; its 202 comes at once, so a closed loop refuses what the runs cannot keep up
 * with, and those 503s are its backpressure. A window counts its 503s
 * ({@code refused}, the flow's admission) apart from its {@code errors} (any other status, a failed request); {@code failed} is
 * both, and the record adds the warm-up's ({@code warmupFailed}). A sync window's wait for its rows fails at once when the
 * node's /health {@code snapshotWriteFailures} rises above its value before the load. The partner's pool has
 * {@code --concurrency} connections, and its target limit (D-099) as many calls as the run sends at once: {@code --concurrency}
 * for sync, the flow's {@code maxInFlight} for at-least-once and at-most-once. Every record carries
 * {@code walBytesPerSecond} ({@code pg_current_wal_lsn} delta), {@code journalBytesPerSecond} (the delta of the node's journal
 * segment files, {@code <journal>/segments}: the bodies are journal records since CORE-4c2, D-105) — both taken once what the
 * window accepted landed (recorded, the work queue empty) and divided by the window's {@code elapsedMs} — and
 * {@code journalGrowthPerHour} (the latter × 3600). Every record also carries the server's commit settings
 * as a session of the run's database reads them from pg_settings ({@link #SETTINGS}, text values) and the node's Postgres pool
 * ({@code poolSize}); an ack record adds {@code commitsPerMessage} (Δ pg_stat_database.xact_commit of the database — the
 * ingress, the worker, the recording and every poll, read-only ones included — over the window's messages) and
 * {@code walSyncsPerMessage} (Δ of the cluster's WAL syncs, {@link DbSampler#WAL_SYNCS}: pg_stat_wal.wal_sync up to
 * Postgres 17, pg_stat_io's WAL fsyncs from 18; 0 under fsync off or an open_* wal_sync_method). Both counters are read after {@link #STATS_FLUSH} without a request on each side of the
 * window: a backend publishes its counts at most once a second while busy and 10 s after it went idle (Postgres 15+; a commit
 * that touched no relation waits for the backend's next one that did), so a read at once would miss the window's last second
 * and count the warm-up's.
 *
 * <p>Before the node starts the run migrates the database, sets {@code synchronous_commit = on} on it (ALTER DATABASE: the
 * node's sessions commit durably whatever the database's default, and a node refuses off), truncates every table but
 * Flyway's history, {@code deploy_pool}, the pool's generation in its one row that a node reads its records with,
 * {@code admin_bridge}, the one row that keeps the open loopback API the run deploys through, and {@code token_ceiling}, the
 * one row of the longest a token lives, and, for
 * {@code worker} only, installs the two triggers (any other run drops them). Arguments: BenchMain's
 * {@code --host --port --db --user --password --messages --warmup --concurrency --name --out --sync-commit --commit} plus
 * {@code --scenario sync|ack|worker} (required), {@code --recording keep|metadata-only} (keep), {@code --step passthrough|xslt|mapping}
 * (passthrough), {@code --max-in-flight} (a positive number), {@code --cpu-sampling off|<ISO-8601 period>} (off: the node's
 * {@code RAIL8_CPU_SAMPLING}, D-094, refused as the node refuses it). {@code --sync-commit} is on or off, and off is refused by the run; a {@code --db} whose name lacks "bench" is
 * refused before anything connects.
 *
 * <p>FIX-108: a sync or ack window also carries {@code processCpuMsPerMessage} (the bench process' CPU time over the window's load
 * — the node, the client and the echo together — per message), and every record carries {@code cpuSampling} and {@code cpu}, the
 * node's {@code GET /admin/flows/bench%2Fbench/cpu} answer once the window settled (cumulative since the node started: the
 * warm-up included).
 *
 * <p>Every closed-loop node window carries {@code processCpuMsPerMessage} and {@code allocatedBytesPerMessage}, the heap bytes
 * the bench process allocated per message: a sync or ack window over its load, a worker or at-most-once window from the first
 * request until what it accepted landed, so the runs behind the 202s are in it.
 *
 * <p>CORE-15: {@code --rate} runs {@code ack}, {@code sync} or {@code at-most-once} open loop ({@link OpenLoop}) after the warm-up instead of the
 * closed-loop window — {@code --ramp}, {@code --window}, {@code --max-outstanding}, {@code --pg-cpu-source} ({@link #open}) —
 * and the record carries its {@code open} object; {@code --scenario echo} runs it at the raw echo alone. bench/RESULTS.md,
 * "Harness: open loop (CORE-15)", says what each field means. CORE-15b: the {@code open} object also carries per-sample series
 * — {@code db} ({@link DbSampler}, on a connection of its own), {@code pgCpu} (the Postgres cluster's CPU) and {@code io}
 * ({@code --io-device}, {@link DiskSampler}) — and the open settle checks the work queue before it counts the recorded
 * messages, once per {@link #SETTLE_PAUSE}.
 *
 * <p>FIX-124: {@code --recording-level none|all} (all) is the flow's {@code recording.level} (none deploys {@code off}: no step
 * is recorded; {@code --recording} stays the payload setting); sync refuses none, its settle counts the recorded rows a sync
 * message would then never write. An open run's settle that misses {@link #DRAIN} keeps the record: its {@code open} object
 * carries {@code settled} ({@link Harness#settleOpen}), and the run exits {@value #EXIT_NOT_SETTLED} once it is written.
 *
 * @since 0.1
 */
public final class NodeBenchMain {

    /**
     * What a run measures; the CLI name is the lower-case name. {@code ECHO} (CORE-15) is the open loop's self-test: the open
     * loop straight at the raw echo, no node and no Postgres — the harness' own ceiling; it needs {@code --rate}.
     */
    public enum Scenario {
        SYNC, ACK, WORKER, AT_MOST_ONCE, ECHO,
        /** The bench's own input that receives on one node at a time ({@link FeedAdapter}), at-least-once, alone. */
        EXCLUSIVE,
        /** That input beside the at-least-once http input, half the concurrency each: the intake's groups mix members of both. */
        EXCLUSIVE_MIXED,
        /** The same as {@code EXCLUSIVE_MIXED}, the node's fence closed once for {@link #FENCE_STALL} a third into the window. */
        EXCLUSIVE_FENCED
    }

    /** The flow's {@code recording.payload}; the CLI name is the lower-case name with a dash. */
    public enum Recording { KEEP, METADATA_ONLY }

    /** The flow's {@code recording.level} (FIX-124): none deploys {@code off}, all {@code all}; the CLI name is the lower-case name. */
    public enum RecordingLevel { NONE, ALL }

    /** The flow's step before {@code to partner}: none, the stylesheet {@link #STYLESHEET}, or the mapping {@link #MAPPING_FILES} hold. */
    public enum Step { PASSTHROUGH, XSLT, MAPPING }

    /**
     * The open loop of CORE-15 ({@code --rate}): {@code rate} requests per second after a linear {@code ramp} from 0, for
     * {@code window}; at most {@code maxOutstanding} requests in flight; the Postgres CPU source ({@link CpuSource}) or null;
     * the block device of Postgres' data directory as /proc/diskstats names it ({@link DiskSampler}, CORE-15b) or null.
     */
    public record Open(int rate, Duration ramp, Duration window, int maxOutstanding, String pgCpuSource, String ioDevice) {}

    /** One run's command line; {@code open} is null for the closed loop. */
    public record Options(Scenario scenario, Recording recording, Step step, int messages, int warmup, int concurrency, int maxInFlight,
                          String name, Path out, boolean syncCommit, String host, int port, String db, String user, String password,
                          String commit, String cpuSampling, Open open, RecordingLevel recordingLevel) {
        /** A closed-loop run that records every step. */
        public Options(Scenario scenario, Recording recording, Step step, int messages, int warmup, int concurrency, int maxInFlight,
                       String name, Path out, boolean syncCommit, String host, int port, String db, String user, String password,
                       String commit, String cpuSampling) {
            this(scenario, recording, step, messages, warmup, concurrency, maxInFlight, name, out, syncCommit, host, port, db, user, password,
                    commit, cpuSampling, null, RecordingLevel.ALL);
        }

        /** A run without CPU sampling. */
        public Options(Scenario scenario, Recording recording, Step step, int messages, int warmup, int concurrency, int maxInFlight,
                       String name, Path out, boolean syncCommit, String host, int port, String db, String user, String password,
                       String commit) {
            this(scenario, recording, step, messages, warmup, concurrency, maxInFlight, name, out, syncCommit, host, port, db, user, password,
                    commit, "off");
        }
    }

    /**
     * How long the fenced scenario holds the node's own {@code nodes} row locked against its renewals at least; with its lease of
     * {@link #FENCED_LEASE} the fence closes half a lease after the last renewal sent before the lock, and opens again with the
     * first one after it.
     */
    static final Duration FENCE_STALL = Duration.ofSeconds(3);
    /** The node's lease in the fenced scenario, renewed every quarter of it; every other scenario keeps the node's default. */
    static final Duration FENCED_LEASE = Duration.ofSeconds(1);
    /** How long the warm-up waits for the feed input's first generation: its holding is granted at the node's next tick. */
    static final Duration FEED_LIVE = Duration.ofSeconds(60);

    /** The flow's and the partner's max body. */
    static final long MAX_BODY_BYTES = 1024 * 1024;
    /** The size the generated invoice of the xslt and mapping steps grows to. */
    static final int XSLT_BODY_BYTES = 100_000;
    /** A sync flow's permits per client request in flight (see the class comment). */
    static final int SYNC_PERMITS_PER_CLIENT = 64;
    /** How long an open-loop request waits for a connection and, once sent, for its answer before it counts as a timeout. */
    static final Duration OPEN_TIMEOUT = Duration.ofSeconds(30);
    /** How long a run waits for what a window accepted to land (recorded, the work queue empty) before it gives up. */
    static final Duration DRAIN = Duration.ofMinutes(10);
    /**
     * The pause between an open settle's probes (CORE-15b, F-27): one second, so the settle's own reads add no load the
     * node's figures would show; a closed-loop settle polls every {@link #POLL} (the worker window ends when its queue is empty).
     */
    static final Duration SETTLE_PAUSE = Duration.ofSeconds(1);
    /** The pause between a closed-loop settle's probes. */
    static final Duration POLL = Duration.ofMillis(5);

    /**
     * Waits, running {@code pause} between looks, until {@code accepted} reaches {@code after} or {@code pushing} turns
     * false; true when it reached {@code after}.
     */
    static boolean awaitAccepted(LongSupplier accepted, long after, BooleanSupplier pushing, Runnable pause) {
        while (accepted.getAsLong() < after) {
            if (!pushing.getAsBoolean()) return false;
            pause.run();
        }
        return true;
    }
    /** The proc root a pid's Postgres CPU is read under ({@link CpuSource#of(String, Path)}). */
    static final Path PROC = Path.of("/proc");
    /** The block devices' counters {@code --io-device} is read from ({@link DiskSampler}). */
    static final Path DISKSTATS = Path.of("/proc/diskstats");
    /** The exit code of a run whose open window's settle did not land within {@link #DRAIN} (FIX-124); 3 is a failed request. */
    static final int EXIT_NOT_SETTLED = 4;
    /** Postgres' idle stats flush (PGSTAT_IDLE_INTERVAL, 10 s) and a margin: after it every backend's counts are published. */
    static final Duration STATS_FLUSH = Duration.ofSeconds(11);
    /** The commit settings every record carries, as pg_settings names them; NodeBenchMain sets none but synchronous_commit. */
    static final List<String> SETTINGS = List.of("synchronous_commit", "commit_delay", "commit_siblings", "wal_sync_method", "fsync",
            "full_page_writes");
    /** The database's commits and the cluster's WAL syncs, as published. */
    static final String COUNTERS = "select (select xact_commit from pg_stat_database where datname = current_database()),"
            + " " + DbSampler.WAL_SYNCS;

    static final String STYLESHEET = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <xsl:template match="/Invoice">
                <PartnerInvoice number="{Id}" currency="{Currency}">
                  <Total><xsl:value-of select="sum(Lines/Line/(Qty * Price))"/></Total>
                  <xsl:for-each select="Lines/Line"><Item sku="{Sku}" amount="{Qty * Price}"/></xsl:for-each>
                </PartnerInvoice>
              </xsl:template>
            </xsl:stylesheet>
            """;

    /**
     * The mapping step's files, as the bench package holds them and as this class' resources under {@code mapping/} hold them: the
     * mapping of the invoice to the partner's, the same target as {@link #STYLESHEET}, and the schemas of both.
     */
    static final List<String> MAPPING_FILES = List.of("flows/transform.mapping.json", "structures/invoice.xsd", "structures/partner-invoice.xsd");

    /** Run before the node starts, on a session of its own (ALTER DATABASE reaches new sessions only). */
    static final String PREPARE = """
            do $$ begin execute format('alter database %I set synchronous_commit = on', current_database()); end $$;
            create unlogged table if not exists bench_work_log (seq bigint not null, event text not null, at timestamptz not null);
            create or replace function bench_work_logged() returns trigger language plpgsql as $f$ begin
              if tg_op = 'DELETE' or new.attempts > old.attempts then
                insert into bench_work_log(seq, event, at) values (old.seq, lower(tg_op), clock_timestamp());
              end if;
              return null;
            end $f$;
            drop trigger if exists bench_claim on work;
            drop trigger if exists bench_complete on work;
            do $$ begin execute (select 'truncate ' || string_agg(format('%I', tablename), ', ') from pg_tables
              where schemaname = current_schema() and tablename not in ('flyway_schema_history', 'deploy_pool', 'admin_bridge', 'token_ceiling', 'secret_store', 'config_store')); end $$;
            """;

    /**
     * A claim raises {@code attempts} (the function logs only those updates); a complete deletes the row. The triggers name no
     * column, so they never hold a migration of {@code work} back; dropping the table drops them.
     */
    static final String WORK_LOG_TRIGGERS = """
            create trigger bench_claim after update on work for each row execute function bench_work_logged();
            create trigger bench_complete after delete on work for each row execute function bench_work_logged();
            """;

    /** Each completed item's last claim → its complete, in nanoseconds (the server's clock, microsecond resolution). */
    static final String CLAIM_TO_COMPLETE = "select (extract(epoch from done.at - max(claim.at)) * 1000000000)::bigint from bench_work_log done"
            + " join bench_work_log claim on claim.seq = done.seq and claim.event = 'update' where done.event = 'delete' group by done.seq, done.at";

    private NodeBenchMain() {}

    public static void main(String[] args) throws Exception {
        int code = run(args);
        if (code != 0) System.exit(code);
    }

    /**
     * The whole run on a virtual thread of its own ({@link Node#start} blocks on Vert.x futures); returns the exit code (0 ok,
     * 3 a request or an item failed, {@value #EXIT_NOT_SETTLED} an open window that did not settle) and rethrows what the run threw. The options are refused before anything connects.
     */
    public static int run(String[] args) throws Exception {
        Options o = options(args);
        if (!o.syncCommit()) {
            throw new IllegalArgumentException("--sync-commit off: a node refuses synchronous_commit off (D-061); the node bench runs with on");
        }
        FutureTask<Integer> run = new FutureTask<>(() -> o.scenario() == Scenario.ECHO ? echo(o) : measure(o));
        Thread.ofVirtual().name("node-bench").start(run).join();
        try {
            return run.get();
        } catch (ExecutionException failed) {
            throw NodeBenchMain.<RuntimeException>sneaky(failed.getCause());
        }
    }

    /**
     * {@code args} as options; an unknown or missing scenario, an unknown recording, recording level or step is refused naming
     * the value and the known ones, and sync or at-most-once with {@code --recording-level none} naming both.
     */
    public static Options options(String[] args) {
        Map<String, String> a = BenchMain.parse(args);
        Scenario scenario = choice(a, "scenario", Scenario.class, null);
        Recording recording = choice(a, "recording", Recording.class, Recording.KEEP);
        RecordingLevel level = choice(a, "recording-level", RecordingLevel.class, RecordingLevel.ALL);
        if ((scenario == Scenario.SYNC || scenario == Scenario.AT_MOST_ONCE) && level == RecordingLevel.NONE) {
            throw new IllegalArgumentException("--scenario " + cli(scenario) + " refuses --recording-level none: its message would record no"
                    + " row, and its settle waits for the recorded rows, so it could never land");
        }
        Step step = choice(a, "step", Step.class, Step.PASSTHROUGH);
        String name = a.getOrDefault("name", "node-" + cli(scenario));
        String syncCommit = a.getOrDefault("sync-commit", "on");
        if (!syncCommit.equals("on") && !syncCommit.equals("off")) throw new IllegalArgumentException("--sync-commit must be on or off, was '" + syncCommit + "'");
        String db = a.getOrDefault("db", "rail8_bench");
        if (!db.contains("bench")) {
            throw new IllegalArgumentException("--db '" + db + "' does not name a bench database (its name contains 'bench'): the run truncates every table in it");
        }
        int concurrency = Integer.parseInt(a.getOrDefault("concurrency", "64"));
        if (beside(scenario) && concurrency < 2) {
            throw new IllegalArgumentException("--scenario " + cli(scenario) + " splits --concurrency between two inputs: it needs at least 2, was " + concurrency);
        }
        String limit = a.get("max-in-flight");
        int maxInFlight = limit == null ? defaultInFlight(scenario, concurrency) : positive("max-in-flight", limit);
        return new Options(scenario, recording, step, Integer.parseInt(a.getOrDefault("messages", "20000")),
                Integer.parseInt(a.getOrDefault("warmup", "1000")), concurrency, maxInFlight, name,
                Path.of(a.getOrDefault("out", "bench/out/" + name + ".json")), syncCommit.equals("on"),
                a.getOrDefault("host", "localhost"), Integer.parseInt(a.getOrDefault("port", "5432")), db,
                a.getOrDefault("user", "rail8"), a.getOrDefault("password", "rail8"),
                a.getOrDefault("commit", System.getenv().getOrDefault("GIT_COMMIT", "unknown")), cpuSampling(a.getOrDefault("cpu-sampling", "off")),
                open(scenario, a), level);
    }

    /** The highest {@code --rate}, the longest {@code --ramp} and the longest {@code --window} (CORE-15). */
    static final int MAX_RATE = 100_000;
    static final Duration MAX_RAMP = Duration.ofMinutes(10);
    static final Duration MAX_WINDOW = Duration.ofHours(1);

    /**
     * The open-loop options, null without {@code --rate} (the closed loop): {@code --rate} 1..{@value #MAX_RATE}, {@code --ramp}
     * PT0S..PT10M (PT1M), {@code --window} PT1S..PT1H (PT10M), {@code --max-outstanding} a positive number (rate × 2 s),
     * {@code --pg-cpu-source} (none) and {@code --io-device} (none). The worker scenario refuses {@code --rate} (its window is the queue's drain), the echo
     * scenario needs it; a value out of its bounds is refused naming the option and the value.
     */
    static Open open(Scenario scenario, Map<String, String> a) {
        String raw = a.get("rate");
        if (raw == null) {
            if (scenario == Scenario.ECHO) throw new IllegalArgumentException("--scenario echo is the open loop's self-test: it needs --rate");
            return null;
        }
        if (scenario == Scenario.WORKER || exclusive(scenario)) {
            throw new IllegalArgumentException("--rate '" + raw + "' is open loop: the " + cli(scenario)
                    + " scenario runs closed loop only (ack, sync, at-most-once or echo take --rate)");
        }
        int rate;
        try {
            rate = Integer.parseInt(raw);
        } catch (NumberFormatException notANumber) {
            rate = 0;
        }
        if (rate < 1 || rate > MAX_RATE) {
            throw new IllegalArgumentException("--rate must be a whole number of messages per second from 1 to " + MAX_RATE + ", was '" + raw + "'");
        }
        Duration ramp = duration(a, "ramp", "PT1M", Duration.ZERO, MAX_RAMP);
        Duration window = duration(a, "window", "PT10M", Duration.ofSeconds(1), MAX_WINDOW);
        String bound = a.get("max-outstanding");
        return new Open(rate, ramp, window, bound == null ? 2 * rate : positive("max-outstanding", bound), a.get("pg-cpu-source"),
                a.get("io-device"));
    }

    /** {@code --key} as an ISO-8601 duration from {@code min} to {@code max} ({@code fallback} when absent); else refused. */
    private static Duration duration(Map<String, String> a, String key, String fallback, Duration min, Duration max) {
        String raw = a.getOrDefault(key, fallback);
        Duration value;
        try {
            value = Duration.parse(raw);
        } catch (java.time.format.DateTimeParseException notADuration) {
            value = min.minusNanos(1);
        }
        if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
            throw new IllegalArgumentException("--" + key + " must be an ISO-8601 duration from " + min + " to " + max + ", was '" + raw + "'");
        }
        return value;
    }

    /** {@code raw} as the node's {@code RAIL8_CPU_SAMPLING}: off, or a period the node takes; refused as the node refuses it. */
    static String cpuSampling(String raw) {
        NodeConfig.from(Map.of("RAIL8_ENV", "dev", "RAIL8_NODE_ID", "node-bench", "RAIL8_CPU_SAMPLING", raw));
        return raw;
    }

    /** Whether {@code scenario} drives the feed input ({@link FeedAdapter}). */
    static boolean exclusive(Scenario scenario) {
        return scenario == Scenario.EXCLUSIVE || beside(scenario);
    }

    /** Whether {@code scenario} drives the feed input and the http input at once. */
    static boolean beside(Scenario scenario) {
        return scenario == Scenario.EXCLUSIVE_MIXED || scenario == Scenario.EXCLUSIVE_FENCED;
    }

    /** The flow's in-flight limit when {@code --max-in-flight} is not given (see the class comment). */
    static int defaultInFlight(Scenario scenario, int concurrency) {
        return scenario == Scenario.SYNC ? SYNC_PERMITS_PER_CLIENT * concurrency : concurrency;
    }

    /** {@code raw} as a positive int; anything else is refused naming {@code --key} and the value. */
    private static int positive(String key, String raw) {
        int value;
        try {
            value = Integer.parseInt(raw);
        } catch (NumberFormatException notANumber) {
            value = 0;
        }
        if (value < 1) throw new IllegalArgumentException("--" + key + " must be a positive number, was '" + raw + "'");
        return value;
    }

    /** {@code value}'s CLI name: lower case, dashes for underscores. */
    static String cli(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    private static <E extends Enum<E>> E choice(Map<String, String> a, String key, Class<E> type, E fallback) {
        String raw = a.get(key);
        List<String> known = Arrays.stream(type.getEnumConstants()).map(NodeBenchMain::cli).toList();
        if (raw == null && fallback == null) throw new IllegalArgumentException("--" + key + " is required: one of " + known);
        if (raw == null) return fallback;
        int index = known.indexOf(raw);
        if (index < 0) throw new IllegalArgumentException("--" + key + " must be one of " + known + ", was '" + raw + "'");
        return type.getEnumConstants()[index];
    }

    static int measure(Options o) throws Exception {
        Migrations.Result migrated = Migrations.migrate("jdbc:postgresql://" + o.host() + ":" + o.port() + "/" + o.db(), o.user(), o.password());
        Vertx vertx = Vertx.vertx();
        Path data = Files.createTempDirectory("rail8-node-bench-");
        try {
            Pool setup = pool(vertx, o, 1);
            try {
                setup.query(PREPARE + (o.scenario() == Scenario.WORKER ? WORK_LOG_TRIGGERS : "")).execute().await();
            } finally {
                setup.close().await();
            }
            Pool pool = pool(vertx, o, 2);   // opened after the ALTER DATABASE: its sessions see what the node's see
            try {
                return report(o, migrated, vertx, pool, data);
            } finally {
                pool.close().await();
            }
        } finally {
            try {
                vertx.close().await();
            } finally {
                delete(data);
            }
        }
    }

    private static int report(Options o, Migrations.Result migrated, Vertx vertx, Pool pool, Path data) throws Exception {
        Buffer body = invoice(o.step() == Step.PASSTHROUGH ? 0 : XSLT_BODY_BYTES);
        int in = freePort();
        AtomicLong receipts = new AtomicLong();
        HttpServer echo = echo(vertx, receipts);
        HttpClientAgent client = client(vertx, o);
        Path repos = Files.createDirectories(data.resolve("repos"));   // beside the node's own files: the node writes none there
        NodeConfig config = nodeConfig(o, data, repos, echo.actualPort(), in);
        Harness h = new Harness(o, vertx, pool, client, body, in, echo.actualPort(), config.journal().dir());
        SaxonXml xml = new SaxonXml();
        JsonObject measured;
        List<StepFactory> steps = new ArrayList<>(xml.steps());
        steps.add(new MappingStepFactory());
        FeedAdapter feed = new FeedAdapter();
        Drain drain = config.feed().isPresent() ? Drain.prepare(pool, feedWaiting()) : null;
        Node node = Node.start(config, vertx, ctx -> List.of(AdapterComponent.begun(new HttpAdapter(), ctx), AdapterComponent.begun(feed, ctx)),
                steps, xml.languages());
        if (drain != null) drain.start();
        try {
            int admin = node.adminPort();
            h.deploy(admin, commit(repos, benchPackage(o, echo.actualPort())));
            long failuresAtStart = h.snapshotWriteFailures(admin);
            boolean http = !exclusive(o.scenario()) || beside(o.scenario());   // the feed input alone warms up nothing else
            int warmupFailed = http ? h.load(in, IN_PATH, o.warmup()).failed() : 0;
            int warmedUp = http ? o.warmup() - warmupFailed : 0;
            if (exclusive(o.scenario())) {
                int feedFailed = feed.push(o.warmup(), o.concurrency(), body, FEED_LIVE, new AtomicLong()).window().failed();
                warmupFailed += feedFailed;
                warmedUp += o.warmup() - feedFailed;
            }
            h.settle(warmedUp, failuresAtStart, DRAIN, h.probe(admin));
            CopiesLoad.Mode copiesMode = CopiesLoad.fromEnv();
            if (copiesMode != null && o.open() == null) throw new IllegalArgumentException("BENCH_COPIES needs the open loop: --rate");
            CopiesLoad copies = copiesMode == null ? null : CopiesLoad.prepare(copiesMode, o, vertx, pool, data.resolve("copies"), repos, COPIES_CORPUS);
            JsonObject copiesRecord = null;
            JsonObject window;
            try {
                // the copies save from the ramp's start to the window's end
                if (copies != null) copies.start(o.open().ramp().plus(o.open().window()));
                window = exclusive(o.scenario()) ? h.exclusive(warmedUp, admin, feed)
                        : o.open() == null ? h.measure(warmedUp, admin, receipts::get) : h.open(warmedUp, admin, receipts);
            } finally {
                // the load started with the ramp: its seconds less the ramp's are the window's
                if (copies != null) copiesRecord = copies.stop().put("rampSeconds", o.open().ramp().toMillis() / 1000.0);
            }
            measured = window.put("warmupFailed", warmupFailed)   // settled too: the node stops with nothing in flight
                    .put("cpu", h.cpu(admin));
            measured.put("copies", copiesRecord);
            measured.put("feed", drain != null);
            if (drain != null) measured.put("feedWaiting", drain.waiting()).put("feedDrainSeconds", drain.await());
        } finally {
            node.close();   // flushes the message store: its rows are in before the record is written
        }
        Row server = pool.query("select current_setting('synchronous_commit'), current_setting('server_version')").execute().await().iterator().next();
        JsonObject json = new JsonObject().put("name", o.name()).put("scenario", cli(o.scenario())).put("recording", cli(o.recording()))
                .put("recordingLevel", cli(o.recordingLevel())).put("step", cli(o.step())).put("warmup", o.warmup())
                .put("concurrency", o.concurrency()).put("maxInFlight", inFlight(o))
                .put("cpuSampling", o.cpuSampling())
                .mergeIn(measured)
                // observed on a session opened as the node's were, not the flag
                .put("syncCommit", "on".equals(server.getString(0))).put("postgres", server.getString(1))
                .put("schemaVersion", migrated.schemaVersion()).put("bodyBytes", body.length()).put("machine", BenchMain.machine())
                .put("date", Instant.now().toString()).put("commit", o.commit()).put("poolSize", config.pg().poolSize())
                .put("intakePoolSize", config.pg().intakePoolSize());   // CORE-17 (D-130 draft): the intake pool's share of poolSize
        for (Row r : pool.query("select name, setting from pg_settings where name in ('" + String.join("', '", SETTINGS) + "')").execute().await()) {
            json.put(r.getString(0), r.getString(1));
        }
        return write(o, json);
    }

    /**
     * The echo self-test (CORE-15, {@code --scenario echo}): a closed-loop warm-up of {@code --warmup} requests at the raw echo,
     * then the open loop straight at it — no node, no Postgres. The record carries the {@code open} object; the node's CPU is
     * null (there is none).
     */
    static int echo(Options o) throws IOException {
        Vertx vertx = Vertx.vertx();
        try {
            AtomicLong receipts = new AtomicLong();
            int port = echo(vertx, receipts).actualPort();
            Harness h = new Harness(o, vertx, null, client(vertx, o), invoice(0), 0, port);
            int warmupFailed = h.load(port, "/echo", o.warmup(), 200).failed();
            long base = receipts.get();
            JsonObject open = h.openLoop(port, "/echo", 200, () -> receipts.get() - base,
                    () -> new CpuSource.Reading(0, "no node: the echo self-test runs the open loop at the raw echo alone"), null);
            return write(o, new JsonObject().put("name", o.name()).put("scenario", cli(o.scenario())).put("warmup", o.warmup())
                    .put("concurrency", o.concurrency()).put("warmupFailed", warmupFailed).put("open", open).put("bodyBytes", h.body().length())
                    .put("machine", BenchMain.machine()).put("date", Instant.now().toString()).put("commit", o.commit()));
        } finally {
            vertx.close().await();
        }
    }

    /** The partner: a raw Vert.x echo on 127.0.0.1 that answers each request with its bytes, counting it in {@code receipts}. */
    static HttpServer echo(Vertx vertx, AtomicLong receipts) {
        return vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(bytes -> {
            receipts.incrementAndGet();
            req.response().end(bytes);
        })).listen(0, "127.0.0.1").await();
    }

    /** The run's client: {@code --concurrency} connections (an open loop's requests beyond them wait in its queue, on the clock). */
    static HttpClientAgent client(Vertx vertx, Options o) {
        return vertx.createHttpClient(new HttpClientOptions(), new PoolOptions().setHttp1MaxSize(o.concurrency()));
    }

    /** Writes {@code json} to {@code --out} and stdout; the run's exit code ({@link #exitCode}). */
    static int write(Options o, JsonObject json) throws IOException {
        Files.createDirectories(o.out().toAbsolutePath().getParent());
        Files.writeString(o.out(), json.encodePrettily() + "\n");
        System.out.println(json.encodePrettily());
        return exitCode(json);
    }

    /**
     * {@value #EXIT_NOT_SETTLED} when an open-loop record's settle did not land ({@code settled} false, named on stderr with
     * the counts read at its deadline), whatever its failures; else 3 when the record counts a failure (named on stderr with the
     * first one), else 0. An open-loop record fails on its window's errors and timeouts only: its refusals (503 and other
     * statuses) and its validity are what it measures; an echo record has no {@code settled}. A record of the fenced scenario
     * whose fence refused the feed input nothing, no arrival and no delivery, is 3 too: it measured no fenced member.
     */
    static int exitCode(JsonObject record) {
        JsonObject open = record.getJsonObject("open");
        if (open != null) {
            if (Boolean.FALSE.equals(open.getBoolean("settled"))) {
                System.err.println(open.getLong("settleTarget") + " recorded messages and an empty work queue did not land within "
                        + open.getString("settleDeadline") + ": messages " + open.getLong("messages") + ", work " + open.getLong("work")
                        + " at the deadline (the record is written)");
                return EXIT_NOT_SETTLED;
            }
            long failed = open.getLong("errors") + open.getLong("timeouts");
            if (failed > 0) {
                System.err.println(failed + " of " + open.getLong("sent") + " window requests failed or timed out; first: " + open.getString("firstFailure"));
                return 3;
            }
            return 0;
        }
        if (cli(Scenario.EXCLUSIVE_FENCED).equals(record.getString("scenario")) && record.getLong("refusedBusy", 0L) + record.getLong("arriveBusy", 0L) == 0) {
            System.err.println("the fence refused no arrival or delivery of the feed input: the run measured no fenced member");
            return 3;
        }
        int failed = record.getInteger("failed");
        if (failed > 0) {
            System.err.println(failed + " of " + record.getInteger("messages") + " failed; first: " + record.getString("firstFailure"));
            return 3;
        }
        return 0;
    }

    /** The flow's in-flight limit: {@code --max-in-flight}, else {@link #defaultInFlight}. */
    static int inFlight(Options o) {
        return o.maxInFlight();
    }

    static Pool pool(Vertx vertx, Options o, int size) {
        return PgBuilder.pool().connectingTo(connectOptions(o)).with(new io.vertx.sqlclient.PoolOptions().setMaxSize(size)).using(vertx).build();
    }

    /** The run's database, as its options name it. */
    static PgConnectOptions connectOptions(Options o) {
        return new PgConnectOptions().setHost(o.host()).setPort(o.port()).setDatabase(o.db()).setUser(o.user()).setPassword(o.password());
    }

    /**
     * Whether {@code recorded} messages landed (CORE-15b, F-27): the work queue's emptiness is asked first, a cheap check, and
     * the recorded messages are counted only when it is empty, once.
     */
    static LongPredicate landed(java.util.function.BooleanSupplier workEmpty, LongSupplier messages) {
        return recorded -> workEmpty.getAsBoolean() && messages.getAsLong() >= recorded;
    }

    /**
     * The node's configuration, its HTTP port on 127.0.0.1:{@code in}, its package repositories under {@code repos}; the echo's target ({@code http://127.0.0.1:<echo>}) may have as many calls in flight as the
     * run can send at once, so its limit (16 by default) never caps the load the run asks for: {@code --concurrency} for sync (a
     * client's next request follows its reply), the flow's {@code maxInFlight} for at-least-once (its worker runs at most that many
     * items).
     */
    private static NodeConfig nodeConfig(Options o, Path data, Path repos, int echo, int in) {
        Map<String, String> env = new HashMap<>(Map.ofEntries(Map.entry("RAIL8_ENV", "dev"), Map.entry("RAIL8_NODE_ID", "node-bench"),
                Map.entry("RAIL8_JOURNAL_KEY", JOURNAL_KEY), Map.entry("RAIL8_SECRETS_KEY", SECRETS_KEY), Map.entry("RAIL8_GIT_BASE", gitBase(repos)),
                Map.entry("RAIL8_ADMIN_PORT", "0"), Map.entry("RAIL8_PEER_PORT", "0"), Map.entry("RAIL8_HTTP_PORT", String.valueOf(in)),
                Map.entry("RAIL8_DATA_DIR", data.toString()),
                Map.entry("RAIL8_PG_HOST", o.host()),
                Map.entry("RAIL8_PG_PORT", String.valueOf(o.port())), Map.entry("RAIL8_PG_DATABASE", o.db()), Map.entry("RAIL8_PG_USER", o.user()),
                Map.entry("RAIL8_PG_PASSWORD", o.password()), Map.entry("RAIL8_CPU_SAMPLING", o.cpuSampling()),
                Map.entry("RAIL8_TARGET_LIMITS", "http://127.0.0.1:" + echo + "=" + (o.scenario() == Scenario.SYNC ? o.concurrency() : inFlight(o)))));
        for (String key : FEED_KEYS) {
            String value = System.getenv(key);
            if (value != null) env.put(key, value);
        }
        if (o.scenario() == Scenario.EXCLUSIVE_FENCED) {
            env.put("RAIL8_NODE_LEASE", FENCED_LEASE.toString());
            env.put("RAIL8_NODE_LEASE_RENEW", FENCED_LEASE.dividedBy(4).toString());
        }
        return NodeConfig.from(env);
    }

    /** The package a cold fill of the copies reads: the mapping corpus, from the repository's root. */
    static final Path COPIES_CORPUS = Path.of("mapping/corpus");

    /** The keys of the node's feed of message history that the bench passes on from its own environment, when set. */
    static final List<String> FEED_KEYS = List.of("RAIL8_CLICKHOUSE_URL", "RAIL8_CLICKHOUSE_USER", "RAIL8_CLICKHOUSE_PASSWORD", "RAIL8_FEED_TIMEOUT",
            "RAIL8_FEED_CATCH_UP");

    /** The longest the feed may take to ship the rows that wait when the run starts. */
    static final Duration FEED_DRAIN_MAX = Duration.ofMinutes(5);

    /** {@code BENCH_FEED_WAITING}: the rows of history waiting for the feed when the node starts, 0 unless set. */
    static int feedWaiting() {
        String raw = System.getenv("BENCH_FEED_WAITING");
        int waiting = raw == null ? 0 : Integer.parseInt(raw);
        if (waiting < 0 || waiting > 10_000_000) throw new IllegalArgumentException("BENCH_FEED_WAITING must be 0 to 10000000, was '" + raw + "'");
        return waiting;
    }

    /**
     * The feed's drain of rows that wait when the node starts: written before it, in transactions of {@value #WAITING_TX} arrival
     * rows of the flow {@code bench/waiting}, as the node's writer commits them; then, from the node's start, the feed's
     * {@code shipped} read once a second until it reaches the highest transaction of those rows or {@link #FEED_DRAIN_MAX} passed.
     */
    static final class Drain {
        static final int WAITING_TX = 1000;
        private final Pool pool;
        private final int waiting;
        private final long target;
        private final java.util.concurrent.CompletableFuture<Double> drained = new java.util.concurrent.CompletableFuture<>();

        private Drain(Pool pool, int waiting, long target) {
            this.pool = pool;
            this.waiting = waiting;
            this.target = target;
        }

        static Drain prepare(Pool pool, int waiting) {
            if (waiting > 0) {
                pool.query("do $$ begin for b in 0 .. " + ((waiting - 1) / WAITING_TX) + " loop"
                        + " insert into messages (id, step, attempt, flow, body_hash, step_name)"
                        + " select 'waiting-' || g, 0, 1, 'bench/waiting', '\\x00'::bytea, 'ingress'"
                        + " from generate_series(b * " + WAITING_TX + " + 1, least((b + 1) * " + WAITING_TX + ", " + waiting + ")) g;"
                        + " commit; end loop; end $$").execute().await();
            }
            Long max = pool.query("select max(tx) from messages").execute().await().iterator().next().getLong(0);
            return new Drain(pool, waiting, max == null ? 0 : max);
        }

        int waiting() { return waiting; }

        /** Starts reading {@code shipped} on a virtual thread of its own; nothing to read when no row waits. */
        void start() {
            if (waiting == 0) {
                drained.complete(0.0);
                return;
            }
            long started = System.nanoTime();
            Thread.ofVirtual().name("node-bench-feed-drain").start(() -> {
                try {
                    while (System.nanoTime() - started < FEED_DRAIN_MAX.toNanos()) {
                        Long shipped = pool.query("select max(shipped) from feed_streams where stream = 'history'").execute().await()
                                .iterator().next().getLong(0);
                        if (shipped != null && shipped >= target) {
                            drained.complete((System.nanoTime() - started) / 1e9);
                            return;
                        }
                        Thread.sleep(1000);
                    }
                    drained.complete(null);
                } catch (Exception failed) {
                    drained.completeExceptionally(failed);
                }
            });
        }

        /** Seconds from the node's start until the waiting rows were shipped; null when they were not within {@link #FEED_DRAIN_MAX}. */
        Double await() throws Exception {
            return drained.get();
        }
    }

    /** An invoice of at least one line, grown by lines until it holds {@code atLeast} bytes. */
    static Buffer invoice(int atLeast) {
        StringBuilder xml = new StringBuilder("<Invoice><Id>4711</Id><Currency>EUR</Currency><Lines>");
        int line = 0;
        do {
            xml.append("<Line><Sku>SKU-").append(line).append("</Sku><Qty>").append(1 + line % 5).append("</Qty><Price>")
                    .append(10 + line % 90).append(".50</Price></Line>");
            line++;
        } while (xml.length() < atLeast);
        return Buffer.buffer(xml.append("</Lines></Invoice>").toString());
    }

    /**
     * The bench package's files by their paths: the in endpoint at {@value #IN_PATH} on the node's HTTP port, the partner at the echo, and the flow {@code bench}
     * — sync for the sync scenario, at-most-once for at-most-once, else at-least-once — with the run's recording level and payload and its steps;
     * the exclusive scenarios add the endpoint {@code feed} of the {@link FeedAdapter}, its place {@code bench}, and the flow {@code feed}
     * from it, the same as {@code bench} but for its endpoint.
     */
    static Map<String, byte[]> benchPackage(Options o, int echo) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        files.put("package.yaml", yaml(doc("package").put("title", "Bench").put("name", "bench").put("version", "0.1.0")));
        files.put("endpoints/in.yaml", yaml(doc("endpoint").put("id", "in").put("scheme", "http").put("direction", "in")
                .put("config", new JsonObject().put("address", "/in"))));
        files.put("endpoints/partner.yaml", yaml(doc("endpoint").put("id", "partner").put("scheme", "http").put("direction", "out")
                .put("config", new JsonObject().put("url", "http://127.0.0.1:" + echo + "/echo").put("maxBodyBytes", MAX_BODY_BYTES)
                        .put("poolSize", o.concurrency()))));
        JsonArray steps = new JsonArray();
        if (o.step() == Step.XSLT) steps.add(new JsonObject().put("type", "xslt").put("id", "a00001").put("name", "transform").put("stylesheet", "flows/transform.xsl"));
        if (o.step() == Step.MAPPING) steps.add(new JsonObject().put("type", "mapping").put("id", "a00001").put("name", "transform").put("mapping", "flows/transform.mapping.json"));
        steps.add(new JsonObject().put("type", "to").put("id", "a00002").put("name", "partner").put("endpoint", "partner"));
        files.put("flows/bench.yaml", yaml(flow(o, "bench", "in", steps)));
        if (exclusive(o.scenario())) {
            files.put("endpoints/feed.yaml", yaml(doc("endpoint").put("id", "feed").put("scheme", FeedAdapter.TYPE).put("direction", "in")
                    .put("config", new JsonObject().put(FeedAdapter.PLACE.name(), "bench"))));
            files.put("flows/feed.yaml", yaml(flow(o, "feed", "feed", steps)));
        }
        files.put("flows/transform.xsl", STYLESHEET.getBytes(StandardCharsets.UTF_8));
        for (String file : MAPPING_FILES) {
            try (InputStream in = Objects.requireNonNull(NodeBenchMain.class.getResourceAsStream("mapping/" + file), file)) {
                files.put(file, in.readAllBytes());
            }
        }
        return files;
    }

    /** The flow {@code id} from the endpoint {@code from} through {@code steps}, as the run's scenario, recording and limits set it. */
    static JsonObject flow(Options o, String id, String from, JsonArray steps) {
        return doc("flow").put("title", "Bench " + id).put("id", id).put("version", "0.1.0").put("from", new JsonObject().put("endpoint", from))
                .put("delivery", new JsonObject().put("mode", switch (o.scenario()) {
                    case SYNC -> "sync";
                    case AT_MOST_ONCE -> "at-most-once";
                    default -> "at-least-once";
                }))
                .put("recording", new JsonObject().put("level", o.recordingLevel() == RecordingLevel.NONE ? "off" : "all")
                        .put("payload", cli(o.recording())))
                .put("limits", new JsonObject().put("maxBodyBytes", MAX_BODY_BYTES).put("maxInFlight", inFlight(o)))
                .put("steps", steps);
    }

    /** {@code repos} as a node's {@code RAIL8_GIT_BASE}: the {@code file://} base the bench's repository {@value #REPOSITORY} is a folder of. */
    static String gitBase(Path repos) {
        return repos.toUri().toString();
    }

    /**
     * {@code files} (path → content) written into the repository {@value #REPOSITORY}, a new folder of {@code repos}, and
     * committed there on {@code main}; answers the commit's id, which a node whose {@code RAIL8_GIT_BASE} is {@link #gitBase}
     * of {@code repos} deploys. Once per {@code repos}: a repository already there is refused.
     */
    static String commit(Path repos, Map<String, byte[]> files) throws IOException {
        Path dir = Files.createDirectory(repos.resolve(REPOSITORY));
        for (Map.Entry<String, byte[]> f : files.entrySet()) {
            Path target = dir.resolve(f.getKey());
            Files.createDirectories(target.getParent());
            Files.write(target, f.getValue());
        }
        PersonIdent bench = new PersonIdent("Rail8 bench", "bench@rail8.invalid");
        try (Git git = Git.init().setDirectory(dir.toFile()).setInitialBranch("main").call()) {
            git.add().addFilepattern(".").call();
            return git.commit().setMessage("The bench package\n").setAuthor(bench).setCommitter(bench).setSign(false).call().name();
        } catch (GitAPIException e) {
            throw new IOException("the bench package could not be committed in " + dir, e);
        }
    }

    static JsonObject doc(String kind) {
        return new JsonObject().put("schemaVersion", 1).put("kind", kind);
    }

    /** A document as JSON, which every YAML reader reads. */
    static byte[] yaml(JsonObject doc) {
        return doc.encodePrettily().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * The journal master key of every node this bench JVM starts (D-106: a node needs one), the ledger's two included and the
     * children it hands it to in their environment: 256 bits made per run, never stored, never printed; a run's journal goes
     * with its data directory.
     */
    static final String JOURNAL_KEY = journalKey();

    /**
     * The secret store's key of every node this bench JVM starts, the ledger's two included (a node needs one): 256 bits made per
     * run, never stored, never printed. The run keeps no secret: it truncates the store's secrets with every other table.
     */
    static final String SECRETS_KEY = journalKey();

    /** The bench package's git repository: a folder of the run's package repositories, by this name. */
    static final String REPOSITORY = "bench";

    /** Where the bench's in endpoint takes requests on the node's HTTP port: the http adapter's prefix, then its address. */
    static final String IN_PATH = "/http/in";

    private static String journalKey() {
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        return java.util.Base64.getEncoder().encodeToString(key);
    }

    static int freePort() throws IOException {
        return Ports.free();
    }

    static void delete(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    @SuppressWarnings("unchecked")
    static <T extends Throwable> T sneaky(Throwable failure) throws T {
        throw (T) failure;
    }

    /**
     * One measured window: the latency samples, the failures — {@code refused} (503, the flow's admission) apart from
     * {@code errors} (any other status, a request that failed), {@code firstFailure} the first error's text — and its length.
     */
    record Window(LatencyStats latency, int refused, int errors, long elapsedNanos, String firstFailure) {
        /** What was not answered as expected: the refusals and the errors. */
        int failed() {
            return refused + errors;
        }

        JsonObject toJson(int messages) {
            return new JsonObject().put("messages", messages).put("failed", failed()).put("refused", refused).put("errors", errors)
                    .put("elapsedMs", elapsedNanos / 1_000_000.0)
                    .put("throughputPerSecond", (messages - failed()) / (elapsedNanos / 1_000_000_000.0))
                    .put("p50Ms", latency.percentileMillis(50)).put("p95Ms", latency.percentileMillis(95)).put("p99Ms", latency.percentileMillis(99))
                    .put("maxMs", latency.maxMillis()).put("meanMs", latency.meanMillis()).put("firstFailure", firstFailure);
        }
    }

    /** The bench process' CPU time and heap allocation when a window started ({@link Harness#processCpuNanos}, {@link Harness#allocatedBytes}). */
    record Cost(long cpuNanos, long allocatedBytes) {
        static Cost start() {
            return new Cost(Harness.processCpuNanos(), Harness.allocatedBytes());
        }

        /**
         * What one of {@code messages} cost the bench process since the start: {@code processCpuMsPerMessage} and
         * {@code allocatedBytesPerMessage}.
         */
        JsonObject perMessage(int messages) {
            return new JsonObject().put("processCpuMsPerMessage", (Harness.processCpuNanos() - cpuNanos) / 1_000_000.0 / messages)
                    .put("allocatedBytesPerMessage", (Harness.allocatedBytes() - allocatedBytes) / (double) messages);
        }
    }

    /** The database's counters at one instant. */
    record Snapshot(long walBytes, long journalBytes, long parked) {}

    /** pg_stat_database.xact_commit of the run's database and the cluster's WAL syncs ({@link DbSampler#WAL_SYNCS}) at one instant. */
    record Counters(long commits, long walSyncs) {}

    /** A status and a body. */
    record Answer(int status, Buffer body) {}

    /**
     * What a settle reads and waits on: whether {@code recorded} messages landed (and the work queue is empty), the node's
     * /health {@code snapshotWriteFailures}, the clock that bounds the wait and the pause between polls; and the counts an open
     * settle records once it returned ({@link Harness#settleOpen}): the messages recorded and the work queue's items.
     */
    record Probe(LongPredicate landed, LongSupplier snapshotWriteFailures, LongSupplier nanoTime, Runnable pause, LongSupplier messages,
                 LongSupplier work) {
        /** A probe for {@link Harness#settle} alone: it reads no counts (null). */
        Probe(LongPredicate landed, LongSupplier snapshotWriteFailures, LongSupplier nanoTime, Runnable pause) {
            this(landed, snapshotWriteFailures, nanoTime, pause, null, null);
        }
    }

    /** What a run drives: the client, the bench's own pool, the ports and the body. */
    record Harness(Options o, Vertx vertx, Pool pool, HttpClientAgent client, Buffer body, int in, int echo, Path journal) {

        /** A harness without a node's journal to measure (a stub partner's windows): its journal rate is 0. */
        Harness(Options o, Vertx vertx, Pool pool, HttpClientAgent client, Buffer body, int in, int echo) {
            this(o, vertx, pool, client, body, in, echo, null);
        }

        /** The answer the flow gives a request it took: the reply of a sync flow, else 202. */
        int accepted() {
            return o.scenario() == Scenario.SYNC ? 200 : 202;
        }

        /**
         * The scenario's window, {@code recorded} messages of the node recorded before it (the warmup's); the node's admin API
         * on {@code admin} answers /health; {@code receipts} counts the requests the partner received so far.
         */
        JsonObject measure(int recorded, int admin, LongSupplier receipts) {
            return switch (o.scenario()) {
                case SYNC -> {
                    JsonObject raw = load(echo, "/echo", o.messages(), 200).toJson(o.messages());
                    JsonObject flow = window(recorded, admin);
                    yield flow.put("raw", raw).put("overheadP50Ms", flow.getDouble("p50Ms") - raw.getDouble("p50Ms"));
                }
                case ACK -> {
                    Counters before = counters();
                    JsonObject w = window(recorded, admin);
                    yield w.mergeIn(perMessage(before, counters(), o.messages()));
                }
                case AT_MOST_ONCE -> atMostOnce(recorded, admin, receipts);
                default -> worker(recorded, admin);   // WORKER: an echo run measures no node window
            };
        }

        /**
         * The open loop (CORE-15) at the flow, after the warm-up's {@code recorded} messages landed: its record ({@code open}),
         * then an open settle ({@link #settleOpen}) until every request it accepted (ramp included) landed or {@link #DRAIN}
         * passed.
         */
        JsonObject open(long recorded, int admin, AtomicLong receipts) {
            long failuresAtStart = snapshotWriteFailures(admin);
            long base = receipts.get();
            JsonObject open;
            try (DbSampler.PgSource db = DbSampler.PgSource.open(vertx, connectOptions(o))) {
                open = openLoop(in, IN_PATH, accepted(), () -> receipts.get() - base, () -> nodeCpu(cpu(admin)), db);
            }
            return new JsonObject().put("open", settleOpen(open, recorded + open.getLong("acceptedTotal"), failuresAtStart, DRAIN,
                    probe(admin, SETTLE_PAUSE), () -> receipts.get() - base));
        }

        /**
         * Runs {@code --rate}'s open loop at 127.0.0.1:{@code port}{@code path} ({@code status} accepted) on the Vert.x timer
         * and the system clock, and adds the window's CPU per process: the bench JVM's, {@code node} and Postgres' from
         * {@code --pg-cpu-source}, each read when the window starts and when it ends. CORE-15b: the record also carries the
         * per-sample series of {@link #samplers} ({@code db} from {@code db}, none when it is null), each sample read off the
         * loop's timer ({@link OpenLoop#offloaded}).
         */
        JsonObject openLoop(int port, String path, int status, LongSupplier receipts, Supplier<CpuSource.Reading> node, Supplier<JsonObject> db) {
            Open p = o.open();
            VertxTimer millis = new VertxTimer(vertx);   // whole milliseconds from 1, rounded down: rounded up here, a send is never early
            Timer timer = (delay, task) -> millis.schedule(delay.plusNanos(999_999).truncatedTo(ChronoUnit.MILLIS), task);
            Map<String, OpenLoop.Sampler> samplers = new LinkedHashMap<>();
            samplers(p, db, PROC, DISKSTATS, System::nanoTime).forEach((name, sampler) -> samplers.put(name, OpenLoop.offloaded(sampler)));
            OpenLoop loop = new OpenLoop(new OpenLoop.Schedule(p.rate(), p.ramp(), p.window()), p.maxOutstanding(), status, Clock.systemUTC(),
                    timer, i -> post(port, path), receipts, samplers);
            Map<String, Supplier<CpuSource.Reading>> sources = new LinkedHashMap<>();
            sources.put("bench", () -> new CpuSource.Reading(processCpuNanos(), null));
            sources.put("node", node);
            sources.put("postgres", postgresCpu(p, PROC));
            loop.start();
            loop.windowStart().await();
            Map<String, CpuSource.Reading> before = new LinkedHashMap<>();
            sources.forEach((k, source) -> before.put(k, source.get()));
            loop.windowEnd().await();
            Map<String, CpuSource.Reading> after = new LinkedHashMap<>();
            sources.forEach((k, source) -> after.put(k, source.get()));
            JsonObject open = loop.done().await();
            sources.keySet().forEach(k -> CpuSource.put(open, k, before.get(k), after.get(k)));
            return open;
        }

        /** Postgres' CPU from {@code --pg-cpu-source} under the proc root {@code proc}, unreadable without one. */
        static Supplier<CpuSource.Reading> postgresCpu(Open p, Path proc) {
            return p.pgCpuSource() == null ? () -> new CpuSource.Reading(0, "no --pg-cpu-source") : CpuSource.of(p.pgCpuSource(), proc)::read;
        }

        /**
         * The open record's per-sample series by record key (CORE-15b): {@code db} from {@code db} (absent when it is null: the
         * echo self-test has no database), {@code pgCpu} Postgres' CPU per sample ({@link #postgresCpu}), {@code io} the
         * {@code --io-device} counters of {@code diskstats} on {@code nanoTime} ({@link DiskSampler}).
         */
        static Map<String, OpenLoop.Sampler> samplers(Open p, Supplier<JsonObject> db, Path proc, Path diskstats, LongSupplier nanoTime) {
            Map<String, OpenLoop.Sampler> samplers = new LinkedHashMap<>();
            if (db != null) samplers.put("db", new DbSampler(db));
            samplers.put("pgCpu", CpuSource.sampler(postgresCpu(p, proc)));
            samplers.put("io", new DiskSampler(diskstats, p.ioDevice(), nanoTime));
            return samplers;
        }

        /**
         * The node's CPU so far from its cpu answer ({@link #cpu}): the bench flow's step CPU its sampler attributed (D-094, the
         * sum of its items' {@code cpuNanos}); unreadable unless sampling is on.
         */
        static CpuSource.Reading nodeCpu(JsonObject answer) {
            String sampling = answer.getString("sampling");
            if (!"on".equals(sampling)) return new CpuSource.Reading(0, "the node's cpu sampling is " + sampling + " (--cpu-sampling)");
            long nanos = 0;
            for (Object item : answer.getJsonArray("items")) nanos += ((JsonObject) item).getLong("cpuNanos");
            return new CpuSource.Reading(nanos, null);
        }

        /**
         * The flow's requests, the window their own: its length is the load's, the after-snapshot is taken once what the window
         * accepted landed — a sync message's recording closes after its reply, an ack's later steps are the worker's — so the
         * rates hold the window's bytes, divided by the load's duration.
         */
        private JsonObject window(int recorded, int admin) {
            long failuresAtStart = snapshotWriteFailures(admin);
            Snapshot before = snapshot();
            Cost cost = Cost.start();
            Window w = load(in, IN_PATH, o.messages(), accepted());
            JsonObject spent = cost.perMessage(o.messages());
            settle(recorded + o.messages() - w.failed(), failuresAtStart, DRAIN, probe(admin));
            Snapshot after = snapshot();
            return w.toJson(o.messages()).mergeIn(rates(before, after, w.elapsedNanos())).mergeIn(spent);
        }

        /**
         * The exclusive scenarios' window, {@code recorded} messages of the node recorded before it: {@code --messages} pushed to
         * the feed input from {@code --concurrency} threads, or, beside the http input, half of each to each input at once. The
         * record is the feed input's window ({@code refusedBusy} and {@code arriveBusy} as {@link FeedAdapter.Pushed} counts them),
         * {@code http} the http input's beside it, and the run's costs over both inputs' messages: throughput
         * ({@code totalThroughputPerSecond}, both inputs' accepted messages over the longer window), the bench process' CPU and
         * allocation, the database's commits and WAL syncs. The fenced scenario holds the node's {@code nodes} row locked for
         * {@link #FENCE_STALL} once the feed input has a third of its messages accepted, so the node's renewals wait and its fence
         * closes: the feed's deliveries in flight are refused {@code BUSY} at the input's or the save's last check of the gate while
         * the http input's save, one of them held across the closing for certain ({@link #stallRenewals}).
         */
        JsonObject exclusive(int recorded, int admin, FeedAdapter feed) {
            boolean beside = beside(o.scenario());
            int feedMessages = beside ? o.messages() / 2 : o.messages();
            int httpMessages = o.messages() - feedMessages;
            int feedConcurrency = beside ? o.concurrency() / 2 : o.concurrency();
            Counters counted = counters();
            long failuresAtStart = snapshotWriteFailures(admin);
            Snapshot before = snapshot();
            Cost cost = Cost.start();
            AtomicLong accepted = new AtomicLong();
            AtomicBoolean pushing = new AtomicBoolean(true);
            long started = System.nanoTime();
            FeedAdapter.Pushed pushed;
            Window http = null;
            try (ExecutorService sides = Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.Future<Window> load = beside
                        ? sides.submit(() -> load(in, IN_PATH, httpMessages, accepted(), o.concurrency() - feedConcurrency)) : null;
                java.util.concurrent.Future<?> stall = o.scenario() == Scenario.EXCLUSIVE_FENCED
                        ? sides.submit(() -> stallRenewals(accepted, feedMessages / 3, pushing, feed)) : null;
                try {
                    pushed = feed.push(feedMessages, feedConcurrency, body, FEED_LIVE, accepted);
                } finally {
                    pushing.set(false);
                }
                if (load != null) http = load.get();
                if (stall != null) stall.get();
            } catch (InterruptedException | ExecutionException failure) {
                throw new IllegalStateException("the exclusive window failed", failure);
            }
            long elapsed = System.nanoTime() - started;
            int messages = o.messages() - pushed.window().failed() - (http == null ? 0 : http.failed());
            JsonObject spent = cost.perMessage(Math.max(1, messages));
            settle(recorded + messages, failuresAtStart, DRAIN, probe(admin));
            Snapshot after = snapshot();
            JsonObject json = pushed.window().toJson(feedMessages).put("refusedBusy", pushed.refusedBusy()).put("arriveBusy", pushed.arriveBusy())
                    .put("totalThroughputPerSecond", messages / (elapsed / 1_000_000_000.0))
                    .mergeIn(rates(before, after, elapsed)).mergeIn(spent).mergeIn(perMessage(counted, counters(), Math.max(1, messages)));
            if (http != null) {
                json.put("http", http.toJson(httpMessages)).put("failed", json.getInteger("failed") + http.failed());
                if (json.getString("firstFailure") == null) json.put("firstFailure", http.firstFailure());
            }
            return json;
        }

        /**
         * Once {@code accepted} reached {@code after}, has the feed deliver its next message across the gate's closing
         * ({@link FeedAdapter.Across}): once that delivery began, locks the node's own {@code nodes} row against its renewals in a
         * transaction of the bench's pool, and releases its body after {@link #FENCE_STALL}, when the fence has closed. The
         * transaction commits once that delivery was answered, so the fence is still closed when the input checks the gate for it.
         * However the transaction ends, the body is released. The lock lets a grant's key-share lock pass. When the feed stops
         * pushing before {@code after} or before that delivery began, it locks nothing.
         */
        private void stallRenewals(AtomicLong accepted, long after, AtomicBoolean pushing, FeedAdapter feed) {
            if (!awaitAccepted(accepted::get, after, pushing::get, () -> pause(POLL))) return;
            FeedAdapter.Across across = feed.across();
            if (!awaitAccepted(() -> across.begun() ? 1 : 0, 1, pushing::get, () -> pause(POLL))) return;
            pool.withTransaction(conn -> conn.query("select 1 from nodes where node = 'node-bench' for no key update").execute()
                    .compose(locked -> vertx.timer(FENCE_STALL.toMillis()))
                    .compose(passed -> {
                        across.release();
                        return across.answered();
                    })).onComplete(ended -> across.release()).await();
        }

        /**
         * At-most-once: the 202s and the runs behind them. The window runs from the first request until every message it
         * accepted was recorded, so its throughput is the runs' and its CPU and allocation hold theirs; the latency is every
         * answers'. The record adds {@code drainTailMs}, from the last 202 until the last message was recorded, and the
         * database's commits and WAL syncs per message. Its costs per message are per accepted message: a 503 runs nothing.
         */
        private JsonObject atMostOnce(int recorded, int admin, LongSupplier receipts) {
            Counters counted = counters();
            long failuresAtStart = snapshotWriteFailures(admin);
            Snapshot before = snapshot();
            Cost cost = Cost.start();
            long receivedBefore = receipts.getAsLong();
            long started = System.nanoTime();
            Window answered = load(in, IN_PATH, o.messages(), accepted());
            long lastAnswer = System.nanoTime();
            settle(recorded + o.messages() - answered.failed(), failuresAtStart, DRAIN, probe(admin));
            long landed = System.nanoTime();
            int accepted = Math.max(1, o.messages() - answered.failed());
            JsonObject spent = cost.perMessage(accepted);
            Snapshot after = snapshot();
            return withDropped(answered, receipts.getAsLong() - receivedBefore, landed - started).toJson(o.messages())
                    .mergeIn(rates(before, after, landed - started)).mergeIn(spent)
                    .put("drainTailMs", (landed - lastAnswer) / 1_000_000.0)
                    .mergeIn(perMessage(counted, counters(), accepted));
        }

        /**
         * The items queued and run, the window from the first request until they landed (the queue empty); the latency is claim →
         * complete. The record also carries the ingress' own window ({@code ingress}) and {@code drainTailMs}, from the last
         * ingress answer until the queue was empty: which side set the rate. Its CPU and allocation per message span the whole
         * window, the ingress' and the worker's together.
         */
        private JsonObject worker(int recorded, int admin) {
            pool.query("truncate bench_work_log").execute().await();
            long failuresAtStart = snapshotWriteFailures(admin);
            Snapshot before = snapshot();
            Cost cost = Cost.start();
            long started = System.nanoTime();
            Window queued = load(in, IN_PATH, o.messages(), accepted());
            long answered = System.nanoTime();
            settle(recorded + o.messages() - queued.failed(), failuresAtStart, DRAIN, probe(admin));
            long drained = System.nanoTime();
            JsonObject spent = cost.perMessage(o.messages());
            Snapshot after = snapshot();
            LatencyStats claimToComplete = new LatencyStats(o.messages());
            for (Row r : pool.query(CLAIM_TO_COMPLETE).execute().await()) claimToComplete.record(r.getLong(0));
            // the ingress' refusals stay refusals; an item parked in the window is an error
            return new Window(claimToComplete, queued.refused(), failed(queued, before, after) - queued.refused(), drained - started,
                    queued.firstFailure()).toJson(o.messages())
                    .mergeIn(rates(before, after, drained - started)).mergeIn(spent).put("ingress", queued.toJson(o.messages()))
                    .put("drainTailMs", (drained - answered) / 1_000_000.0);
        }

        /**
         * An at-most-once window of {@code elapsedNanos} from its load's answers and the requests the partner {@code received}
         * meanwhile: every accepted run calls the partner once, so an accepted run the partner never received was dropped and
         * counts as an error.
         */
        static Window withDropped(Window answered, long received, long elapsedNanos) {
            long dropped = Math.max(0, answered.latency().count() - answered.failed() - received);
            String first = answered.firstFailure() != null || dropped == 0 ? answered.firstFailure()
                    : dropped + " accepted runs never reached the partner: dropped";
            return new Window(answered.latency(), answered.refused(), answered.errors() + Math.toIntExact(dropped), elapsedNanos, first);
        }

        /** A worker window's failures: the requests the ingress did not take, and the items parked in the window. */
        static int failed(Window queued, Snapshot before, Snapshot after) {
            return queued.failed() + Math.toIntExact(after.parked() - before.parked());
        }

        static JsonObject rates(Snapshot before, Snapshot after, long elapsedNanos) {
            double seconds = elapsedNanos / 1_000_000_000.0;
            double journal = (after.journalBytes() - before.journalBytes()) / seconds;
            return new JsonObject().put("walBytesPerSecond", (after.walBytes() - before.walBytes()) / seconds).put("journalBytesPerSecond", journal)
                    .put("journalGrowthPerHour", journal * 3600);
        }

        /** The database's commits and the cluster's WAL syncs once every backend published its counts ({@link #STATS_FLUSH}). */
        Counters counters() {
            vertx.timer(STATS_FLUSH.toMillis()).await();
            Row r = pool.query(COUNTERS).execute().await().iterator().next();
            return new Counters(r.getLong(0), r.getLong(1));
        }

        /** What one of {@code messages} cost the database between two counter reads. */
        static JsonObject perMessage(Counters before, Counters after, int messages) {
            return new JsonObject().put("commitsPerMessage", (after.commits() - before.commits()) / (double) messages)
                    .put("walSyncsPerMessage", (after.walSyncs() - before.walSyncs()) / (double) messages);
        }

        Snapshot snapshot() {
            Row r = pool.query("select pg_wal_lsn_diff(pg_current_wal_lsn(), '0/0')::bigint, (select count(*) from dlq)")
                    .execute().await().iterator().next();
            return new Snapshot(r.getLong(0), journalBytes(), r.getLong(1));
        }

        /** The bytes of the journal's segment files (a persisted spill is one); 0 without a journal, a file gone meanwhile 0. */
        long journalBytes() {
            if (journal == null) return 0;
            long bytes = 0;
            for (File f : Objects.requireNonNullElse(journal.resolve("segments").toFile().listFiles(), new File[0])) bytes += f.length();
            return bytes;
        }

        /**
         * Waits until {@code messages} holds at least {@code recorded} messages and the work queue is empty, at most
         * {@code within}; the node's counter is not read.
         */
        void settle(long recorded, Duration within) {
            settle(recorded, 0, within, new Probe(landed(this::workEmpty, this::messageCount), () -> 0, System::nanoTime, () -> pause(POLL)));
        }

        /**
         * Waits until {@code recorded} messages landed and the work queue is empty, at most {@code within} on the probe's clock
         * (a run waits {@link #DRAIN}). A sync run fails at the first poll whose {@code snapshotWriteFailures} is above
         * {@code failuresAtStart} (read before the load), landed or not: a sync message's rows are written after its reply, so
         * a write failure is a lost row and the window would never land. An at-least-once run never fails on the counter: it
         * also counts the ingress' refusals, which are not losses. A wait that passes {@code within} fails.
         */
        void settle(long recorded, long failuresAtStart, Duration within, Probe probe) {
            if (!landedWithin(recorded, failuresAtStart, within, probe)) {
                throw new IllegalStateException(recorded + " recorded messages and an empty work queue did not land within " + within);
            }
        }

        /**
         * An open window's settle (FIX-124): {@link #settle}'s wait, which returns at the deadline instead of failing there.
         * Returns {@code open} with {@code settled} (whether {@code recorded} landed), {@code settleDeadline} ({@code within}),
         * {@code settleTarget} ({@code recorded}), and the probe's {@code messages} and {@code work} counts and the partner's
         * {@code receipts} read once the wait returned — landed or at the deadline. A sync run's rising write failures still throw.
         */
        JsonObject settleOpen(JsonObject open, long recorded, long failuresAtStart, Duration within, Probe probe, LongSupplier receipts) {
            boolean settled = landedWithin(recorded, failuresAtStart, within, probe);
            return open.put("settled", settled).put("settleDeadline", within.toString()).put("settleTarget", recorded)
                    .put("messages", probe.messages().getAsLong()).put("work", probe.work().getAsLong()).put("receipts", receipts.getAsLong());
        }

        /** {@link #settle}'s wait: true once {@code recorded} landed, false when {@code within} passed on the probe's clock. */
        private boolean landedWithin(long recorded, long failuresAtStart, Duration within, Probe probe) {
            long deadline = probe.nanoTime().getAsLong() + within.toNanos();
            while (true) {
                boolean landed = probe.landed().test(recorded);
                if (o.scenario() == Scenario.SYNC) {
                    long failures = probe.snapshotWriteFailures().getAsLong();
                    if (failures > failuresAtStart) {
                        throw new IllegalStateException("the node's snapshotWriteFailures rose from " + failuresAtStart + " to " + failures
                                + " while " + recorded + " recorded messages were awaited: the window lost rows");
                    }
                }
                if (landed) return true;
                if (probe.nanoTime().getAsLong() - deadline > 0) return false;
                probe.pause().run();
            }
        }

        /** A closed-loop settle's probe ({@link #probe(int, Duration)} pausing {@link #POLL}). */
        Probe probe(int admin) {
            return probe(admin, POLL);
        }

        /**
         * The run's probe: the database ({@link #landed(java.util.function.BooleanSupplier, LongSupplier)}, its counts too), the
         * node's /health on {@code admin}, the system clock, a {@code pause} timer.
         */
        Probe probe(int admin, Duration pause) {
            return new Probe(landed(this::workEmpty, this::messageCount), () -> snapshotWriteFailures(admin), System::nanoTime, () -> pause(pause),
                    this::messageCount, this::workCount);
        }

        /** The distinct messages {@code messages} holds (what {@link #landed} compares). */
        private long messageCount() {
            return pool.query("select count(distinct id) from messages").execute().await().iterator().next().getLong(0);
        }

        /** The items in the work queue. */
        private long workCount() {
            return pool.query("select count(*) from work").execute().await().iterator().next().getLong(0);
        }

        /** Whether the work queue is empty. */
        private boolean workEmpty() {
            return pool.query("select not exists (select 1 from work)").execute().await().iterator().next().getBoolean(0);
        }

        private void pause(Duration pause) {
            vertx.timer(pause.toMillis()).await();
        }

        /** The node's CPU by step of the bench flow (D-094): its rows and totals with sampling on, {@code sampling:"off"} without. */
        JsonObject cpu(int admin) {
            return new JsonObject(exchange(HttpMethod.GET, admin, "/admin/flows/bench%2Fbench/cpu", "text/plain", Buffer.buffer()).body());
        }

        /** The bench process' CPU time so far, in nanoseconds: the node, the client and the echo together. */
        static long processCpuNanos() {
            return ManagementFactory.getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class).getProcessCpuTime();
        }

        /**
         * The heap bytes the bench process allocated so far, by every thread (a virtual thread's through its carrier): the
         * node, the client and the echo together.
         */
        static long allocatedBytes() {
            return ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class).getTotalThreadAllocatedBytes();
        }

        /** The node's /health {@code snapshotWriteFailures} (its body carries the counter whether the node is up or down). */
        long snapshotWriteFailures(int admin) {
            return new JsonObject(exchange(HttpMethod.GET, admin, "/health", "text/plain", Buffer.buffer()).body()).getLong("snapshotWriteFailures");
        }

        /**
         * Deploys {@code commit} of the bench's repository {@value #REPOSITORY}, expecting {@code none}: the run truncated every
         * table, so the pool records no package. A refusal fails the run with the node's answer.
         */
        void deploy(int admin, String commit) {
            Buffer request = Buffer.buffer(new JsonObject().put("repository", REPOSITORY).put("commit", commit).put("expect", "none").encode());
            Answer a = exchange(HttpMethod.POST, admin, "/admin/deploy", "application/json", request);
            if (a.status() != 200) throw new IllegalStateException("the node refused the bench package: " + a.status() + " " + a.body());
        }

        /** {@code count} requests of the flow, answered as it takes them. */
        Window load(int port, String path, int count) {
            return load(port, path, count, accepted());
        }

        /**
         * {@code count} POSTs of the body to 127.0.0.1:{@code port}{@code path} from {@code concurrency} virtual threads, each
         * sending its share one after the other; latency = request to the answer's last byte. An answer other than
         * {@code status} is a refusal when it is 503 (the flow's admission), else an error, as is a request that failed; the
         * first error's text is kept.
         */
        Window load(int port, String path, int count, int status) {
            return load(port, path, count, status, o.concurrency());
        }

        /** {@link #load(int, String, int, int)} from {@code concurrency} virtual threads. */
        Window load(int port, String path, int count, int status, int concurrency) {
            LatencyStats latency = new LatencyStats(Math.max(1, count));
            AtomicInteger next = new AtomicInteger();
            AtomicInteger refused = new AtomicInteger();
            AtomicInteger errors = new AtomicInteger();
            AtomicReference<String> first = new AtomicReference<>();
            long started = System.nanoTime();
            try (ExecutorService senders = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int c = 0; c < concurrency; c++) {
                    senders.execute(() -> {
                        for (int i = next.getAndIncrement(); i < count; i = next.getAndIncrement()) {
                            long t0 = System.nanoTime();
                            Outcome outcome = send(port, path);
                            latency.record(System.nanoTime() - t0);
                            if (outcome.status() == status) continue;
                            if (outcome.status() == 503) {
                                refused.incrementAndGet();
                            } else {
                                errors.incrementAndGet();
                                first.compareAndSet(null, outcome.text());
                            }
                        }
                    });
                }
            }
            return new Window(latency, refused.get(), errors.get(), System.nanoTime() - started, first.get());
        }

        /** One request's status and its text; status 0 for a request that failed. */
        private record Outcome(int status, String text) {}

        private Outcome send(int port, String path) {
            try {
                Answer a = exchange(HttpMethod.POST, port, path, "application/xml", body);
                return new Outcome(a.status(), "HTTP " + a.status() + ": " + a.body());
            } catch (Exception failure) {   // await rethrows a checked cause (a refused connection) sneakily
                return new Outcome(0, String.valueOf(failure));
            }
        }

        /**
         * One request and its whole answer. The response is paused in the callback that delivers it, before the send, so its
         * body cannot end before {@code body()} is attached on a later task (FIX-21).
         */
        Answer exchange(HttpMethod method, int port, String path, String contentType, Buffer content) {
            return send(new RequestOptions().setMethod(method).setHost("127.0.0.1").setPort(port).setURI(path), contentType, content).await();
        }

        /**
         * One open-loop request: the body POSTed to 127.0.0.1:{@code port}{@code path}, its status; a request without a
         * connection or an answer within {@link #OPEN_TIMEOUT} fails with a {@link java.util.concurrent.TimeoutException}.
         */
        Future<Integer> post(int port, String path) {
            return send(new RequestOptions().setMethod(HttpMethod.POST).setHost("127.0.0.1").setPort(port).setURI(path)
                    .setConnectTimeout(OPEN_TIMEOUT.toMillis()).setIdleTimeout(OPEN_TIMEOUT.toMillis()), "application/xml", body).map(Answer::status);
        }

        /** {@link #exchange}'s request, not awaited. */
        Future<Answer> send(RequestOptions request, String contentType, Buffer content) {
            return client.request(request).compose(req -> {
                req.response().onSuccess(HttpClientResponse::pause);
                return req.putHeader("content-type", contentType).send(content);
            }).compose(res -> {
                Future<Buffer> answer = res.body();
                res.resume();
                return answer.map(bytes -> new Answer(res.statusCode(), bytes));
            });
        }
    }
}
