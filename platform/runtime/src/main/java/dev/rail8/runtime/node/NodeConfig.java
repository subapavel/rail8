package dev.rail8.runtime.node;

import dev.rail8.core.admission.Targets;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.RetryPolicy;
import dev.rail8.ingress.ServerCertificate;
import dev.rail8.runtime.admin.AdminServer;
import dev.rail8.runtime.deploy.Secrets;
import dev.rail8.runtime.feed.FeedConfig;
import dev.rail8.runtime.feed.FeedOptions;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.runtime.secret.StoreKey;
import dev.rail8.runtime.git.GitSettings;
import dev.rail8.runtime.journal.JournalConfig;
import dev.rail8.runtime.journal.MasterKeySource;
import dev.rail8.runtime.journal.Replicas;
import dev.rail8.runtime.journal.SweepConfig;
import dev.rail8.runtime.journal.peer.PeerConfig;
import dev.rail8.runtime.store.Retention;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A node's whole configuration, read from its environment. Every key has a default except {@code RAIL8_ENV};
 * every refusal is an {@link IllegalArgumentException} whose message names the key. No {@code toString} here carries a secret:
 * {@link Pg} and {@link AdminServer.Config} redact the password and the token, {@link Cache} prints of
 * the Valkey URI its scheme, host, port and database only, {@link Secrets} names its variables only, {@link MasterKeySource} names
 * its source only, and this record's prints theirs.
 *
 * @param nodeId {@code RAIL8_NODE_ID}, else {@code $HOSTNAME}: a DNS label (lower-case letters, digits and inner dashes, at most 63)
 * @param env {@code RAIL8_ENV}, required
 * @param admin {@code RAIL8_ADMIN_HOST} (127.0.0.1), {@code RAIL8_ADMIN_PORT} (8081, 0 binds any free port), {@code RAIL8_ADMIN_TOKEN};
 *              {@code RAIL8_ADMIN_TLS_CERT} and {@code RAIL8_ADMIN_TLS_KEY}, the PEM files of the listener's certificate and key,
 *              read now ({@link ServerCertificate#fromEnv}); {@code RAIL8_ADMIN_TLS}, {@code off} or not set
 * @param dataDir {@code RAIL8_DATA_DIR} (/var/lib/rail8): the spool lives under it
 * @param stopDeadline {@code RAIL8_STOP_DEADLINE}, ISO-8601, not negative (PT10S)
 * @param maxPackageBytes {@code RAIL8_MAX_PACKAGE_BYTES}, 1 byte to 1 GiB (64 MiB)
 * @param pg the {@code RAIL8_PG_*} keys
 * @param blobs the {@code RAIL8_BLOB_*} keys
 * @param secrets the secret store's key {@code RAIL8_SECRETS_KEY}, and the variables the join of a store never written imports:
 *                every {@code RAIL8_SECRET_*}, {@code RAIL8_GIT_USER} and {@code RAIL8_GIT_TOKEN}, as given
 * @param cache the {@code RAIL8_VALKEY_URI} key: where the cache of custom code the nodes share lives
 * @param retention the retention job's keys: {@code RAIL8_RETENTION_MAX_AGE}, ISO-8601, PT1H to P366D (P7D): rows
 *                  older are deleted; {@code RAIL8_AUDIT_MAX_AGE}, ISO-8601, P30D to P3660D (P365D) and not shorter than
 *                  {@code RAIL8_RETENTION_MAX_AGE}: audit rows older are deleted, and sessions that expired longer ago;
 *                  {@code RAIL8_RETENTION_INTERVAL}, ISO-8601, PT1M to P1D (PT1H): from the end of a run to
 *                  the start of the next; {@code RAIL8_RETENTION_BATCH}, 1 to 10000 (1000): the rows one batch scans
 * @param cpuSampling {@code RAIL8_CPU_SAMPLING}: {@code off} (the default, empty) or the CPU-time sampling period, an
 *                    ISO-8601 duration in whole milliseconds from PT0.001S to PT0.1S; with a period the node runs a CPU sampler
 * @param targets the limits per target system: {@code RAIL8_TARGET_MAX_CALLS}, {@code RAIL8_TARGET_MAX_WAIT} and
 *                {@code RAIL8_TARGET_LIMITS} ({@link TargetLimits})
 * @param journal the body journal's keys: {@code RAIL8_JOURNAL_DIR} ({@code <dataDir>/journal}),
 *                {@code RAIL8_JOURNAL_SEGMENT_BYTES} (64 MiB), {@code RAIL8_JOURNAL_SEGMENT_RECORDS} (65 536, at most
 *                2^31 - 1), {@code RAIL8_JOURNAL_SEGMENT_AGE} (PT1S), {@code RAIL8_JOURNAL_PENDING_BYTES} (16 MiB),
 *                {@code RAIL8_JOURNAL_APPEND_WAIT} (PT5S), {@code RAIL8_JOURNAL_RECORD_MAX} (256 KiB or
 *                {@code RAIL8_BLOB_MEMORY_TIER} when that is smaller; at most the tier), {@code RAIL8_JOURNAL_MAX_BYTES} (16 GiB),
 *                {@code RAIL8_JOURNAL_READ_CHANNELS} (64, 1..1024), {@code RAIL8_JOURNAL_ACCEPT_LOSS} (none, taken as given),
 *                each range-checked as {@link JournalConfig} says; the node id is the journal's
 * @param journalKey the journal's master key source: {@code RAIL8_JOURNAL_KEY_FILE}, {@code RAIL8_JOURNAL_KEY} or
 *                   {@code RAIL8_JOURNAL_KEY_GENERATE}; a node without one is refused at start, not here
 * @param journalSweep the segment sweeper's keys: {@code RAIL8_JOURNAL_SWEEP_INTERVAL} (PT10S,
 *                     PT1S..PT1H), {@code RAIL8_JOURNAL_SWEEP_GRACE} (PT1M, PT1S..PT1H), {@code RAIL8_JOURNAL_KEEP_MAX_AGE}
 *                     (PT1H, PT1M..P1D), ISO-8601 each, range-checked as {@link SweepConfig} says
 * @param intakeGroup the intake's group commit: {@code RAIL8_INTAKE_GROUP_MAX} (64, 1..1024; 1 = no grouping),
 *                    {@code RAIL8_INTAKE_GROUP_BYTES} (1 MiB, 64 KiB..64 MiB), {@code RAIL8_INTAKE_GROUP_WINDOW} (PT0.001S,
 *                    PT0S..PT0.05S in whole milliseconds), {@code RAIL8_INTAKE_GROUP_CONCURRENCY} (1..64, at most
 *                    {@code RAIL8_PG_POOL_INTAKE} − 1: one commit connection per group in flight, from the intake's share); unset,
 *                    min(4, that bound)); the defaults are provisional
 * @param nodeLease {@code RAIL8_NODE_LEASE}, ISO-8601, above zero and at most PT10M (PT30S): the node's
 *                  lease in the membership; its fence closes half a lease after its last renewed send
 * @param nodeLeaseRenew {@code RAIL8_NODE_LEASE_RENEW}, ISO-8601, above zero and at most a quarter of the lease (PT5S): how
 *                       often the node renews it
 * @param retries the node's default schedule of retries for an at-least-once flow that names no {@code delivery.retries}:
 *                {@code RAIL8_RETRIES_COUNT} (3, 0..100) retries {@code RAIL8_RETRIES_INTERVAL}
 *                (PT5M, ISO-8601, PT1S..PT24H) apart, without growth: multiplier 1, the interval its own cap
 * @param peer the peer link's keys: {@code RAIL8_PEER_BIND} (0.0.0.0), {@code RAIL8_PEER_PORT} (8083,
 *             0..65535, 0 any free port), {@code RAIL8_PEER_HOST} (the node id),
 *             {@code RAIL8_PEER_TIMEOUT} (PT2S, PT0.1S..PT30S), {@code RAIL8_PEER_READS} (16, 1..64 per peer)
 * @param journalCopies {@code RAIL8_JOURNAL_COPIES}: 1 or 2; unset 1 in dev and ci, 2 in every
 *                      deployed environment. A generated master key ({@code RAIL8_JOURNAL_KEY_GENERATE=true}) is one node's
 *                      alone, which no peer could read with: with more than one copy it is refused
 * @param http the node's HTTP port, which every in endpoint of an adapter with an HTTP prefix shares: {@code RAIL8_HTTP_HOST}
 *             (127.0.0.1), {@code RAIL8_HTTP_PORT} (8080, 0..65535, 0 any free port); a port other than 0 that is
 *             {@code RAIL8_ADMIN_PORT} or {@code RAIL8_PEER_PORT} is refused. {@code RAIL8_HTTP_ORIGIN} (none) is the origin
 *             senders call it at ({@link Http#origin})
 * @param git the {@code RAIL8_GIT_*} keys: the pool's package repositories, absent without {@code RAIL8_GIT_BASE}. The base is an
 *            {@code https://} URI in every environment, a {@code file://} one in dev and ci only, and never carries user information;
 *            a deployed environment that sets it sets {@code RAIL8_GIT_REF} too. No refusal repeats the base. The pool's credentials
 *            are the secret store's {@code rail8.git}: {@code RAIL8_GIT_USER} and {@code RAIL8_GIT_TOKEN} are imported once, by the
 *            join of a store never written, and never read again. {@code rail8.git} is sent to an {@code https://} base only; on a
 *            {@code file://} base it is ignored with a WARNING
 * @param feed the feed to ClickHouse, absent without {@code RAIL8_CLICKHOUSE_URL}: {@code RAIL8_CLICKHOUSE_URL}
 *             ({@code http://host:8123/database} or {@code https://…}), {@code RAIL8_CLICKHOUSE_USER} ({@code default}),
 *             {@code RAIL8_CLICKHOUSE_PASSWORD} (empty; also as {@code RAIL8_CLICKHOUSE_PASSWORD_FILE}),
 *             {@code RAIL8_CLICKHOUSE_SSL_ROOT_CERT} (none), {@code RAIL8_FEED_INTERVAL} (PT0.05S to PT10S, PT0.2S),
 *             {@code RAIL8_FEED_TIMEOUT} (PT1S to PT10M, PT30S) and {@code RAIL8_FEED_LAG_WARN} (PT1S to P1D, PT1M). Without it the
 *             node ships no history and every reader reads Postgres
 * @param copies the developers' working copies, absent without {@code RAIL8_COPIES_DIR} ({@link WorkingCopies}); they need
 *               {@code RAIL8_GIT_BASE}
 * @since 0.1
 */
public record NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline,
                         long maxPackageBytes, Pg pg, Blobs blobs, Secrets secrets, Cache cache,
                         Retention.Config retention, Optional<Duration> cpuSampling, TargetLimits targets, JournalConfig journal,
                         MasterKeySource journalKey, SweepConfig journalSweep, IntakeGroup intakeGroup, Duration nodeLease,
                         Duration nodeLeaseRenew, RetryPolicy retries, PeerConfig peer, int journalCopies, Http http,
                         Optional<GitSettings> git, Optional<FeedConfig> feed, Optional<WorkingCopies> copies) {

    /**
     * A journal record is held in memory whole, so the record max is at most the memory tier. The intake pool's share of the Postgres
     * connections is at least 1 and below their total, so each pool keeps a connection. The intake's groups in flight leave the
     * intake pool a connection: at most max(1, intake pool size − 1) of them. The node lease is renewed at least four times a
     * lease: a renew or two may fail without closing the fence. Each pool's wait for a connection is PT0.001S to PT1M and its
     * wait queue 1 to 65536 callers: an in-process {@link Pg} is held to the ranges the env reader names.
     */
    public NodeConfig {
        Objects.requireNonNull(secrets, "secrets");
        Objects.requireNonNull(cache, "cache");
        Objects.requireNonNull(retention, "retention");
        Objects.requireNonNull(cpuSampling, "cpuSampling");
        Objects.requireNonNull(targets, "targets");
        Objects.requireNonNull(journal, "journal");
        Objects.requireNonNull(journalKey, "journalKey");
        Objects.requireNonNull(journalSweep, "journalSweep");
        Objects.requireNonNull(intakeGroup, "intakeGroup");
        Objects.requireNonNull(retries, "retries");
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(http, "http");
        Objects.requireNonNull(git, "git");
        Objects.requireNonNull(copies, "copies");
        if (copies.isPresent() && git.isEmpty()) {
            throw new IllegalArgumentException("RAIL8_COPIES_DIR needs RAIL8_GIT_BASE: the copies are of the pool's package repositories");
        }
        git.ifPresent(settings -> {
            if (settings.local() && deployed(env)) {
                throw new IllegalArgumentException("RAIL8_GIT_BASE is refused: a file:// base serves dev and ci only; a deployed environment reads"
                        + " its repositories over https:// (the value is not shown)");
            }
            if (settings.ref().isEmpty() && deployed(env)) {
                throw new IllegalArgumentException("RAIL8_GIT_REF must be set in a deployed environment that sets RAIL8_GIT_BASE: every commit it"
                        + " deploys is reachable from that branch or tag");
            }
        });
        if (http.port() != 0 && (http.port() == admin.port() || http.port() == peer.port())) {
            throw new IllegalArgumentException("RAIL8_HTTP_PORT " + http.port() + " is " + (http.port() == admin.port() ? "RAIL8_ADMIN_PORT" : "RAIL8_PEER_PORT")
                    + " too: the node's HTTP port, its admin API and its peer link each listen on a port of their own");
        }
        if (journalCopies < 1 || journalCopies > COPIES_MAX) {
            throw new IllegalArgumentException("RAIL8_JOURNAL_COPIES must be between 1 and " + COPIES_MAX + ", was " + journalCopies);
        }
        if (journalKey.generates() && journalCopies > 1) {
            throw new IllegalArgumentException("RAIL8_JOURNAL_KEY_GENERATE=true with RAIL8_JOURNAL_COPIES " + journalCopies + ": a generated master key"
                    + " is this node's alone and no peer could read its bodies with it (D-106); give every node RAIL8_JOURNAL_KEY_FILE, or set"
                    + " RAIL8_JOURNAL_COPIES=1 for a single dev node");
        }
        if (retries.attempts() > RETRIES_COUNT_MAX) {
            throw new IllegalArgumentException("RAIL8_RETRIES_COUNT " + retries.attempts() + " must be from 0 to " + RETRIES_COUNT_MAX);
        }
        if (retries.initial().compareTo(RETRIES_INTERVAL_MIN) < 0 || retries.initial().compareTo(RETRIES_INTERVAL_MAX) > 0) {
            throw new IllegalArgumentException("RAIL8_RETRIES_INTERVAL " + retries.initial() + " must be from " + RETRIES_INTERVAL_MIN + " to "
                    + RETRIES_INTERVAL_MAX);
        }
        if (retries.max().compareTo(RETRIES_INTERVAL_MAX) > 0) {   // the env reader's is the interval itself; an in-process one may grow, never past the range
            throw new IllegalArgumentException("RAIL8_RETRIES_INTERVAL's cap " + retries.max() + " must be at most " + RETRIES_INTERVAL_MAX);
        }
        if (!nodeLease.isPositive() || nodeLease.compareTo(NODE_LEASE_MAX) > 0) {
            throw new IllegalArgumentException("RAIL8_NODE_LEASE " + nodeLease + " must be above zero and at most " + NODE_LEASE_MAX);
        }
        if (!nodeLeaseRenew.isPositive() || nodeLeaseRenew.multipliedBy(4).compareTo(nodeLease) > 0) {
            throw new IllegalArgumentException("RAIL8_NODE_LEASE_RENEW " + nodeLeaseRenew + " must be above zero and at most a quarter of RAIL8_NODE_LEASE "
                    + nodeLease + ": the node renews at least four times a lease");
        }
        if (journal.recordMax() > blobs.memoryTier()) {
            throw new IllegalArgumentException("RAIL8_JOURNAL_RECORD_MAX " + journal.recordMax() + " is above RAIL8_BLOB_MEMORY_TIER "
                    + blobs.memoryTier() + ": a journal record is held in memory whole");
        }
        if (pg.intakePoolSize() < 2 || pg.intakePoolSize() >= pg.poolSize()) {
            throw new IllegalArgumentException("RAIL8_PG_POOL_INTAKE " + pg.intakePoolSize() + " must be at least 2 and below RAIL8_PG_POOL_SIZE "
                    + pg.poolSize() + " (so RAIL8_PG_POOL_SIZE at least 3): the total of the intake's share and the work pool; the intake"
                    + " commits on at least one connection and keeps one for its other statements, the work pool at least one");
        }
        if (intakeGroup.concurrency() > IntakeGroup.bound(pg.intakePoolSize())) {
            throw new IllegalArgumentException("RAIL8_INTAKE_GROUP_CONCURRENCY " + intakeGroup.concurrency() + " is above RAIL8_PG_POOL_INTAKE "
                    + pg.intakePoolSize() + " - 1: each group in flight commits on a connection of the intake's share, and the intake pool keeps"
                    + " the rest, at least one, for the intake's other statements");
        }
        if (pg.poolWait().compareTo(POOL_WAIT_MIN) < 0 || pg.poolWait().compareTo(POOL_WAIT_MAX) > 0) {   // Durations compared: no toMillis overflow
            throw new IllegalArgumentException("RAIL8_PG_POOL_WAIT " + pg.poolWait() + " must be from " + POOL_WAIT_MIN + " to " + POOL_WAIT_MAX
                    + ": the longest a caller waits for a pooled connection (D-132)");
        }
        if (pg.poolQueue() < 1 || pg.poolQueue() > POOL_QUEUE_MAX) {
            throw new IllegalArgumentException("RAIL8_PG_POOL_QUEUE " + pg.poolQueue() + " must be from 1 to " + POOL_QUEUE_MAX
                    + ": the most callers waiting per pool (D-132)");
        }
        if (pg.idleTimeout().compareTo(IDLE_TIMEOUT_MIN) < 0 || pg.idleTimeout().compareTo(IDLE_TIMEOUT_MAX) > 0) {
            throw new IllegalArgumentException("RAIL8_PG_IDLE_TIMEOUT " + pg.idleTimeout() + " must be from " + IDLE_TIMEOUT_MIN + " to " + IDLE_TIMEOUT_MAX
                    + ": the longest a pooled connection to Postgres goes without a byte read or written");
        }
    }

    /** A node without working copies, as {@link #from} reads an env without {@code RAIL8_COPIES_DIR}. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache, Retention.Config retention,
                      Optional<Duration> cpuSampling, TargetLimits targets, JournalConfig journal, MasterKeySource journalKey, SweepConfig journalSweep,
                      IntakeGroup intakeGroup, Duration nodeLease, Duration nodeLeaseRenew, RetryPolicy retries, PeerConfig peer, int journalCopies,
                      Http http, Optional<GitSettings> git, Optional<FeedConfig> feed) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention, cpuSampling, targets,
                journal, journalKey, journalSweep, intakeGroup, nodeLease, nodeLeaseRenew, retries, peer, journalCopies, http, git, feed, Optional.empty());
    }

    /** A node without ClickHouse, as {@link #from} reads an env without {@code RAIL8_CLICKHOUSE_URL}. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache, Retention.Config retention,
                      Optional<Duration> cpuSampling, TargetLimits targets, JournalConfig journal, MasterKeySource journalKey, SweepConfig journalSweep,
                      IntakeGroup intakeGroup, Duration nodeLease, Duration nodeLeaseRenew, RetryPolicy retries, PeerConfig peer, int journalCopies,
                      Http http, Optional<GitSettings> git) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention, cpuSampling, targets,
                journal, journalKey, journalSweep, intakeGroup, nodeLease, nodeLeaseRenew, retries, peer, journalCopies, http, git, Optional.empty());
    }

    /** A node with no package repositories, as {@link #from} reads an env without {@code RAIL8_GIT_BASE}. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache, Retention.Config retention,
                      Optional<Duration> cpuSampling, TargetLimits targets, JournalConfig journal, MasterKeySource journalKey, SweepConfig journalSweep,
                      IntakeGroup intakeGroup, Duration nodeLease, Duration nodeLeaseRenew, RetryPolicy retries, PeerConfig peer, int journalCopies,
                      Http http) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention, cpuSampling, targets,
                journal, journalKey, journalSweep, intakeGroup, nodeLease, nodeLeaseRenew, retries, peer, journalCopies, http, Optional.empty());
    }

    /** A node whose HTTP port has the default keys (127.0.0.1:8080), as {@link #from} reads an env without them. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache, Retention.Config retention,
                      Optional<Duration> cpuSampling, TargetLimits targets, JournalConfig journal, MasterKeySource journalKey, SweepConfig journalSweep,
                      IntakeGroup intakeGroup, Duration nodeLease, Duration nodeLeaseRenew, RetryPolicy retries, PeerConfig peer, int journalCopies) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention, cpuSampling, targets,
                journal, journalKey, journalSweep, intakeGroup, nodeLease, nodeLeaseRenew, retries, peer, journalCopies, Http.DEFAULTS);
    }

    /**
     * A node whose peer link and copies have the default keys (port 8083 on 0.0.0.0, the node id as its host, PT2S, 16 reads;
     * one copy in dev and ci, two when deployed), as {@link #from} reads an env without them.
     */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache, Retention.Config retention,
                      Optional<Duration> cpuSampling, TargetLimits targets, JournalConfig journal, MasterKeySource journalKey, SweepConfig journalSweep,
                      IntakeGroup intakeGroup, Duration nodeLease, Duration nodeLeaseRenew, RetryPolicy retries) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention, cpuSampling, targets,
                journal, journalKey, journalSweep, intakeGroup, nodeLease, nodeLeaseRenew, retries,
                new PeerConfig(PEER_BIND, PeerConfig.PORT, nodeId, PeerConfig.TIMEOUT, PeerConfig.READS), deployed(env) ? COPIES_MAX : 1);
    }

    /** A node whose node lease has the default keys (PT30S, renewed every PT5S), as {@link #from} reads an env without them. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache, Retention.Config retention,
                      Optional<Duration> cpuSampling, TargetLimits targets, JournalConfig journal, MasterKeySource journalKey, SweepConfig journalSweep,
                      IntakeGroup intakeGroup) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention, cpuSampling, targets,
                journal, journalKey, journalSweep, intakeGroup, NODE_LEASE_DEFAULT, NODE_LEASE_RENEW_DEFAULT);
    }

    /** A node whose retries have the default keys (3 × PT5M, {@link FlowBuilder#DEFAULT_RETRIES}), as {@link #from} reads an env without them. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache, Retention.Config retention,
                      Optional<Duration> cpuSampling, TargetLimits targets, JournalConfig journal, MasterKeySource journalKey, SweepConfig journalSweep,
                      IntakeGroup intakeGroup, Duration nodeLease, Duration nodeLeaseRenew) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention, cpuSampling, targets,
                journal, journalKey, journalSweep, intakeGroup, nodeLease, nodeLeaseRenew, FlowBuilder.DEFAULT_RETRIES);
    }

    /** A node whose intake groups have the default keys for its intake pool ({@link IntakeGroup#defaults}), as {@link #from} reads an env without them. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache, Retention.Config retention,
                      Optional<Duration> cpuSampling, TargetLimits targets, JournalConfig journal, MasterKeySource journalKey, SweepConfig journalSweep) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention, cpuSampling, targets,
                journal, journalKey, journalSweep, IntakeGroup.defaults(pg.intakePoolSize()));
    }

    /** A node whose sweeper has the default keys (PT10S, PT1M, PT1H), as {@link #from} reads an env without them. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache, Retention.Config retention,
                      Optional<Duration> cpuSampling, TargetLimits targets, JournalConfig journal, MasterKeySource journalKey) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention, cpuSampling, targets,
                journal, journalKey, SweepConfig.DEFAULTS);
    }

    /**
     * A node whose journal has the default keys in {@code <dataDir>/journal} and no master key source (its start is refused
     * until one is given), as {@link #from} reads an env without the {@code RAIL8_JOURNAL_*} keys.
     */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache, Retention.Config retention,
                      Optional<Duration> cpuSampling, TargetLimits targets) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention, cpuSampling, targets,
                journal(Map.of(), dataDir, nodeId, blobs.memoryTier()), MasterKeySource.fromEnv(Map.of()));
    }

    /** A node whose targets have the default limits and no override, as {@link #from} reads them by default. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache, Retention.Config retention,
                      Optional<Duration> cpuSampling) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention, cpuSampling,
                TargetLimits.DEFAULTS);
    }

    /** A node without CPU sampling, as {@link #from} reads it by default. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache, Retention.Config retention) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention, Optional.empty());
    }

    /** A node with the retention job's defaults (P7D, PT1H, 1000 rows), as {@link #from} reads them by default. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets, Cache cache) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, RETENTION_DEFAULTS);
    }

    /** A node whose cache of custom code is held in its memory, as {@link #from} reads it by default. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs, Secrets secrets) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, Cache.DEFAULTS);
    }

    /** A node without the secret store's key and without variables to import. */
    public NodeConfig(String nodeId, String env, AdminServer.Config admin, Path dataDir, Duration stopDeadline, long maxPackageBytes, Pg pg,
                      Blobs blobs) {
        this(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, Secrets.fromEnv(Map.of()));
    }

    /** This configuration with {@code secrets} instead of its own: the CLI's dry build resolves to {@link Secrets#placeholder()}. */
    public NodeConfig withSecrets(Secrets secrets) {
        return new NodeConfig(nodeId, env, admin, dataDir, stopDeadline, maxPackageBytes, pg, blobs, secrets, cache, retention,
                cpuSampling, targets, journal, journalKey, journalSweep, intakeGroup, nodeLease, nodeLeaseRenew, retries, peer, journalCopies, http,
                git, feed, copies);
    }

    /**
     * The node's HTTP port: one listener for every in endpoint of an adapter with an HTTP prefix, each served at its prefix and its
     * address.
     *
     * @param host {@code RAIL8_HTTP_HOST} (127.0.0.1)
     * @param port {@code RAIL8_HTTP_PORT} (8080), 0 to 65535: 0 any free port
     * @param origin {@code RAIL8_HTTP_ORIGIN} (none): the origin senders call the port at, such as {@code https://rail8.example.com}
     *               behind a proxy or {@code http://localhost:8080} for a published container port; {@code http} or {@code https},
     *               a host and an optional port, with no path, query, fragment or user information. The node only tells it: the UI
     *               shows it before an in endpoint's prefix and address, and nothing binds or routes by it
     */
    public record Http(String host, int port, Optional<String> origin) {

        /** 127.0.0.1:8080, no origin: the HTTP port of a node whose env sets none of the keys. */
        public static final Http DEFAULTS = new Http("127.0.0.1", 8080, Optional.empty());

        public Http {
            Objects.requireNonNull(host, "host");
            Objects.requireNonNull(origin, "origin");
            if (port < 0 || port > 65535) throw new IllegalArgumentException("RAIL8_HTTP_PORT " + port + " must be from 0 to 65535");
            origin.ifPresent(Http::checkOrigin);
        }

        /** Refuses, naming the key, an origin that is not {@code http://} or {@code https://}, a host and an optional port. */
        private static void checkOrigin(String origin) {
            URI uri;
            try {
                uri = new URI(origin);
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException("RAIL8_HTTP_ORIGIN " + origin + " is no URI: " + e.getReason(), e);
            }
            boolean http = "http".equals(uri.getScheme()) || "https".equals(uri.getScheme());
            if (!http || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getPort() > 65535 || !uri.getRawPath().isEmpty()
                    || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new IllegalArgumentException("RAIL8_HTTP_ORIGIN " + origin + " must be http:// or https://, a host and an optional port,"
                        + " with nothing after them, such as https://rail8.example.com");
            }
        }
    }

    /**
     * The developers' working copies on this node: their rows in the pool's Postgres, their git objects in a cache of the node's.
     *
     * @param dir {@code RAIL8_COPIES_DIR}, absolute, no default: the node's cache of the repositories' objects. Losing it loses
     *            nothing; a node with an empty one fetches before it serves. At its start the node refuses a directory that is,
     *            holds or lies in its journal's, its deploys' git cache or the folder of a {@code file://} git base
     * @param cacheMaxBytes {@code RAIL8_COPIES_CACHE_MAX_BYTES} (1 GiB, 64 MiB to 64 GiB): the most bytes of that cache
     * @param maxBytes {@code RAIL8_COPIES_MAX_BYTES} (4 GiB, 64 MiB to 64 GiB): the most bytes the pool's copies hold changed
     */
    public record WorkingCopies(Path dir, long cacheMaxBytes, long maxBytes) {

        /** The least of both sizes. */
        static final long BYTES_MIN = 64 * MIB;
        /** The most of both sizes. */
        static final long BYTES_MAX = 64 * GIB;

        public WorkingCopies {
            Objects.requireNonNull(dir, "dir");
            if (!dir.isAbsolute()) throw new IllegalArgumentException("RAIL8_COPIES_DIR must be an absolute path, was " + dir);
            if (cacheMaxBytes < BYTES_MIN || cacheMaxBytes > BYTES_MAX) {
                throw new IllegalArgumentException("RAIL8_COPIES_CACHE_MAX_BYTES " + cacheMaxBytes + " must be from " + BYTES_MIN + " to " + BYTES_MAX);
            }
            if (maxBytes < BYTES_MIN || maxBytes > BYTES_MAX) {
                throw new IllegalArgumentException("RAIL8_COPIES_MAX_BYTES " + maxBytes + " must be from " + BYTES_MIN + " to " + BYTES_MAX);
            }
        }
    }

    /** Every environment but {@code dev} and {@code ci} ({@code test} is deployed); a deployed node refuses a mock binding. */
    public boolean deployed() {
        return deployed(env);
    }

    private static boolean deployed(String env) {
        return !env.equals("dev") && !env.equals("ci");
    }

    /**
     * Where the node's Postgres is.
     *
     * @param host {@code RAIL8_PG_HOST} (localhost)
     * @param port {@code RAIL8_PG_PORT} (5432)
     * @param database {@code RAIL8_PG_DATABASE} (rail8)
     * @param user {@code RAIL8_PG_USER} (rail8)
     * @param password {@code RAIL8_PG_PASSWORD} (empty)
     * @param poolSize {@code RAIL8_PG_POOL_SIZE}, 2 to 1024 (21 = 5 intake + 16 work): the pooled connections of both pools together
     * @param sslMode {@code RAIL8_PG_SSL_MODE}: {@code disable}, {@code verify-ca} or {@code verify-full}; unset,
     *                {@code disable} on a loopback host ({@code localhost}, {@code 127.0.0.1}, {@code ::1}), else {@code verify-full}
     * @param sslRootCert {@code RAIL8_PG_SSL_ROOT_CERT}: the PEM CA bundle that signs the server's certificate, required by a
     *                    verifying mode (never a silent fallback to plaintext or to an unverified link), refused at start when given but
     *                    missing, unreadable or empty; not a secret
     * @param durability {@code RAIL8_PG_DURABILITY}: {@code local} or {@code ha}; unset, {@code local} in a
     *                   non-deployed environment ({@code dev}, {@code ci}) and {@code ha} in every deployed one, whatever the host
     * @param intakePoolSize {@code RAIL8_PG_POOL_INTAKE}, 2 to 1023 and below {@code poolSize}: the intake's share — one
     *                       commit connection per group in flight, the intake pool the rest (the journal's segment rows, the
     *                       commits' status lookups); unset, {@link #intakeDefault}; the work
     *                       pool keeps the rest ({@link #workPoolSize}). The split is checked by the {@link NodeConfig} constructor, not here
     * @param poolWait {@code RAIL8_PG_POOL_WAIT}, PT0.001S to PT1M (PT5S, the save timeout): the longest a caller
     *                 waits for a connection of either pool before the pool refuses it; the range is checked by the {@link NodeConfig}
     *                 constructor, not here
     * @param poolQueue {@code RAIL8_PG_POOL_QUEUE}, 1 to 65536 (1024): the most callers waiting per pool; the next
     *                  one is refused at once; the range is checked by the {@link NodeConfig} constructor, not here
     * @param idleTimeout {@code RAIL8_PG_IDLE_TIMEOUT}, PT0.001S to PT1H (PT1M): the longest a pooled connection, or a commit
     *                    connection of the intake, goes without a byte read or written; then the client closes it, a statement in flight on it fails and the pool opens
     *                    a fresh connection for its next caller. It bounds a statement whose server went silent (a cut network,
     *                    a frozen host), and it closes a connection left unused as long too. The range is checked by the
     *                    {@link NodeConfig} constructor, not here
     * @since 0.1
     */
    public record Pg(String host, int port, String database, String user, String password, int poolSize, SslMode sslMode, Optional<Path> sslRootCert,
                     Durability durability, int intakePoolSize, Duration poolWait, int poolQueue, Duration idleTimeout) {

        /** {@code RAIL8_PG_POOL_WAIT} unset: the save timeout. */
        public static final Duration POOL_WAIT_DEFAULT = Duration.ofSeconds(5);

        /** {@code RAIL8_PG_IDLE_TIMEOUT} unset: far above any statement the node runs on its pools. */
        public static final Duration IDLE_TIMEOUT_DEFAULT = Duration.ofMinutes(1);

        /** {@code RAIL8_PG_POOL_QUEUE} unset. */
        public static final int POOL_QUEUE_DEFAULT = 1024;

        /**
         * What an accepted message survives on the Postgres side, checked once at the node's start
         * ({@code PgDurability}). Both profiles pin the node's sessions to {@code synchronous_commit=on} and refuse a server in
         * recovery.
         *
         * @since 0.1
         */
        public enum Durability {
            /** A single server's commit: an accepted message survives a Postgres crash, not a promotion or the loss of its host. */
            LOCAL("local"),
            /** A commit that waited for a synchronous (or quorum) standby: it survives the promotion of such a standby too. */
            HA("ha");

            private final String spelling;

            Durability(String spelling) {
                this.spelling = spelling;
            }

            /** As written in {@code RAIL8_PG_DURABILITY}. */
            @Override
            public String toString() {
                return spelling;
            }
        }

        /**
         * How the node's Postgres links are secured. TLS without verification ({@code require}, {@code prefer}) is not
         * offered: it gives no protection against an active attacker.
         *
         * @since 0.1
         */
        public enum SslMode {
            /** Plaintext: a loopback server, or a stack that writes its plaintext link down. */
            DISABLE("disable"),
            /** TLS, the server's certificate signed by the CA; its name is not checked. */
            VERIFY_CA("verify-ca"),
            /** TLS, the server's certificate signed by the CA and naming the host dialled. */
            VERIFY_FULL("verify-full");

            private final String spelling;

            SslMode(String spelling) {
                this.spelling = spelling;
            }

            /** As written in {@code RAIL8_PG_SSL_MODE} (and in libpq's and the JDBC driver's {@code sslmode}). */
            @Override
            public String toString() {
                return spelling;
            }
        }

        /** A verifying mode carries its CA: a link is never verified against nothing. */
        public Pg {
            Objects.requireNonNull(sslMode, "sslMode");
            Objects.requireNonNull(sslRootCert, "sslRootCert");
            Objects.requireNonNull(durability, "durability");
            Objects.requireNonNull(poolWait, "poolWait");
            Objects.requireNonNull(idleTimeout, "idleTimeout");
            if (sslMode != SslMode.DISABLE && sslRootCert.isEmpty()) {
                throw new IllegalArgumentException("RAIL8_PG_SSL_MODE " + sslMode + " (RAIL8_PG_HOST " + host
                        + ") needs RAIL8_PG_SSL_ROOT_CERT, the PEM CA that signs the server's certificate: set it, or set RAIL8_PG_SSL_MODE=disable"
                        + " for a server reached in plaintext on purpose");
            }
        }

        /**
         * The pools' idle timeout at its default ({@link #IDLE_TIMEOUT_DEFAULT}): in-process callers; env parsing never uses it.
         *
         * @param host the server's host
         * @param port its port
         * @param database the database
         * @param user the user
         * @param password the user's password
         * @param poolSize the connections of both pools at most
         * @param sslMode how the link is secured
         * @param sslRootCert the CA of a verifying mode
         * @param durability what an accepted message survives
         * @param intakePoolSize the intake pool's share
         * @param poolWait the longest wait for a pooled connection
         * @param poolQueue the most callers waiting per pool
         */
        public Pg(String host, int port, String database, String user, String password, int poolSize, SslMode sslMode, Optional<Path> sslRootCert,
                  Durability durability, int intakePoolSize, Duration poolWait, int poolQueue) {
            this(host, port, database, user, password, poolSize, sslMode, sslRootCert, durability, intakePoolSize, poolWait, poolQueue,
                    IDLE_TIMEOUT_DEFAULT);
        }

        /**
         * The pools' wait and queue at their defaults ({@link #POOL_WAIT_DEFAULT}, {@link #POOL_QUEUE_DEFAULT}): in-process callers;
         * env parsing never uses it.
         *
         * @param host the server's host
         * @param port its port
         * @param database the database
         * @param user the user
         * @param password the user's password
         * @param poolSize the connections of both pools at most
         * @param sslMode how the link is secured
         * @param sslRootCert the CA of a verifying mode
         * @param durability what an accepted message survives
         * @param intakePoolSize the intake pool's share
         */
        public Pg(String host, int port, String database, String user, String password, int poolSize, SslMode sslMode, Optional<Path> sslRootCert,
                  Durability durability, int intakePoolSize) {
            this(host, port, database, user, password, poolSize, sslMode, sslRootCert, durability, intakePoolSize, POOL_WAIT_DEFAULT, POOL_QUEUE_DEFAULT);
        }

        /**
         * The intake pool's share by {@link #intakeDefault} of {@code poolSize}: in-process callers; env parsing never uses it.
         *
         * @param host the server's host
         * @param port its port
         * @param database the database
         * @param user the user
         * @param password the user's password
         * @param poolSize the connections of both pools at most
         * @param sslMode how the link is secured
         * @param sslRootCert the CA of a verifying mode
         * @param durability what an accepted message survives
         */
        public Pg(String host, int port, String database, String user, String password, int poolSize, SslMode sslMode, Optional<Path> sslRootCert,
                  Durability durability) {
            this(host, port, database, user, password, poolSize, sslMode, sslRootCert, durability, intakeDefault(poolSize));
        }

        /**
         * The {@link Durability#LOCAL local} profile: in-process callers; env parsing never uses it.
         *
         * @param host the server's host
         * @param port its port
         * @param database the database
         * @param user the user
         * @param password the user's password
         * @param poolSize the connections of both pools at most
         * @param sslMode how the link is secured
         * @param sslRootCert the CA of a verifying mode
         */
        public Pg(String host, int port, String database, String user, String password, int poolSize, SslMode sslMode, Optional<Path> sslRootCert) {
            this(host, port, database, user, password, poolSize, sslMode, sslRootCert, Durability.LOCAL);
        }

        /**
         * A plaintext link ({@link SslMode#DISABLE}, no CA) under the {@link Durability#LOCAL local} profile: in-process callers;
         * env parsing never uses it.
         *
         * @param host the server's host
         * @param port its port
         * @param database the database
         * @param user the user
         * @param password the user's password
         * @param poolSize the connections of both pools at most
         */
        public Pg(String host, int port, String database, String user, String password, int poolSize) {
            this(host, port, database, user, password, poolSize, SslMode.DISABLE, Optional.empty());
        }

        /**
         * The intake's share when {@code RAIL8_PG_POOL_INTAKE} is unset: max(2, min(5, {@code poolSize} / 2)) — 5 of 21 (the
         * default), 4 of 8, 2 of 4, 2 of 3 —, so the work pool keeps at least as many for {@code poolSize} ≥ 4.
         *
         * @param poolSize the connections of both pools
         * @return the intake pool's connections at most
         */
        public static int intakeDefault(int poolSize) {
            return Math.max(2, Math.min(5, poolSize / 2));
        }

        /**
         * The work pool's share: everything but the intake pool.
         *
         * @return {@code poolSize - intakePoolSize}
         */
        public int workPoolSize() {
            return poolSize - intakePoolSize;
        }

        /** The password redacted: a log line never carries it; the mode and the CA's path are shown. */
        @Override
        public String toString() {
            return "Pg[host=" + host + ", port=" + port + ", database=" + database + ", user=" + user + ", password=***, poolSize=" + poolSize
                    + ", sslMode=" + sslMode + ", sslRootCert=" + sslRootCert + ", durability=" + durability + ", intakePoolSize=" + intakePoolSize
                    + ", poolWait=" + poolWait + ", poolQueue=" + poolQueue + ", idleTimeout=" + idleTimeout + "]";
        }
    }

    /**
     * The intake's group commit: saves waiting while a group is in flight go together, in one transaction.
     *
     * @param max members of a group at most; 1 = no grouping
     * @param bytes the bytes a group binds at most (a member above it goes alone)
     * @param window how long a partial group waits for members while a group is in flight; zero = until a group completes
     * @param concurrency groups in flight at most, each on a connection of its own
     * @since 0.1
     */
    public record IntakeGroup(int max, long bytes, Duration window, int concurrency) {

        /**
         * A group of one per save, sent at once — as many in flight as the largest pool (1024); the pool's own wait bounds them: the
         * intake built without a group.
         */
        public static final IntakeGroup SINGLE = new IntakeGroup(1, 64 * MIB, Duration.ZERO, 1024);

        /**
         * Groups in flight at most over an intake share of {@code intakePoolSize}: intakePoolSize − 1 commit connections, one
         * connection left for the intake's other statements (max(1, …) for a share the constructor refuses).
         */
        static int bound(int intakePoolSize) {
            return Math.max(1, intakePoolSize - 1);
        }

        /** The defaults (64, 1 MiB, PT0.001S) with min(4, {@link #bound}) groups in flight over an intake pool of {@code intakePoolSize}. */
        public static IntakeGroup defaults(int intakePoolSize) {
            return new IntakeGroup(64, MIB, Duration.ofMillis(1), Math.min(4, bound(intakePoolSize)));
        }
    }

    /**
     * The blob store's tiers. A body below the tree limit is one buffer, and so is one in the memory tier: both are at most
     * {@link Integer#MAX_VALUE}; the memory tier is never above the budget.
     *
     * @param treeLimit {@code RAIL8_BLOB_TREE_LIMIT} (8 MiB)
     * @param memoryTier {@code RAIL8_BLOB_MEMORY_TIER} (1 MiB, at least 4096)
     * @param memoryBudget {@code RAIL8_BLOB_MEMORY_BUDGET} (256 MiB)
     * @param durableMax {@code RAIL8_BLOB_DURABLE_MAX} (1 MiB, at most 64 MiB): the largest max body an at-least-once flow
     *                   may declare
     * @since 0.1
     */
    public record Blobs(long treeLimit, long memoryTier, long memoryBudget, long durableMax) {}

    /**
     * Where the cache of custom code the nodes share lives.
     *
     * @param valkey {@code RAIL8_VALKEY_URI}, a {@code redis://} or {@code rediss://} URI with a host (none: the cache is held in the
     *               node's memory, and each node loads what its steps cache on its own)
     * @since 0.1
     */
    public record Cache(Optional<URI> valkey) {
        /** No Valkey. */
        static final Cache DEFAULTS = new Cache(Optional.empty());

        /** The Valkey URI as {@link #shown}: a log line never carries its user info or its query. */
        @Override
        public String toString() {
            return "Cache[valkey=" + valkey.map(Cache::shown) + "]";
        }

        /**
         * {@code uri} (one {@link #from} accepted: it has a host) as {@code scheme://host[:port][/db]}, built from its parsed parts:
         * its user info, query and fragment, and a path that is no {@code /<digits>} database, are left out — each may carry a
         * password (a {@code user:password@} as well as a {@code ?password=}).
         */
        static String shown(URI uri) {
            String port = uri.getPort() < 0 ? "" : ":" + uri.getPort();
            String db = DB.matcher(uri.getPath()).matches() ? uri.getPath() : "";
            return uri.getScheme() + "://" + uri.getHost() + port + db;
        }
    }

    /**
     * How many sends each target system may have in flight and how long a send waits for a permit, the node's one
     * {@link Targets} is built from: the {@code defaults} of every target, and the {@code overrides} by target key, each with the
     * default maxWait. Never unlimited: maxCalls 1 to 10000, maxWait PT0.001S to PT5M.
     *
     * @param defaults {@code RAIL8_TARGET_MAX_CALLS} (16) and {@code RAIL8_TARGET_MAX_WAIT} (PT5S)
     * @param overrides {@code RAIL8_TARGET_LIMITS}, {@code <target>=<n>,...} (none): each key in the form
     *                  {@link dev.rail8.api.Component#target} names a target — {@code scheme://host:port}, lower-cased, the default
     *                  port of http (80), https (443) and sftp (22) filled in, an IPv6 literal in its brackets; another scheme needs
     *                  its port — so it matches what a component answers
     * @since 0.1
     */
    public record TargetLimits(Targets.Limit defaults, Map<String, Targets.Limit> overrides) {
        /** 16 calls, PT5S ({@link Targets#DEFAULTS}), no override. */
        static final TargetLimits DEFAULTS = new TargetLimits(Targets.DEFAULTS, Map.of());

        public TargetLimits {
            Objects.requireNonNull(defaults, "defaults");
            overrides = Map.copyOf(overrides);
        }
    }

    private static final long MIB = 1024L * 1024;
    /** The least RAIL8_BLOB_MEMORY_TIER: the least RAIL8_JOURNAL_RECORD_MAX, which is at most the tier. */
    private static final long MEMORY_TIER_MIN = 4096;
    /** RAIL8_JOURNAL_RECORD_MAX by default, or the memory tier when that is smaller. */
    private static final long RECORD_MAX_DEFAULT = 256 * 1024;
    private static final long GIB = 1024 * MIB;
    /** RAIL8_MAX_PACKAGE_BYTES by default: the most bytes one package's files may hold. */
    public static final long MAX_PACKAGE_BYTES_DEFAULT = 64 * MIB;
    private static final Set<String> REDIS = Set.of("redis", "rediss");
    /** The {@code RAIL8_PG_HOST} values that default to {@code RAIL8_PG_SSL_MODE=disable}: written as-is, never resolved. */
    private static final Set<String> PG_LOOPBACK = Set.of("localhost", "127.0.0.1", "::1");
    /** The one path of a Valkey URI that is printed: its database number. */
    private static final Pattern DB = Pattern.compile("/\\d+");
    /** The most calls in flight one target may be given. */
    private static final int TARGET_MAX_CALLS = 10_000;
    /** A target key: {@code scheme://host[:port]}, the host a name or a bracketed IPv6 literal; nothing after the authority. */
    private static final Pattern TARGET = Pattern.compile("([a-z][a-z0-9+.-]*)://(\\[[0-9a-f:.]+]|[^\\[\\]/:?#@=,\\s]+)(?::([0-9]{1,5}))?");
    /** The schemes whose target key may leave out the port, and the port it then names (Component.target). */
    private static final Map<String, Integer> DEFAULT_PORTS = Map.of("http", 80, "https", 443, "sftp", 22);
    /** The retention job's defaults: a max age of P7D, an interval of PT1H, batches of 1000 rows. */
    private static final Retention.Config RETENTION_DEFAULTS = new Retention.Config(Duration.ofDays(7), Duration.ofHours(1), 1000);
    /** The shortest and the longest CPU-time sampling period. */
    private static final Duration CPU_SAMPLING_MIN = Duration.ofMillis(1);
    private static final Duration CPU_SAMPLING_MAX = Duration.ofMillis(100);
    private static final Duration GROUP_WINDOW_MAX = Duration.ofMillis(50);
    /** The node lease's defaults and bound. */
    private static final Duration NODE_LEASE_DEFAULT = Duration.ofSeconds(30);
    private static final Duration NODE_LEASE_RENEW_DEFAULT = Duration.ofSeconds(5);
    private static final Duration NODE_LEASE_MAX = Duration.ofMinutes(10);
    private static final int RETRIES_COUNT_MAX = 100;
    private static final Duration RETRIES_INTERVAL_MIN = Duration.ofSeconds(1);
    private static final Duration RETRIES_INTERVAL_MAX = Duration.ofHours(24);
    private static final Duration POOL_WAIT_MIN = Duration.ofMillis(1);
    private static final Duration POOL_WAIT_MAX = Duration.ofMinutes(1);
    private static final int POOL_QUEUE_MAX = 65536;
    private static final Duration IDLE_TIMEOUT_MIN = Duration.ofMillis(1);
    private static final Duration IDLE_TIMEOUT_MAX = Duration.ofHours(1);
    private static final String PEER_BIND = "0.0.0.0";
    /** The most {@code RAIL8_JOURNAL_COPIES}: the owner's and one holder's. */
    private static final int COPIES_MAX = 2;

    /**
     * Reads {@code variables} only (never {@link System#getenv()}): the node's configuration, or the refusal naming the key; its
     * {@code RAIL8_SECRET_*} and git variables, as given, are the import of a secret store never written
     * ({@link SecretStore.Import#fromEnv}), its {@code RAIL8_JOURNAL_KEY*} variables its master key source
     * ({@link MasterKeySource#fromEnv}). First each platform secret given as a file ({@code RAIL8_PG_PASSWORD_FILE},
     * {@code RAIL8_ADMIN_TOKEN_FILE}, {@code RAIL8_VALKEY_URI_FILE}, {@code RAIL8_SECRETS_KEY_FILE})
     * is read in place of its variable ({@link SecretFiles#resolve}).
     */
    public static NodeConfig from(Map<String, String> variables) {
        Map<String, String> env = SecretFiles.resolve(variables);
        String name = env.get("RAIL8_ENV");
        if (name == null || name.isBlank()) throw new IllegalArgumentException("RAIL8_ENV must name the environment (dev, ci, test, prod, ...)");
        String nodeId = env.getOrDefault("RAIL8_NODE_ID", env.get("HOSTNAME"));
        if (nodeId == null || !Replicas.NODE_ID.matcher(nodeId).matches()) {
            throw new IllegalArgumentException("RAIL8_NODE_ID (else $HOSTNAME) must be a DNS label of at most 63 lower-case letters, digits and inner dashes, was "
                    + (nodeId == null ? "absent" : "'" + nodeId + "'"));
        }
        String adminTls = env.getOrDefault("RAIL8_ADMIN_TLS", "");
        if (!adminTls.isEmpty() && !adminTls.equals("off")) {
            throw new IllegalArgumentException("RAIL8_ADMIN_TLS must be off or not set, was '" + adminTls + "'");
        }
        AdminServer.Config admin = new AdminServer.Config(env.getOrDefault("RAIL8_ADMIN_HOST", "127.0.0.1"),
                (int) number(env, "RAIL8_ADMIN_PORT", 8081, 0, 65535), Optional.ofNullable(env.get("RAIL8_ADMIN_TOKEN")),
                ServerCertificate.fromEnv(env, "RAIL8_ADMIN_TLS"), adminTls.equals("off"));
        String pgHost = env.getOrDefault("RAIL8_PG_HOST", "localhost");
        int poolSize = (int) number(env, "RAIL8_PG_POOL_SIZE", 21, 2, 1024);
        int intakePoolSize = (int) number(env, "RAIL8_PG_POOL_INTAKE", Pg.intakeDefault(poolSize), 1, 1023);
        Pg pg = new Pg(pgHost, (int) number(env, "RAIL8_PG_PORT", 5432, 1, 65535),
                env.getOrDefault("RAIL8_PG_DATABASE", "rail8"), env.getOrDefault("RAIL8_PG_USER", "rail8"),
                env.getOrDefault("RAIL8_PG_PASSWORD", ""), poolSize, sslMode(env, pgHost), sslRootCert(env),
                durability(env, deployed(name)), intakePoolSize, duration(env, "RAIL8_PG_POOL_WAIT", Pg.POOL_WAIT_DEFAULT),
                (int) number(env, "RAIL8_PG_POOL_QUEUE", Pg.POOL_QUEUE_DEFAULT, 1, POOL_QUEUE_MAX),   // the constructor checks the range too (an in-process Pg)
                duration(env, "RAIL8_PG_IDLE_TIMEOUT", Pg.IDLE_TIMEOUT_DEFAULT));
        long memoryTier = number(env, "RAIL8_BLOB_MEMORY_TIER", MIB, MEMORY_TIER_MIN, Integer.MAX_VALUE);
        long memoryBudget = number(env, "RAIL8_BLOB_MEMORY_BUDGET", 256 * MIB, 1, Long.MAX_VALUE);
        if (memoryTier > memoryBudget) {
            throw new IllegalArgumentException("RAIL8_BLOB_MEMORY_TIER " + memoryTier + " is above RAIL8_BLOB_MEMORY_BUDGET " + memoryBudget);
        }
        Blobs blobs = new Blobs(number(env, "RAIL8_BLOB_TREE_LIMIT", 8 * MIB, 1, Integer.MAX_VALUE), memoryTier, memoryBudget,
                number(env, "RAIL8_BLOB_DURABLE_MAX", MIB, 1, 64 * MIB));
        Path dataDir = Path.of(env.getOrDefault("RAIL8_DATA_DIR", "/var/lib/rail8"));
        return new NodeConfig(nodeId, name, admin, dataDir, stopDeadline(env), number(env, "RAIL8_MAX_PACKAGE_BYTES", MAX_PACKAGE_BYTES_DEFAULT, 1, GIB), pg, blobs,
                Secrets.of(StoreKey.fromEnv(env), SecretStore.Import.fromEnv(variables)), cache(env), retention(env), samplingPeriod(env), targets(env), journal(env, dataDir, nodeId, memoryTier),
                MasterKeySource.fromEnv(env), journalSweep(env), intakeGroup(env, pg.intakePoolSize()), duration(env, "RAIL8_NODE_LEASE", NODE_LEASE_DEFAULT),
                duration(env, "RAIL8_NODE_LEASE_RENEW", NODE_LEASE_RENEW_DEFAULT), retries(env), peer(env, nodeId),
                (int) number(env, "RAIL8_JOURNAL_COPIES", deployed(name) ? COPIES_MAX : 1, 1, COPIES_MAX),
                new Http(env.getOrDefault("RAIL8_HTTP_HOST", Http.DEFAULTS.host()), (int) number(env, "RAIL8_HTTP_PORT", Http.DEFAULTS.port(), 0, 65535),
                        Optional.ofNullable(env.get("RAIL8_HTTP_ORIGIN"))),
                git(env), feed(env), copies(env));
    }

    /** The {@code RAIL8_COPIES_*} keys, absent without {@code RAIL8_COPIES_DIR}; a refusal names the key. */
    private static Optional<WorkingCopies> copies(Map<String, String> env) {
        String dir = env.get("RAIL8_COPIES_DIR");
        if (dir == null) return Optional.empty();
        return Optional.of(new WorkingCopies(Path.of(dir), number(env, "RAIL8_COPIES_CACHE_MAX_BYTES", GIB, WorkingCopies.BYTES_MIN, WorkingCopies.BYTES_MAX),
                number(env, "RAIL8_COPIES_MAX_BYTES", 4 * GIB, WorkingCopies.BYTES_MIN, WorkingCopies.BYTES_MAX)));
    }

    /** The {@code RAIL8_CLICKHOUSE_*} and {@code RAIL8_FEED_*} keys, absent without {@code RAIL8_CLICKHOUSE_URL}; no refusal shows a value. */
    private static Optional<FeedConfig> feed(Map<String, String> env) {
        String raw = env.get("RAIL8_CLICKHOUSE_URL");
        if (raw == null) return Optional.empty();
        URI url;
        try {
            url = new URI(raw);
        } catch (URISyntaxException notAUri) {
            throw new IllegalArgumentException("RAIL8_CLICKHOUSE_URL is refused: it is not a URI (the value is not shown)");
        }
        FeedOptions d = FeedOptions.DEFAULTS;
        FeedOptions options = new FeedOptions(span(env, "RAIL8_FEED_INTERVAL", d.interval(), "PT0.05S", "PT10S"), d.lease(),
                span(env, "RAIL8_FEED_TIMEOUT", d.timeout(), "PT1S", "PT10M"), span(env, "RAIL8_FEED_LAG_WARN", d.lagWarn(), "PT1S", "P1D"), d.gapMax(),
                number(env, "RAIL8_FEED_CATCH_UP", d.catchUp(), 1_000, 1_000_000));
        return Optional.of(new FeedConfig(url, env.getOrDefault("RAIL8_CLICKHOUSE_USER", "default"), env.getOrDefault("RAIL8_CLICKHOUSE_PASSWORD", ""),
                Optional.ofNullable(env.get("RAIL8_CLICKHOUSE_SSL_ROOT_CERT")).map(Path::of), options));
    }

    /**
     * The {@code RAIL8_GIT_*} keys, absent without {@code RAIL8_GIT_BASE}; a refusal names the key, and none repeats the base. The
     * git user and token are not read here: the import of a store never written takes them.
     */
    private static Optional<GitSettings> git(Map<String, String> env) {
        String raw = env.get("RAIL8_GIT_BASE");
        if (raw == null) return Optional.empty();
        URI base;
        try {
            base = new URI(raw);
        } catch (URISyntaxException notAUri) {
            throw new IllegalArgumentException("RAIL8_GIT_BASE is refused: it is not a URI (the value is not shown)");
        }
        return Optional.of(new GitSettings(base, env.getOrDefault("RAIL8_GIT_PATH", ""), Optional.ofNullable(env.get("RAIL8_GIT_REF")),
                span(env, "RAIL8_GIT_TIMEOUT", GitSettings.TIMEOUT_DEFAULT, GitSettings.TIMEOUT_MIN.toString(), GitSettings.TIMEOUT_MAX.toString()),
                number(env, "RAIL8_GIT_MAX_BYTES", GitSettings.MAX_BYTES_DEFAULT, GitSettings.MAX_BYTES_MIN, GitSettings.MAX_BYTES_MAX),
                span(env, "RAIL8_GIT_CHECK_EVERY", GitSettings.CHECK_EVERY_DEFAULT, GitSettings.CHECK_EVERY_MIN.toString(), GitSettings.CHECK_EVERY_MAX.toString()),
                span(env, "RAIL8_GIT_CHECK_TIMEOUT", GitSettings.CHECK_TIMEOUT_DEFAULT, GitSettings.CHECK_TIMEOUT_MIN.toString(),
                        GitSettings.CHECK_TIMEOUT_MAX.toString())));
    }

    /** The {@code RAIL8_PEER_*} keys: each range-checked naming its key. */
    private static PeerConfig peer(Map<String, String> env, String nodeId) {
        return new PeerConfig(env.getOrDefault("RAIL8_PEER_BIND", PEER_BIND), (int) number(env, "RAIL8_PEER_PORT", PeerConfig.PORT, 0, 65535),
                env.getOrDefault("RAIL8_PEER_HOST", nodeId),
                span(env, "RAIL8_PEER_TIMEOUT", PeerConfig.TIMEOUT, PeerConfig.TIMEOUT_MIN.toString(), PeerConfig.TIMEOUT_MAX.toString()),
                (int) number(env, "RAIL8_PEER_READS", PeerConfig.READS, 1, PeerConfig.READS_MAX));
    }

    /** The {@code RAIL8_RETRIES_*} keys: each range-checked naming its key; no growth, the interval its own cap. */
    private static RetryPolicy retries(Map<String, String> env) {
        int count = (int) number(env, "RAIL8_RETRIES_COUNT", FlowBuilder.DEFAULT_RETRIES.attempts(), 0, RETRIES_COUNT_MAX);
        Duration interval = span(env, "RAIL8_RETRIES_INTERVAL", FlowBuilder.DEFAULT_RETRIES.initial(), RETRIES_INTERVAL_MIN.toString(),
                RETRIES_INTERVAL_MAX.toString());
        return new RetryPolicy(count, interval, interval, 1.0);
    }

    /** {@code RAIL8_PG_DURABILITY} as written; unset, {@code ha} when {@code deployed}, else {@code local}. */
    private static Pg.Durability durability(Map<String, String> env, boolean deployed) {
        String raw = env.get("RAIL8_PG_DURABILITY");
        if (raw == null) return deployed ? Pg.Durability.HA : Pg.Durability.LOCAL;
        for (Pg.Durability profile : Pg.Durability.values()) {
            if (profile.toString().equals(raw)) return profile;
        }
        throw new IllegalArgumentException("RAIL8_PG_DURABILITY must be local (a single server's commit) or ha (a commit that waits for a "
                + "synchronous standby), was '" + raw + "'");
    }

    /** {@code RAIL8_PG_SSL_MODE} as written; unset, {@code disable} on a loopback {@code host}, else {@code verify-full}. */
    private static Pg.SslMode sslMode(Map<String, String> env, String host) {
        String raw = env.get("RAIL8_PG_SSL_MODE");
        if (raw == null) return PG_LOOPBACK.contains(host) ? Pg.SslMode.DISABLE : Pg.SslMode.VERIFY_FULL;
        for (Pg.SslMode mode : Pg.SslMode.values()) {
            if (mode.toString().equals(raw)) return mode;
        }
        throw new IllegalArgumentException("RAIL8_PG_SSL_MODE must be disable, verify-ca or verify-full (TLS without verification is not offered), was '"
                + raw + "'");
    }

    /**
     * {@code RAIL8_PG_SSL_ROOT_CERT} as given, once its first byte was read, under any mode: a missing file, a directory, a file
     * the node cannot read and an empty file (a CA that trusts nothing) are refused at start naming both keys, never at the first
     * handshake; whether a mode needs a CA at all, {@link Pg}'s constructor checks.
     */
    private static Optional<Path> sslRootCert(Map<String, String> env) {
        Optional<Path> ca = Optional.ofNullable(env.get("RAIL8_PG_SSL_ROOT_CERT")).map(Path::of);
        if (ca.isPresent()) {
            int first;
            try (InputStream in = Files.newInputStream(ca.get())) {
                first = in.read();
            } catch (IOException e) {
                throw new IllegalArgumentException("RAIL8_PG_SSL_ROOT_CERT " + ca.get() + " (the CA of RAIL8_PG_SSL_MODE) cannot be read: " + e, e);
            }
            if (first < 0) {
                throw new IllegalArgumentException("RAIL8_PG_SSL_ROOT_CERT " + ca.get() + " (the CA of RAIL8_PG_SSL_MODE) is empty: a CA without a"
                        + " certificate trusts nothing");
            }
        }
        return ca;
    }

    /**
     * The {@code RAIL8_INTAKE_GROUP_*} keys over an intake pool of {@code intakePoolSize}: each range-checked naming its key; the
     * concurrency's bound by the intake pool is the record's ({@link NodeConfig#NodeConfig}).
     */
    private static IntakeGroup intakeGroup(Map<String, String> env, int intakePoolSize) {
        IntakeGroup defaults = IntakeGroup.defaults(intakePoolSize);
        return new IntakeGroup((int) number(env, "RAIL8_INTAKE_GROUP_MAX", defaults.max(), 1, 1024),
                number(env, "RAIL8_INTAKE_GROUP_BYTES", defaults.bytes(), 64 * 1024, 64 * MIB), groupWindow(env, defaults.window()),
                (int) number(env, "RAIL8_INTAKE_GROUP_CONCURRENCY", defaults.concurrency(), 1, 64));
    }

    /** {@code RAIL8_INTAKE_GROUP_WINDOW}: an ISO-8601 duration in whole milliseconds from PT0S to PT0.05S, else refused naming the key. */
    private static Duration groupWindow(Map<String, String> env, Duration fallback) {
        String raw = env.get("RAIL8_INTAKE_GROUP_WINDOW");
        if (raw == null) return fallback;
        Duration window;
        try {
            window = Duration.parse(raw);
        } catch (DateTimeParseException notIso) {
            window = Duration.ofDays(1);   // refused below, as any value out of range
        }
        if (window.isNegative() || window.compareTo(GROUP_WINDOW_MAX) > 0 || window.getNano() % 1_000_000 != 0) {
            throw new IllegalArgumentException("RAIL8_INTAKE_GROUP_WINDOW must be an ISO-8601 duration in whole milliseconds from PT0S to "
                    + GROUP_WINDOW_MAX + ", was '" + raw + "'");
        }
        return window;
    }

    /** The {@code RAIL8_JOURNAL_SWEEP_*} and {@code RAIL8_JOURNAL_KEEP_MAX_AGE} keys; no ISO-8601 duration is refused naming its key. */
    private static SweepConfig journalSweep(Map<String, String> env) {
        return new SweepConfig(duration(env, "RAIL8_JOURNAL_SWEEP_INTERVAL", SweepConfig.DEFAULTS.interval()),
                duration(env, "RAIL8_JOURNAL_SWEEP_GRACE", SweepConfig.DEFAULTS.grace()),
                duration(env, "RAIL8_JOURNAL_KEEP_MAX_AGE", SweepConfig.DEFAULTS.keepMaxAge()));
    }

    /**
     * The {@code RAIL8_JOURNAL_*} limits and directory, each with its design default; a value that is no number or
     * no ISO-8601 duration is refused here naming its key, a range by {@link JournalConfig} naming its key.
     */
    private static JournalConfig journal(Map<String, String> env, Path dataDir, String nodeId, long memoryTier) {
        Path dir = Path.of(env.getOrDefault("RAIL8_JOURNAL_DIR", dataDir.resolve("journal").toString()));
        return new JournalConfig(dir, number(env, "RAIL8_JOURNAL_SEGMENT_BYTES", 64 * MIB, Long.MIN_VALUE, Long.MAX_VALUE),
                (int) number(env, "RAIL8_JOURNAL_SEGMENT_RECORDS", 65_536, 1, Integer.MAX_VALUE),
                duration(env, "RAIL8_JOURNAL_SEGMENT_AGE", Duration.ofSeconds(1)),
                number(env, "RAIL8_JOURNAL_PENDING_BYTES", 16 * MIB, Long.MIN_VALUE, Long.MAX_VALUE),
                duration(env, "RAIL8_JOURNAL_APPEND_WAIT", Duration.ofSeconds(5)),
                number(env, "RAIL8_JOURNAL_RECORD_MAX", Math.min(RECORD_MAX_DEFAULT, memoryTier), Long.MIN_VALUE, Long.MAX_VALUE), nodeId,
                number(env, "RAIL8_JOURNAL_MAX_BYTES", JournalConfig.MAX_BYTES, Long.MIN_VALUE, Long.MAX_VALUE),
                (int) number(env, "RAIL8_JOURNAL_READ_CHANNELS", JournalConfig.READ_CHANNELS, Integer.MIN_VALUE, Integer.MAX_VALUE),
                Optional.ofNullable(env.get("RAIL8_JOURNAL_ACCEPT_LOSS")));
    }

    /** {@code key}'s ISO-8601 duration, {@code fallback} when the key is absent; its range is the caller's to check. */
    private static Duration duration(Map<String, String> env, String key, Duration fallback) {
        String raw = env.get(key);
        if (raw == null) return fallback;
        try {
            return Duration.parse(raw);
        } catch (DateTimeParseException notIso) {
            throw new IllegalArgumentException(key + " must be an ISO-8601 duration such as " + fallback + ", was '" + raw + "'");
        }
    }

    /**
     * The {@code RAIL8_TARGET_*} keys; a refusal names the key, and for a {@code RAIL8_TARGET_LIMITS} entry the entry —
     * by its text, or by its position only when the value holds an {@code @} anywhere: userinfo, a password among
     * it, may hold a comma the split cuts at, so no entry's text is shown then, and neither is its target.
     */
    private static TargetLimits targets(Map<String, String> env) {
        int maxCalls = (int) number(env, "RAIL8_TARGET_MAX_CALLS", Targets.DEFAULTS.maxCalls(), 1, TARGET_MAX_CALLS);
        Duration maxWait = span(env, "RAIL8_TARGET_MAX_WAIT", Targets.DEFAULTS.maxWait(), "PT0.001S", "PT5M");
        String raw = env.getOrDefault("RAIL8_TARGET_LIMITS", "");
        Map<String, Targets.Limit> overrides = new LinkedHashMap<>();
        boolean secret = raw.indexOf('@') >= 0;   // decided on the whole value, before the split
        if (!raw.isBlank()) {
            String[] entries = raw.split(",", -1);
            for (int i = 0; i < entries.length; i++) {
                String entry = entries[i];
                String named = secret ? "entry " + (i + 1) + " of " + entries.length : "entry '" + entry + "'";
                int eq = entry.indexOf('=');
                String key = eq < 0 ? "" : canonicalTarget(entry.substring(0, eq).strip());
                int calls = eq < 0 ? 0 : limitCalls(entry.substring(eq + 1).strip());
                if (key.isEmpty() || calls == 0) {
                    throw new IllegalArgumentException("RAIL8_TARGET_LIMITS " + named + " must be <target>=<n>: a target scheme://host[:port]"
                            + " (a port for a scheme other than http, https and sftp) and n from 1 to " + TARGET_MAX_CALLS);
                }
                if (overrides.putIfAbsent(key, new Targets.Limit(calls, maxWait)) != null) {
                    throw new IllegalArgumentException("RAIL8_TARGET_LIMITS " + named + " names " + (secret ? "the target of an earlier entry" : key) + " again");
                }
            }
        }
        return new TargetLimits(new Targets.Limit(maxCalls, maxWait), overrides);
    }

    /**
     * {@code raw} as {@link dev.rail8.api.Component#target} names a target — {@code scheme://host:port}, lower-cased, the default
     * port of http, https and sftp filled in — or empty when it is none: no scheme, userinfo, a path, a query, no port where the
     * scheme has no default, a port out of 1..65535.
     */
    private static String canonicalTarget(String raw) {
        Matcher m = TARGET.matcher(raw.toLowerCase(Locale.ROOT));
        if (!m.matches()) return "";
        String scheme = m.group(1);
        Integer port = m.group(3) == null ? DEFAULT_PORTS.get(scheme) : Integer.valueOf(m.group(3));
        if (port == null || port < 1 || port > 65535) return "";
        return scheme + "://" + m.group(2) + ":" + port;
    }

    /** {@code raw} as a target's maxCalls, 1 to {@link #TARGET_MAX_CALLS}; 0 when it is none. */
    private static int limitCalls(String raw) {
        try {
            int calls = Integer.parseInt(raw);
            return calls < 1 || calls > TARGET_MAX_CALLS ? 0 : calls;
        } catch (NumberFormatException notAnInt) {
            return 0;
        }
    }

    /**
     * {@code RAIL8_CPU_SAMPLING}: {@code off} (also when absent) is empty; else an ISO-8601 duration in whole milliseconds from
     * {@link #CPU_SAMPLING_MIN} to {@link #CPU_SAMPLING_MAX}; anything else is refused naming the key.
     */
    private static Optional<Duration> samplingPeriod(Map<String, String> env) {
        String raw = env.getOrDefault("RAIL8_CPU_SAMPLING", "off");
        if (raw.equals("off")) return Optional.empty();
        Duration period;
        try {
            period = Duration.parse(raw);
        } catch (DateTimeParseException notIso) {
            period = Duration.ZERO;   // refused below, as any value out of range
        }
        if (period.compareTo(CPU_SAMPLING_MIN) < 0 || period.compareTo(CPU_SAMPLING_MAX) > 0 || period.getNano() % 1_000_000 != 0) {
            throw new IllegalArgumentException("RAIL8_CPU_SAMPLING must be off or an ISO-8601 duration in whole milliseconds from " + CPU_SAMPLING_MIN
                    + " to " + CPU_SAMPLING_MAX + " (the CPU-time sampling period, D-094), was '" + raw + "'");
        }
        return Optional.of(period);
    }

    /** The {@code RAIL8_RETENTION_*} keys; a refusal names the key and its bounds, never the value. */
    private static Retention.Config retention(Map<String, String> env) {
        Duration maxAge = span(env, "RAIL8_RETENTION_MAX_AGE", RETENTION_DEFAULTS.maxAge(), "PT1H", "P366D");
        Duration auditMaxAge = span(env, "RAIL8_AUDIT_MAX_AGE", RETENTION_DEFAULTS.auditMaxAge(), "P30D", "P3660D");
        if (auditMaxAge.compareTo(maxAge) < 0) {
            throw new IllegalArgumentException("RAIL8_AUDIT_MAX_AGE is shorter than RAIL8_RETENTION_MAX_AGE (the values are not shown): "
                    + "a message's status reads its cancel from the audit, so the audit outlives the messages");
        }
        Duration interval = span(env, "RAIL8_RETENTION_INTERVAL", RETENTION_DEFAULTS.interval(), "PT1M", "P1D");
        String raw = env.get("RAIL8_RETENTION_BATCH");
        int batch = RETENTION_DEFAULTS.batch();
        if (raw != null) {
            try {
                batch = Integer.parseInt(raw);
            } catch (NumberFormatException notAnInt) {
                batch = 0;   // refused below: a word, a fraction or beyond an int is no batch either
            }
            if (batch < 1 || batch > 10_000) {
                throw new IllegalArgumentException("RAIL8_RETENTION_BATCH must be a whole number of rows from 1 to 10000 (the value is not shown)");
            }
        }
        return new Retention.Config(maxAge, auditMaxAge, interval, batch);
    }

    /**
     * {@code key}'s ISO-8601 duration within [{@code min}, {@code max}] (ISO-8601 both), {@code fallback} when the key is absent; a
     * refusal names the key and the bounds, never the value.
     */
    private static Duration span(Map<String, String> env, String key, Duration fallback, String min, String max) {
        String raw = env.get(key);
        if (raw == null) return fallback;
        Duration value;
        try {
            value = Duration.parse(raw);
        } catch (DateTimeParseException notIso) {
            value = Duration.ZERO;   // refused below, as any value out of range
        }
        if (value.compareTo(Duration.parse(min)) < 0 || value.compareTo(Duration.parse(max)) > 0) {
            throw new IllegalArgumentException(key + " must be an ISO-8601 duration from " + min + " to " + max + " (the value is not shown)");
        }
        return value;
    }

    /** The {@code RAIL8_VALKEY_URI} key. */
    private static Cache cache(Map<String, String> env) {
        return new Cache(Optional.ofNullable(env.get("RAIL8_VALKEY_URI")).map(NodeConfig::valkey));
    }

    /**
     * {@code RAIL8_VALKEY_URI}: a redis:// or rediss:// URI with a host; a refusal never shows the value, which may carry a
     * password.
     */
    private static URI valkey(String raw) {
        URI uri;
        try {
            uri = new URI(raw);
        } catch (URISyntaxException notAUri) {
            throw notValkey("it is no URI");
        }
        // a URI without a scheme has none: never in the set, and Set.contains takes no null
        if (!REDIS.contains(Objects.toString(uri.getScheme(), ""))) throw notValkey("its scheme is neither");
        // an unencoded '/', '?' or '#' in a password ends the authority there: parsed as a registry name, it has no host
        if (uri.getHost() == null) throw notValkey("it has no host (a '/', '?' or '#' in a password must be percent-encoded)");
        return uri;
    }

    private static IllegalArgumentException notValkey(String why) {
        return new IllegalArgumentException("RAIL8_VALKEY_URI must be a redis:// or rediss:// URI with a host, such as redis://valkey:6379, but "
                + why + " (the value is not shown: it may carry a password)");
    }

    /** {@code key}'s whole number within [{@code min}, {@code max}], {@code fallback} when the key is absent. */
    private static long number(Map<String, String> env, String key, long fallback, long min, long max) {
        String raw = env.get(key);
        if (raw == null) return fallback;
        long value;
        try {
            value = Long.parseLong(raw);
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException(key + " must be a whole number, was '" + raw + "'");
        }
        if (value < min || value > max) throw new IllegalArgumentException(key + " must be between " + min + " and " + max + ", was " + value);
        return value;
    }

    private static Duration stopDeadline(Map<String, String> env) {
        String raw = env.get("RAIL8_STOP_DEADLINE");
        if (raw == null) return Duration.ofSeconds(10);
        Duration deadline;
        try {
            deadline = Duration.parse(raw);
        } catch (DateTimeParseException notIso) {
            throw new IllegalArgumentException("RAIL8_STOP_DEADLINE must be an ISO-8601 duration such as PT10S, was '" + raw + "'");
        }
        if (deadline.isNegative()) throw new IllegalArgumentException("RAIL8_STOP_DEADLINE must not be negative, was " + raw);
        return deadline;
    }
}
