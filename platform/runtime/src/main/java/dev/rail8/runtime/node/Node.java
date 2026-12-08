package dev.rail8.runtime.node;

import dev.rail8.api.Component;
import dev.rail8.api.Expressions;
import dev.rail8.api.Hasher;
import dev.rail8.api.Health;
import dev.rail8.api.IdGenerator;
import dev.rail8.api.Runtime;
import dev.rail8.api.StepFactory;
import dev.rail8.api.Timer;
import dev.rail8.api.plugin.AdminService;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.core.admission.Targets;
import dev.rail8.core.batch.BatchingWriter;
import dev.rail8.core.cache.Caches;
import dev.rail8.core.cache.InMemoryCache;
import dev.rail8.core.flow.Workers;
import dev.rail8.core.node.NodeLease;
import dev.rail8.core.record.MessageStore;
import dev.rail8.core.record.Meter;
import dev.rail8.core.record.StepCpu;
import dev.rail8.ingress.SharedHttpPort;
import dev.rail8.runtime.access.Argon2id;
import dev.rail8.runtime.access.HashPlaces;
import dev.rail8.runtime.access.PgAccess;
import dev.rail8.runtime.admin.AdminServer;
import dev.rail8.runtime.blob.TieredBlobStore;
import dev.rail8.runtime.cache.ValkeyCache;
import dev.rail8.runtime.config.ConfigObjects;
import dev.rail8.runtime.config.StoredEnvironment;
import dev.rail8.runtime.db.Deadlines;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.deploy.Deployments;
import dev.rail8.runtime.deploy.PgDeploymentStore;
import dev.rail8.runtime.copies.CopiesLimits;
import dev.rail8.runtime.copies.PgCopies;
import dev.rail8.runtime.git.CredentialsCheck;
import dev.rail8.runtime.git.GitSettings;
import dev.rail8.runtime.feed.Feed;
import dev.rail8.runtime.feed.FeedConfig;
import dev.rail8.runtime.feed.HttpFeedTarget;
import dev.rail8.runtime.journal.Journal;
import dev.rail8.runtime.journal.JournalFiles;
import dev.rail8.runtime.journal.JournalKeys;
import dev.rail8.runtime.journal.PgSegmentRows;
import dev.rail8.runtime.journal.SegmentSweeper;
import dev.rail8.runtime.journal.peer.PeerIdentity;
import dev.rail8.runtime.journal.peer.PeerReads;
import dev.rail8.runtime.journal.peer.PeerServer;
import dev.rail8.runtime.plugin.Plugins;
import dev.rail8.runtime.queue.PgFailedMessages;
import dev.rail8.runtime.queue.PgWorkQueue;
import dev.rail8.runtime.queue.PgWorkSignals;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.runtime.secret.StoreKey;
import dev.rail8.runtime.store.PgDlq;
import dev.rail8.runtime.store.PgIntake;
import dev.rail8.runtime.store.PgMessageList;
import dev.rail8.runtime.store.PgMessageStore;
import dev.rail8.runtime.store.Retention;
import dev.rail8.runtime.time.VertxTimer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.net.ClientSSLOptions;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.PemTrustOptions;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;

import javax.crypto.SecretKey;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A running node: the Postgres stores, the blob store, the components and the admin API on its caller's
 * Vert.x. {@link #start} and {@link #close} block on Vert.x futures: call them on a virtual thread.
 *
 * <p>{@code start} builds the four pools (the intake pool of {@code RAIL8_PG_POOL_INTAKE} connections for the
 * at-least-once saves and the journal's segment rows, the work pool of the rest of {@code RAIL8_PG_POOL_SIZE} for everything
 * else, the access pool of {@value #ACCESS_POOL_SIZE} connections for the admin API's users and sessions, and the counts' pool of
 * {@value #COUNTS_POOL_SIZE} connections for the counts by status of the list of messages; no connection yet), the timer, ids and clock, builds the components from them and from the
 * node's blob store (bound once the journal is open, see below) and its HTTP port ({@code RAIL8_HTTP_HOST}:{@code RAIL8_HTTP_PORT},
 * not listening yet), refuses two components for one scheme and a component whose HTTP prefix is refused
 * ({@link SharedHttpPort#prefixes}) (in every environment) and, in a deployed environment, a mock binding — the scheme {@code mock}, or a component
 * class in {@code dev.rail8.components.mock..} or {@code dev.rail8.testkit..} — before it touches Postgres, and loads the body journal's master key
 * (from {@code RAIL8_JOURNAL_KEY_FILE}, {@code RAIL8_JOURNAL_KEY} or the opted-in generated one; none refuses the start, so a
 * keyless node migrates nothing). It then checks its durability profile ({@code RAIL8_PG_DURABILITY},
 * {@link PgDurability}) in one read on the intake pool before it migrates, so a refused node leaves its database untouched, migrates the
 * database, opens the body journal in {@code RAIL8_JOURNAL_DIR}
 * (every {@code journal_keys} row unwrapped under the master key, then its {@code LOCK}, its identity and its segment rows), opens
 * the peer link's listener on {@code RAIL8_PEER_BIND}:{@code RAIL8_PEER_PORT} (other nodes READ this journal's records
 * through it, under the master key's proof), joins the membership as a new incarnation of its node id with the link's address
 * ({@code RAIL8_PEER_HOST} and the port it bound: a
 * {@link NodeLease} over a {@link PgMembership} on a connection of its own, renewed every {@code RAIL8_NODE_LEASE_RENEW}, each renew
 * answering the live peers' addresses; its fence fences every at-least-once worker the deployments build; superseded, the node halts —
 * the process exits with {@value #SUPERSEDED}), reads the configuration of the environment whole and writes what it holds into its
 * row of {@code nodes} ({@link StoredEnvironment}; a store it cannot read refuses the start), builds the blob store on the journal (bodies in the journal under the
 * {@code default} tenant's key, their refs in the work pool, bounded by {@code RAIL8_BLOB_DURABLE_MAX}; no spool; a body in another
 * live node's journal read through the peer link) and states its notices once — the profile's, one journal copy and, when no
 * other member is live, that nobody takes its items over —, opens the stores (the work queue claiming only what this journal holds) and
 * the cache of custom code (in the Valkey of {@code RAIL8_VALKEY_URI}, over a client the node builds; without it in the node's
 * memory, with one WARNING), builds the {@link Deployments} over them, the node's holdings of its exclusive inputs in the
 * {@code inputs} table ({@link PgInputs}) and the node's
 * one {@link Targets} ({@code RAIL8_TARGET_*}: every flow it builds sends under it, across packages and versions), starts the
 * {@link CpuSampler} when {@code RAIL8_CPU_SAMPLING} sets a period, binds the HTTP port — until the start returns it answers
 * 503 for every path no mount takes, after that 503 for the path of a flow deployed here whose consumer has not mounted it at the
 * moment and 404 for any other ({@link Deployments#serves}) — restores
 * what the pool's records name ({@link Deployments#restore}: rows that cannot be read or a data directory that cannot be
 * written fail the start; a package or a flow that cannot be restored is listed FAILED and the node starts), starts the check of
 * the git credentials when the node deploys from git (its first check at once on a virtual thread of its own, then every
 * {@code RAIL8_GIT_CHECK_EVERY}; its outcome in {@code /health}'s {@code git} and {@code GET /admin/git}, never in a check), builds the
 * {@link Retention} job over the work pool, the clock and the timer ({@code RAIL8_RETENTION_*}, {@code RAIL8_AUDIT_MAX_AGE}), the
 * users and sessions of the admin API over the access pool ({@link PgAccess}, {@value #ACCESS_POOL_SIZE} connections of its own,
 * so the admin API's door never waits for the work pool; a WARNING when {@code RAIL8_ADMIN_TOKEN} is the emergency key) and only then starts the admin server with the deploy, work and retry routes, the flows' CPU (the sampler's aggregate, read every 5 s on the node's timer and failed once a read failed, or off) and the health checks
 * {@code postgres}, {@code deployments} (DEGRADED while
 * anything is listed FAILED or RESTARTING, never DOWN, {@link Deployments#health}) and {@code journal} ({@link Journal#health}: DOWN once it failed and
 * stopped, DEGRADED while a segment row is retried), then the
 * retention job, whose first run begins at once and does not hold
 * the start, then the journal's {@link SegmentSweeper} ({@code RAIL8_JOURNAL_SWEEP_*}, its first pass an interval later); when any of this fails, what was opened closes again — the deployments first (the
 * restored flows stop while the pools are open; a stop that fails is added to the start's failure as suppressed), then the HTTP port, then the node lease
 * and its connection, then the sampler, then the work queue's completion batch, then the work events, then the peer link (its reads,
 * then its listener), then the journal, the store, the intake pool, the work pool, the access pool, the counts' pool, the Valkey client — so nothing is left running, listening
 * or pooled; {@code /ready}'s lifecycle is UP only once the start returns. {@code close} first marks the node not ready
 * ({@code /ready} 503), then closes the deployments — no deploy is taken any more and every deployed flow stops within {@code RAIL8_STOP_DEADLINE}, its
 * exclusive input released, while the admin port still answers; a request a consumer took on the HTTP port and has not answered by that deadline is
 * reset — then closes the HTTP port, then stops renewing the node lease and closes its connection (the row expires;
 * a peer or the next start takes the items over), then closes the sampler (if one runs), then stops the admin server, then closes the retention job (no next run; the
 * batch in flight commits or rolls back first), then the sweeper (its pass in flight ends first), then the work queue's completion
 * batch (every completion handed over answered first), then the work events, then the peer link (its reads, then its
 * listener), then closes the journal (its spills and persists in flight first; its {@code LOCK}
 * given up), then flushes and closes the message store, then closes the intake pool, then the work pool, then the access pool,
 * then the counts' pool, then the Valkey client, each step even when the one before failed; Vert.x stays its caller's.
 *
 * @since 0.1
 */
public final class Node implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(Node.class.getName());

    /** Where a mock lives, whatever scheme it is bound to (the testkit's RecordingComponent included); names, never classes. */
    private static final List<String> MOCK_PACKAGES = List.of("dev.rail8.components.mock", "dev.rail8.testkit");

    /** The tenant whose journal key seals the node's bodies until tenants are configured. */
    private static final String TENANT = "default";

    /**
     * The connections of the Valkey client of the cache of custom code, and the commands it queues when all are busy: every get
     * is a round trip, and a full queue fails the call at once, so the node loads on its own.
     */
    private static final int CACHE_CONNECTIONS = 16;
    private static final int CACHE_QUEUED = 256;
    /** The node's monotonic clock, in nanoseconds: its lease's fence, and the bound of each call of its holdings of exclusive inputs. */
    private static final java.util.function.LongSupplier NANOS = System::nanoTime;

    /** The exit status of a superseded node (fail-stop): a peer released its lease, or a newer incarnation joined. */
    public static final int SUPERSEDED = 3;

    /** The single-copy notice: a body lies in its node's journal only. */
    static final String ONE_COPY = "one journal copy: this node's at-least-once items wait for it while it is down (D-101 (5))";

    /** The notice of a node that found no other member live at its start. */
    static final String ALONE = "no other live member at this node's start: no other node takes its at-least-once items over while it is down (D-101)";

    private final Deployments deployments;
    /** The node's HTTP port, shared by the in endpoints of every adapter with an HTTP prefix. */
    private final SharedHttpPort http;
    /** The node's lease, renewed on its membership's own connection. */
    private final NodeLease lease;
    private final PgMembership membership;
    /** The CPU sampler, when {@code RAIL8_CPU_SAMPLING} sets a period. */
    private final Optional<CpuSampler> sampler;
    private final AdminServer admin;
    private final int adminPort;
    private final Retention retention;
    private final SegmentSweeper sweeper;
    private final Journal journal;
    private final PgMessageStore messages;
    /** The intake pool: the at-least-once saves and the journal's segment rows. */
    private final Pool intake;
    /** The work pool: every other statement of the node. */
    private final Pool pool;
    /** The access pool: the admin API's users, sessions and login limits, and the audit rows written at its door. */
    private final Pool access;
    /** The counts' pool: the counts by status of the list of messages, so a count never takes a connection from the work pool. */
    private final Pool counts;
    /** Closes the Valkey client of the cache of custom code; nothing when it is held in memory. */
    private final Runnable closeValkey;
    private final Runnable closeSignals;
    /** Closes the work queue's completion batch: what was handed over is answered through the open pool. */
    private final Runnable closeWork;
    /** Tells the node's workers it closes past their drain: a settle that fails is given up, not sent again. */
    private final Runnable endResends;
    /**
     * Stops the feed of message history, then closes its target and its pool, then the working copies and their pool; each nothing
     * when it is not configured.
     */
    private final Runnable closeFeed;
    /** The {@code lifecycle} input of {@code /ready}: set once the start finished, cleared as the close's first act. */
    private final AtomicBoolean ready;
    /** The peer link: this node's reads of other nodes' journals and its listener for theirs. */
    private final PeerReads peerReads;
    private final PeerServer peerServer;
    /** The node's timer: closed last, once every wait on one of its deadlines ended. */
    private final VertxTimer timer;

    private Node(Deployments deployments, SharedHttpPort http, NodeLease lease, PgMembership membership, Optional<CpuSampler> sampler, AdminServer admin,
                 int adminPort, Retention retention, SegmentSweeper sweeper, Journal journal, PgMessageStore messages, Pool intake, Pool pool,
                 Pool access, Pool counts, Runnable closeValkey, Runnable closeSignals, Runnable closeWork, Runnable endResends, Runnable closeFeed, AtomicBoolean ready,
                 PeerReads peerReads, PeerServer peerServer, VertxTimer timer) {
        this.deployments = deployments;
        this.http = http;
        this.lease = lease;
        this.membership = membership;
        this.sampler = sampler;
        this.admin = admin;
        this.adminPort = adminPort;
        this.retention = retention;
        this.sweeper = sweeper;
        this.journal = journal;
        this.messages = messages;
        this.intake = intake;
        this.pool = pool;
        this.access = access;
        this.counts = counts;
        this.closeValkey = closeValkey;
        this.closeSignals = closeSignals;
        this.closeWork = closeWork;
        this.endResends = endResends;
        this.closeFeed = closeFeed;
        this.ready = ready;
        this.peerReads = peerReads;
        this.peerServer = peerServer;
        this.timer = timer;
    }

    /** {@link #start(NodeConfig, Vertx, Function, List, List, Map, Supplier)} with no modules to list and no admin services of modules. */
    public static Node start(NodeConfig config, Vertx vertx, Function<ComponentContext, List<Component>> components, List<StepFactory> steps,
                             List<Expressions> languages) throws IOException {
        return start(config, vertx, components, steps, languages, Map.of(), List::of);
    }



    /**
     * Starts a node on {@code vertx}; see the class comment for the order.
     *
     * @param components builds the node's components, once, from the node's own context
     * @param services   the admin services of the node's modules, by module name, served under {@code /admin/modules/<name>/}
     * @param listed     the node's modules and plugins, as {@code GET /admin/modules} lists them; asked once, after
     *                   {@code components} has built them
     * @throws IllegalStateException two components for one scheme, a component whose HTTP prefix is refused
     *                               ({@link SharedHttpPort#prefixes}), a deployed environment and a mock binding among the components,
     *                               or a Postgres the durability profile
     *                               refuses ({@link PgDurability}): under both profiles a session that does not commit with
     *                               {@code synchronous_commit=on} and a server in recovery; under {@code ha} also an empty
     *                               {@code synchronous_standby_names}, a role without the privileges of {@code pg_read_all_stats},
     *                               and no sync or quorum standby streaming
     * @throws IllegalArgumentException no journal master key, or one that is no base64 of 256 bits
     * @throws IOException the restore's data directory cannot be written, a
     *                     {@code journal_keys} row cannot be unwrapped (named by its key id), or the journal cannot be opened
     */
    public static Node start(NodeConfig config, Vertx vertx, Function<ComponentContext, List<Component>> components, List<StepFactory> steps,
                             List<Expressions> languages, Map<String, List<AdminService>> services, Supplier<List<Plugins.Listed>> listed)
            throws IOException {
        List<StepFactory> stepFactories = List.copyOf(steps);
        List<Expressions> expressions = List.copyOf(languages);
        Hasher hasher = Hasher.sha256();
        VertxTimer timer = new VertxTimer(vertx);
        IdGenerator ids = () -> UUID.randomUUID().toString();
        Clock clock = Clock.systemUTC();
        NodeConfig.Blobs tiers = config.blobs();
        NodeConfig.Pg pg = config.pg();
        // the copies' cache apart from the journal, the deploys' git cache and a file:// base, before anything opens
        Optional<java.nio.file.Path> copiesDir = config.copies().map(c -> CopiesPlace.check(c.dir(), config.journal().dir(), config.dataDir(), config.git()));
        // building a pool connects nowhere (connections open on the first query), so the refusals below still come before
        // anything touches Postgres; from here on every failed start closes both again. One source of the options, each
        // session named by its role: the two pools, the membership and the LISTEN connection connect alike.
        // An intake share at or above the total never gets here, because the NodeConfig constructor refuses it. Each pool bounds
        // the wait for a connection, the callers waiting and a connection's silence (pool below)
        // the intake's share: one commit connection per group in flight (opened by the intake), this pool the rest
        Pool intakePool = pool(vertx, pg, connectOptions(pg, "intake", config.nodeId()), pg.intakePoolSize() - config.intakeGroup().concurrency());
        Pool pool = pool(vertx, pg, connectOptions(pg, "work", config.nodeId()), pg.workPoolSize());
        // the admin API's door reads here, so a deploy or an undeploy is let in while the work queue holds the work pool
        Pool accessPool = pool(vertx, pg, connectOptions(pg, "access", config.nodeId()), ACCESS_POOL_SIZE);
        Pool countsPool = pool(vertx, pg, connectOptions(pg, "counts", config.nodeId()), COUNTS_POOL_SIZE);
        PgMessageStore messages = null;
        Journal journal = null;   // once open: closed after the deployments, before the store and the pools its rows go through
        Runnable closeValkey = () -> {};   // the Valkey client once built: closed last
        Runnable closeSignals = () -> {};   // the secret store's ticks, then with them the work events, once built: closed after the deployments, before the stores and the pools
        Runnable closeWork = () -> {};   // the work queue's completion batch once built: closed after the deployments, before the signals
        Runnable endResends = () -> {};   // the workers' resends once they exist: ended right after the deployments' drain
        Deployments deployments = null;   // once built: closed first, its flows stopping while the pool is open
        // binds nothing until it listens: closed after the deployments, whose consumers' mounts drain within the stop deadline
        SharedHttpPort http = new SharedHttpPort(vertx, timer, config.http().host(), config.http().port(), config.stopDeadline());
        NodeLease lease = null;   // once joined: closed after the deployments, its connection with it
        PgMembership membership = null;
        PeerServer peerServer = null;   // once listening: closed with the reads, after the work events, before the journal it serves
        PeerReads peerReads = null;
        Optional<CpuSampler> sampler = Optional.empty();   // once started: closed after the deployments
        try {
            LateBlobStore late = new LateBlobStore(tiers.treeLimit());   // the node's store once the journal it writes to is open
            List<Component> built = List.copyOf(components.apply(new ComponentContext(vertx, late, ids, timer, clock, http)));
            Map<String, Component> byScheme = byScheme(built);
            Map<String, String> prefixes = SharedHttpPort.prefixes(built);
            if (config.deployed()) {
                refuseMocks(config.env(), built);
            }

            // the secret store's key and the master key before any Postgres statement: a node without either migrates nothing
            StoreKey storeKey = config.secrets().key().orElseThrow(() -> new IllegalStateException(StoreKey.VARIABLE
                    + " is not set: a node starts only with the secret store's key, given as " + StoreKey.VARIABLE + "_FILE (preferred) or "
                    + StoreKey.VARIABLE + ", the base64 of 256 random bits as openssl rand -base64 32 writes it"));
            SecretKey master = config.journalKey().load(config.journal().dir(), JournalFiles.real());
            if (storeKey.equalsKey(master.getEncoded())) {
                throw new IllegalStateException(StoreKey.VARIABLE + " equals the journal's key: give the secret store a key of its own, "
                        + "as openssl rand -base64 32 writes it");
            }
            // the durability profile before the migration: a refused node leaves its database untouched
            List<String> durability = PgDurability.check(intakePool, pg.durability());   // on the sessions that commit the saves
            Migrations.migrate(jdbcUrl(pg), pg.user(), pg.password());
            JournalKeys keys = JournalKeys.load(pool, master);
            Journal opened = Journal.open(config.journal(), clock, timer, keys, JournalFiles.real(), new PgSegmentRows(intakePool), UUID::randomUUID);
            journal = opened;   // its segment rows on the intake pool: a save's persist waits for them, never for the work pool
            // the peer link: listening before the join, which writes where (its actual port); its HELLO names the joined epoch
            List<SecretKey> masters = List.of(master);
            java.util.concurrent.atomic.AtomicLong epoch = new java.util.concurrent.atomic.AtomicLong();   // the join's, once it answered
            // a repl link's epoch is bounded by the renew's epochs once the membership exists; before, no owner has a bound
            var epochs = new java.util.concurrent.atomic.AtomicReference<java.util.function.ToLongFunction<String>>(owner -> 0);
            peerServer = PeerServer.listen(vertx, config.peer(), () -> new PeerIdentity(config.nodeId(), epoch.get(), opened.id(), masters), opened, timer,
                    owner -> epochs.get().applyAsLong(owner)).await();
            // the node lease: after the journal's LOCK (one process per journal joins), before any flow is built (each is fenced)
            membership = PgMembership.connecting(vertx, connectOptions(pg, "membership", config.nodeId()), config.peer().address(peerServer.port()),
                    timer, config.nodeLease().dividedBy(2));   // its own connection, never a pool's; a call waits at most half a lease
            epochs.set(membership::epochOf);
            lease = new NodeLease(config.nodeId(), membership, config.nodeLease(), config.nodeLeaseRenew(), NANOS, timer, Node::halt);
            lease.start().await();
            epoch.set(membership.epoch());
            // the secret store's join, under its row lock: this node's key ids, every row's key checked, and the import of the
            // node's variables into a store never written; its values held in memory before any flow is built
            SecretStore store = SecretStore.postgres(pool, storeKey, config.nodeId(), clock, timer);
            closeSignals = store::close;
            store.start(epoch.get(), config.secrets().imports()).await();
            NodeConfig withStore = config.withSecrets(config.secrets().withStore(store));
            // the configuration of the environment, read whole and this node's row written before any package is restored and
            // any work taken; a store that cannot be read refuses the start
            ConfigObjects configStore = ConfigObjects.postgres(pool, store,
                    scheme -> Optional.ofNullable(byScheme.get(scheme)).map(c -> new ConfigObjects.Adapter(c.forms(), Set.of())), clock, new SecureRandom());
            StoredEnvironment environment = StoredEnvironment.of(config.env(), configStore, config.nodeId(), epoch::get, clock, timer);
            environment.start();
            closeSignals = () -> {
                try {
                    environment.close();
                } finally {
                    store.close();
                }
            };
            // a body in another live node's journal is read through its link, at the address the last renew answered (S7)
            PgMembership members = membership;
            PeerReads reads = new PeerReads(vertx, config.peer(), new PeerIdentity(config.nodeId(), epoch.get(), opened.id(), masters), opened, timer,
                    members::peerAddress);
            peerReads = reads;
            TieredBlobStore blobs = new TieredBlobStore(new TieredBlobStore.Config(tiers.treeLimit(), tiers.memoryTier(), tiers.memoryBudget(),
                    tiers.durableMax()), hasher, opened, keys.keyOf(TENANT), pool, reads);
            late.bind(blobs);   // before any flow is built: every body a component writes is this store's
            List<String> notices = notices(config, durability, membership.others(config.nodeId()).await());
            Runtime runtime = new Runtime(clock, timer, ids, blobs, hasher, byScheme);
            messages = new PgMessageStore(pool, timer, BatchingWriter.Options.defaults());
            PgDlq dlq = new PgDlq(pool);
            // claims what this journal holds, its claims indexed; unkeyed completions in batches; admits new messages only for a flow
            // the pool runs at-least-once, retires, or this node runs with no record yet
            AtomicReference<Deployments> admitting = new AtomicReference<>();
            PgWorkQueue work = new PgWorkQueue(pool, opened.node(), blobs, timer, () -> {
                Deployments d = admitting.get();
                return d == null ? Set.of() : d.unrecorded();
            });
            closeWork = () -> work.close().await();
            Caches caches;   // the cache of custom code
            if (config.cache().valkey().isPresent()) {
                Redis cached = Redis.createClient(vertx, new RedisOptions().setConnectionString(config.cache().valkey().get().toString())
                        .setMaxPoolSize(CACHE_CONNECTIONS).setMaxPoolWaiting(CACHE_QUEUED));   // it connects on its first command
                closeValkey = () -> cached.close().await();
                caches = new ValkeyCache(cached, master, config.nodeId(), clock, timer, ids);   // sealed under the master key the pool shares
            } else {
                LOG.log(System.Logger.Level.WARNING, "RAIL8_VALKEY_URI is not set: this node holds the cache of custom code in its own memory, "
                        + "and each node loads what its steps cache on its own: give a pool of nodes one Valkey");
                caches = new InMemoryCache(clock, InMemoryCache.MAX_ENTRIES, InMemoryCache.MAX_BYTES);
            }
            // an at-least-once ingress saves its body, its record and its item in one transaction
            // the node's started workers: its intake hands each saved item off to the flow's worker, leased to this node
            Workers workers = new Workers();
            endResends = workers::closing;
            // the work events between the nodes: listening on a connection of their own before any worker starts
            // the secret store's and the configuration's notices too: each looks on each of its own, and after each LISTEN acknowledged
            PgWorkSignals signals = new PgWorkSignals(vertx, connectOptions(pg, "listen", config.nodeId()), pool, opened.node(), workers, timer, store::notice,
                    environment::notice, pg.idleTimeout());
            closeSignals = () -> {
                try {
                    signals.close().await();
                } finally {
                    try {
                        environment.close();
                    } finally {
                        store.close();
                    }
                }
            };
            // the looks of the first LISTEN ended before the restore: its read does not find the work pool's queue full of them
            signals.start().await();
            // the wake and the announce after a commit are fire-and-forget on the work pool
            // grouped saves on connections of the intake's own, at most one per group in flight, each closed after the pools' silence;
            // their status lookups on the intake pool
            PgIntake intake = new PgIntake(intakePool, PgIntake.connecting(vertx, connectOptions(pg, "intake", config.nodeId()), timer, pg.poolWait(),
                    pg.idleTimeout()),
                    blobs, messages, work, workers, timer, config.intakeGroup(), signals, pg.poolWait());
            Runnable beforeIntake = closeSignals;
            closeSignals = () -> {   // the intake's commit connections, after the flows and ingress that save
                try {
                    intake.close();
                } finally {
                    beforeIntake.run();
                }
            };
            Deployments restored = new Deployments(withStore, runtime, byScheme, clock, timer, stepFactories, expressions, messages, dlq, work,
                    Meter.system(), PgDeploymentStore.connecting(pool, vertx, connectOptions(pg, "deploy", config.nodeId()), store, timer, config.stopDeadline()),
                    intake, new PgInputs(pool),
                    new Targets(config.targets().defaults(), config.targets().overrides(), timer), lease, workers, signals, caches,
                    epoch.get(), environment, NANOS);   // the node's one Targets and fence; its rows of what it runs are written as the joined epoch
            deployments = restored;
            admitting.set(restored);
            StepCpu cpu = new StepCpu(StepCpu.Limits.DEFAULT);
            // before the restore: the restored flows' steps are sampled from their first message on
            sampler = config.cpuSampling().map(period -> CpuSampler.start(period, cpu, clock, timer, CpuSampler.READ_EVERY));
            AtomicBoolean ready = new AtomicBoolean();   // /ready's lifecycle: DOWN until the start finished (a failed start never sets it)
            // before the restore, whose consumers mount on it; a path no mount takes is 503 until the start finished
            http.listen(prefixes, path -> !ready.get() || restored.serves(path)).await();
            restored.restore();   // before the admin port opens: what the pool recorded runs before a deploy can be taken
            restored.startFollowing();   // every node runs what the pool's records name, a deploy on another node included
            restored.credentials().ifPresent(CredentialsCheck::start);   // its first check now, on a virtual thread of its own
            Retention retention = new Retention(pool, clock, timer, config.retention());
            PgAccess access = new PgAccess(accessPool, clock, new Argon2id(new SecureRandom()), new HashPlaces(), new SecureRandom(), config.admin().token());
            if (access.emergencyKey()) {
                LOG.log(System.Logger.Level.WARNING, "RAIL8_ADMIN_TOKEN is the emergency key: it acts on users only, and every use is in the audit. "
                        + "Unset it and restart the node once an administrator can log in.");
            }
            // /ready's inputs are in-memory reads: the fence, the journal's and the deployments' health — both synchronous
            AdminServer.Readiness readiness = new AdminServer.Readiness(ready::get, lease,
                    () -> opened.health().status() == Health.Status.UP, () -> restored.health().status() != Health.Status.DOWN);
            AdminServer admin = new AdminServer(config.admin(), messages, dlq, blobs,
                    new AdminServer.HealthProbe(Map.of("postgres", () -> pool.query("select 1").execute().map(Health.up()),
                            "deployments", () -> Future.succeededFuture(restored.health()),
                            "secrets", () -> Future.succeededFuture(store.health()),
                            "config", () -> Future.succeededFuture(environment.health()),
                            "journal", () -> Future.succeededFuture(opened.health())), messages::failed, notices, readiness,
                            () -> restored.credentials().flatMap(CredentialsCheck::last)),
                    Optional.of(restored), work, new PgFailedMessages(pool, work), sampler.map(s -> new AdminServer.Sampling(s.period(), s.since(), cpu, s::failed)),
                    new PgMessageList(pool, countsPool), workers, signals, new AdminServer.Modules(listed.get(), services, clock), access);
            admin.configuration(new AdminServer.Configuration(configStore, environment::notice, Optional.of(store)));
            int port = admin.start(vertx).await();
            retention.start();   // its first run on a virtual thread of its own: the start does not wait for it
            // the segments no row pins go; its first pass an interval later, on a virtual thread of its own
            SegmentSweeper sweeper = new SegmentSweeper(opened, new PgSegmentRows(pool), intake::openSaves, config.journalSweep(), clock, timer);
            sweeper.start();
            // the copy of message history to ClickHouse, when configured: on its own pool and its own threads, so no message waits on it
            Runnable feedClose = config.feed().map(f -> startFeed(vertx, pg, config.nodeId(), f, clock, timer, admin)).orElse(() -> { });
            // the developers' working copies, when configured: on their own pool and their own threads, apart from every message
            Runnable copiesClose = config.copies().map(c -> startCopies(vertx, pg, config.nodeId(), c, copiesDir.orElseThrow(), config.git().orElseThrow(),
                    clock, timer, store, admin)).orElse(() -> { });
            Runnable closeFeed = () -> {
                try {
                    feedClose.run();
                } finally {
                    copiesClose.run();
                }
            };
            Node node = new Node(restored, http, lease, membership, sampler, admin, port, retention, sweeper, opened, messages, intakePool, pool,
                    accessPool, countsPool, closeValkey, closeSignals, closeWork, endResends, closeFeed, ready, peerReads, peerServer, timer);
            ready.set(true);   // the start's last act: from here /ready may answer UP
            return node;
        } catch (Throwable failure) {
            // refused, the records unreadable, or nothing listens (a port in use, an address not bound; a checked failure arrives
            // sneakily): close what was opened for it — the deployments first, so the restored flows stop while the pool is open —
            // and throw the start's failure, a failed stop added to it
            try {
                if (deployments != null) deployments.close();
            } catch (Throwable unstopped) {
                failure.addSuppressed(unstopped);
            } finally {
                endResends.run();   // after the drain, before the stores and the timer a settle sent again needs
                try {
                    try {
                        http.close().await();   // after the flows that mounted on it
                    } finally {
                        closeLease(lease, membership);
                    }
                } finally {
                    try {
                        sampler.ifPresent(CpuSampler::close);
                    } finally {
                        try {
                            closeWork.run();   // after the flows that complete, before the pool it deletes through
                        } finally {
                            try {
                                closeSignals.run();   // before the pool it sends on
                            } finally {
                                try {
                                    closePeers(peerReads, peerServer);   // before the journal it serves
                                } finally {
                                    try {
                                        closeStores(journal, messages, intakePool, pool, accessPool, countsPool, closeValkey, timer);
                                    } catch (Throwable unclosed) {   // a pool whose close did not end among them
                                        failure.addSuppressed(unclosed);
                                    }
                                }
                            }
                        }
                    }
                }
            }
            throw failure;
        }
    }

    /**
     * The longest the stop waits for one of the node's pools to close. A pool's close ends once the server has closed its side of
     * every socket of the pool; one that has not by then fails the stop with what did not close, and the next pools still close.
     */
    static final Duration POOL_CLOSE = Duration.ofSeconds(10);

    /**
     * The connections of the access pool: the admin API's door reads a session, the key or the bridge marker on each request,
     * and the login and the users' changes run short transactions; no connection is held while a password is hashed.
     */
    static final int ACCESS_POOL_SIZE = 2;

    /**
     * The connections of the counts' pool: the counts by status of the list of messages, each one statement in a transaction of
     * its own; a third count waits for a connection as a statement waits on any of the node's pools.
     */
    static final int COUNTS_POOL_SIZE = 2;

    /** The connections of the feed's pool: one stream's round holds one, its lease renewal and {@code /health}'s status the others. */
    static final int FEED_POOL_SIZE = 3;

    /**
     * Starts the feed of {@code config} on a pool of its own of {@link #FEED_POOL_SIZE} connections and one more connection for the
     * builds of its indexes, hands it to {@code admin}, and returns what stops it: the feed first (its rounds end and its leases are
     * given back), then its HTTP client, then its pools.
     */
    private static Runnable startFeed(Vertx vertx, NodeConfig.Pg pg, String nodeId, FeedConfig config, Clock clock, Timer timer, AdminServer admin) {
        Pool feedPool = pool(vertx, pg, connectOptions(pg, "feed", nodeId), FEED_POOL_SIZE);
        Pool buildPool = buildPool(vertx, pg, connectOptions(pg, "feed-index", nodeId));
        HttpFeedTarget target = new HttpFeedTarget(vertx, config, 1);
        Feed feed = new Feed(feedPool, buildPool, target, clock, timer, nodeId, List.of(Feed.HISTORY), config.options());
        feed.start();
        admin.feed(feed);
        return () -> {
            try {
                feed.stop().await();
            } finally {
                try {
                    target.close();
                } finally {
                    try {
                        close(feedPool, "the feed pool", timer);
                    } finally {
                        close(buildPool, "the feed's index pool", timer);
                    }
                }
            }
        };
    }

    /**
     * Starts the working copies of {@code settings} on a pool of their own ({@link PgCopies#bounds}, {@link PgCopies#session}),
     * with their cache in {@code dir}, reading the pool's git credentials from {@code store} for each fetch; hands them to
     * {@code admin}, and returns what stops them: their computing threads, then their pool.
     */
    private static Runnable startCopies(Vertx vertx, NodeConfig.Pg pg, String nodeId, NodeConfig.WorkingCopies settings, java.nio.file.Path dir,
                                        GitSettings git, Clock clock, Timer timer, SecretStore store, AdminServer admin) {
        NetClientOptions silence = new NetClientOptions().setIdleTimeout(Math.toIntExact(pg.idleTimeout().toMillis()))
                .setIdleTimeoutUnit(TimeUnit.MILLISECONDS);
        Pool copiesPool = PgBuilder.pool().connectingTo(PgCopies.session(connectOptions(pg, "copies", nodeId))).with(PgCopies.bounds(pg.poolWait()))
                .with(silence).using(vertx).build();
        PgCopies copies = PgCopies.of(copiesPool, git, dir, settings.cacheMaxBytes(), CopiesLimits.defaults(settings.maxBytes()), clock, timer,
                () -> store.platform(SecretStore.GIT));
        admin.copies(copies);
        return () -> {
            try {
                copies.close();
            } finally {
                close(copiesPool, "the copies' pool", timer);
            }
        };
    }

    /**
     * The feed's pool for the builds of its indexes: one connection, opened with {@code connect} and {@code pg}'s bounds on waiting,
     * and no idle timeout, since a concurrent build sends and reads nothing while it waits for every open transaction, minutes
     * if one runs that long. TCP keepalive is on, at the operating system's timing, so a link that died under a waiting build
     * fails at last instead of holding the round for good.
     */
    static Pool buildPool(Vertx vertx, NodeConfig.Pg pg, PgConnectOptions connect) {
        PoolOptions bounds = new PoolOptions().setMaxSize(1).setConnectionTimeout(Math.toIntExact(pg.poolWait().toMillis()))
                .setConnectionTimeoutUnit(TimeUnit.MILLISECONDS).setMaxWaitQueueSize(pg.poolQueue());
        return PgBuilder.pool().connectingTo(connect).with(bounds).with(new NetClientOptions().setTcpKeepAlive(true)).using(vertx).build();
    }

    /** The longest SQL text a connection caches prepared (characters): above the client's 2048, so the intake's KEEP (2514) is cached too. */
    static final int STATEMENT_CACHE_SQL_LIMIT = 8192;

    /**
     * The node's Postgres connect options: the server and credentials of {@code pg}, and the prepared-statement cache on
     * for every SQL text up to {@value #STATEMENT_CACHE_SQL_LIMIT} characters, so a connection parses a
     * statement once; pipelining stays at the client's default (a turn's statements are sent together). Every session runs
     * with {@code jit} off, a startup parameter: the node's statements touch a bounded number of rows, yet
     * an estimate that grows with a table's size crossed jit_above_cost and every claim compiled its plan. Every session also
     * commits with {@code synchronous_commit=on} and runs with {@code statement_timeout=0}, startup parameters above a database's or
     * a role's own setting under both durability profiles: a commit waits for its WAL flush and, when
     * the server names synchronous standbys, for them, and no timeout cancels that wait (the node's save timeout bounds the
     * caller's answer instead). The link is secured as
     * {@code pg}'s {@link NodeConfig.Pg#sslMode() sslMode} says: a verifying mode trusts the PEM CA of
     * {@link NodeConfig.Pg#sslRootCert() sslRootCert} only, and {@code verify-full} checks the server's name against the host dialled.
     */
    public static PgConnectOptions connectOptions(NodeConfig.Pg pg) {
        PgConnectOptions options = new PgConnectOptions().setHost(pg.host()).setPort(pg.port()).setDatabase(pg.database()).setUser(pg.user())
                .setPassword(pg.password()).setCachePreparedStatements(true).setPreparedStatementCacheSqlLimit(STATEMENT_CACHE_SQL_LIMIT)
                .addProperty("jit", "off").addProperty("synchronous_commit", "on").addProperty("statement_timeout", "0").setSslMode(io.vertx.pgclient.SslMode.of(pg.sslMode().toString()));
        if (pg.sslMode() != NodeConfig.Pg.SslMode.DISABLE) {
            // the client refuses verify-full without an algorithm; an empty one checks no name (verify-ca)
            options.setSslOptions(new ClientSSLOptions().setTrustOptions(new PemTrustOptions().addCertPath(pg.sslRootCert().orElseThrow().toString()))
                    .setHostnameVerificationAlgorithm(pg.sslMode() == NodeConfig.Pg.SslMode.VERIFY_FULL ? "HTTPS" : ""));
        }
        return options;
    }

    /**
     * A pool of the node: at most {@code size} connections opened with {@code connect}, and {@code pg}'s bounds. A caller waits at
     * most {@link NodeConfig.Pg#poolWait() poolWait} for a connection (in whole milliseconds), at most
     * {@link NodeConfig.Pg#poolQueue() poolQueue} callers wait, and the pool refuses the rest at once: never the client's unbounded
     * queue and 30 s wait. A connection that reads and writes no byte for {@link NodeConfig.Pg#idleTimeout() idleTimeout} is
     * closed by the client: a statement in flight on it fails, and the pool opens a fresh connection for its next caller. Building
     * the pool connects nowhere; connections open on the first query.
     *
     * @param vertx the node's Vert.x
     * @param pg the node's Postgres settings
     * @param connect the server, the credentials and the session's pins
     * @param size the most connections the pool holds
     * @return the pool
     */
    static Pool pool(Vertx vertx, NodeConfig.Pg pg, PgConnectOptions connect, int size) {
        PoolOptions bounds = new PoolOptions().setMaxSize(size).setConnectionTimeout(Math.toIntExact(pg.poolWait().toMillis()))
                .setConnectionTimeoutUnit(TimeUnit.MILLISECONDS).setMaxWaitQueueSize(pg.poolQueue());
        NetClientOptions silence = new NetClientOptions().setIdleTimeout(Math.toIntExact(pg.idleTimeout().toMillis()))
                .setIdleTimeoutUnit(TimeUnit.MILLISECONDS);
        return PgBuilder.pool().connectingTo(connect).with(bounds).with(silence).using(vertx).build();
    }

    /**
     * {@link #connectOptions(NodeConfig.Pg)} — the one source of the server, the credentials, the session pins and TLS — with the
     * session named {@code rail8-<role>@<nodeId>} ({@code application_name}), so {@code pg_stat_activity} shows
     * which pool or connection of which node a session is: {@code intake}, {@code work}, {@code access}, {@code counts}, {@code membership},
     * {@code listen}, {@code deploy}, {@code feed} or {@code feed-index}.
     */
    public static PgConnectOptions connectOptions(NodeConfig.Pg pg, String role, String nodeId) {
        return connectOptions(pg).addProperty("application_name", "rail8-" + role + "@" + nodeId);
    }

    /**
     * The JDBC URL Flyway migrates over, secured as {@link #connectOptions} is: {@code sslmode} always, {@code sslrootcert}
     * when a CA is given (URL-encoded: the driver decodes its parameters).
     */
    static String jdbcUrl(NodeConfig.Pg pg) {
        String url = "jdbc:postgresql://" + pg.host() + ":" + pg.port() + "/" + pg.database() + "?sslmode=" + pg.sslMode();
        return pg.sslRootCert().map(ca -> url + "&sslrootcert=" + URLEncoder.encode(ca.toString(), StandardCharsets.UTF_8)).orElse(url);
    }

    /** The port the admin server bound: the actual one when {@code RAIL8_ADMIN_PORT} is 0. */
    public int adminPort() { return adminPort; }

    /** The node's HTTP port as bound: the actual one when {@code RAIL8_HTTP_PORT} is 0. */
    public int httpPort() { return http.port(); }

    /** The node's message store over Postgres. */
    public MessageStore messages() { return messages; }

    /**
     * What the admin health names beside its checks: a generated master key, which lies beside the data it protects; the
     * {@code durability} notices of the start's Postgres check; one journal copy; and, with no
     * {@code others} live at the start, that no other node takes this one's items over. All but the first are logged here, once.
     */
    private static List<String> notices(NodeConfig config, List<String> durability, int others) {
        List<String> notices = new ArrayList<>();
        if (config.journalKey().generates()) {
            notices.add("the journal's master key is generated (RAIL8_JOURNAL_KEY_GENERATE=true) and lies beside the data it protects: "
                    + "for a single dev node only; give every other node RAIL8_JOURNAL_KEY_FILE (D-106)");
        }
        for (String notice : durability) {
            notices.add(notice);
            LOG.log(System.Logger.Level.WARNING, notice);
        }
        notices.add(ONE_COPY);
        LOG.log(System.Logger.Level.WARNING, ONE_COPY);
        if (others == 0) {
            notices.add(ALONE);
            LOG.log(System.Logger.Level.WARNING, ALONE);
        }
        return notices;
    }

    /** Fail-stop: the process exits with {@link #SUPERSEDED}, off the calling thread (a renew answers on an event loop, which the shutdown hook needs). */
    private static void halt() {
        Thread.ofVirtual().name("rail8-superseded").start(() -> System.exit(SUPERSEDED));
    }

    /** Stops renewing the node lease (none yet: nothing) and closes its connection (none: nothing), the connection even when the stop threw. */
    private static void closeLease(NodeLease lease, PgMembership membership) {
        try {
            if (lease != null) lease.close();
        } finally {
            if (membership != null) membership.close().await();
        }
    }

    /** Closes the peer link's reads (none yet: nothing), then its listener (none: nothing), the listener even when the reads' close threw. */
    private static void closePeers(PeerReads reads, PeerServer server) {
        try {
            if (reads != null) reads.close().await();
        } finally {
            if (server != null) server.close().await();
        }
    }

    /** The node's body journal, which the blob store writes through. */
    public Journal journal() { return journal; }

    /**
     * Marks the node not ready ({@code /ready} 503 from here), then closes the deployments (every flow stopped, its lease released, deploys refused), then tells the workers it closes
     * (a settle that fails from then on is given up, not sent again, and a try armed to be sent again is dropped), then the HTTP port, then stops the node lease and closes its connection, then the CPU sampler (if one runs), then stops the admin server, then the feed (when one is configured: its rounds, its HTTP client, its pool), then closes the
     * retention job (waits for its batch in flight), then the segment sweeper (waits for its pass in flight), then the work queue's
     * completion batch (waits until every completion handed over is answered), then the work events
     * (their listening connection; nothing sent from then on), then the peer link (its reads, then its listener), then closes the
     * journal, then flushes and closes the message store, then closes
     * the intake pool, then the work pool, then the access pool, then the counts' pool, then the Valkey client, and last the node's
     * timer, so every deadline a step above armed still fires — each step even when the one before failed.
     */
    @Override
    public void close() {
        ready.set(false);   // first: /ready is 503 while the listeners still drain, the admin port still answering
        try {
            closeInOrder();
        } finally {
            timer.close();   // last: every stop deadline armed while closing has fired or been cancelled by now
        }
    }

    /** Closes everything but the timer, in order; each part's own wait may lean on a deadline of the timer. */
    private void closeInOrder() {
        try {
            deployments.close();
        } finally {
            endResends.run();   // after the drain, before the stores and the timer a settle sent again needs
            try {
                try {
                    http.close().await();   // after the flows that mounted on it
                } finally {
                    closeLease(lease, membership);   // after the deployments: no flow is left to fence
                }
            } finally {
                try {
                    sampler.ifPresent(CpuSampler::close);   // after the deployments; it feeds nothing more, their last one to two read cycles unread
                } finally {
                    try {
                        admin.stop().await();
                    } finally {
                        try {
                            closeFeed.run();
                        } finally {
                            try {
                                retention.close().await();
                            } finally {
                                try {
                                    sweeper.close();   // waits for a pass in flight: before the journal and the pool it uses
                                } finally {
                                    try {
                                        closeWork.run();   // after the flows that complete, before the pool it deletes through
                                    } finally {
                                        try {
                                            closeSignals.run();   // after the flows that announce, before the pool it sends on
                                        } finally {
                                            try {
                                                closePeers(peerReads, peerServer);   // after the flows that read, before the journal it serves
                                            } finally {
                                                closeStores(journal, messages, intake, pool, access, counts, closeValkey, timer);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Closes the journal (none yet: nothing to close; a failed close is thrown unchecked once the rest is closed, unless a later
     * close throws too: that one is thrown, as between the others), then
     * flushes and closes the store (none yet: nothing to flush), then closes the intake pool, then the work pool, then the access
     * pool, then the counts' pool, each waiting at most {@link #POOL_CLOSE} on {@code timer}, then the Valkey client (none:
     * nothing) — each even when the one before failed.
     */
    private static void closeStores(Journal journal, PgMessageStore messages, Pool intake, Pool pool, Pool access, Pool counts, Runnable closeValkey, Timer timer) {
        try {
            if (journal != null) journal.close();
        } catch (IOException e) {
            throw new UncheckedIOException("the journal did not close", e);
        } finally {
            closeStores(messages, intake, pool, access, counts, closeValkey, timer);
        }
    }

    private static void closeStores(PgMessageStore messages, Pool intake, Pool pool, Pool access, Pool counts, Runnable closeValkey, Timer timer) {
        try {
            if (messages != null) messages.close();
        } finally {
            try {
                close(intake, "the intake pool", timer);
            } finally {
                closePools(pool, access, counts, closeValkey, timer);
            }
        }
    }

    /**
     * Closes the work pool, then the access pool, then the counts' pool, each waiting at most {@link #POOL_CLOSE} on {@code timer},
     * then the Valkey client — each even when the one before failed; a failure is thrown once the rest is closed.
     */
    static void closePools(Pool pool, Pool access, Pool counts, Runnable closeValkey, Timer timer) {
        try {
            close(pool, "the work pool", timer);
        } finally {
            try {
                close(access, "the access pool", timer);
            } finally {
                try {
                    close(counts, "the counts' pool", timer);
                } finally {
                    closeValkey.run();
                }
            }
        }
    }

    /** Closes {@code pool}, named {@code name}, waiting at most {@link #POOL_CLOSE} on {@code timer}; a close that has not ended by then is thrown. */
    private static void close(Pool pool, String name, Timer timer) {
        Deadlines.within(timer, POOL_CLOSE, pool.close(), "closing " + name, () -> { }).await();
    }

    private static void refuseMocks(String env, List<Component> components) {
        for (Component c : components) {
            String home = c.getClass().getPackageName();
            if ("mock".equals(c.scheme()) || MOCK_PACKAGES.stream().anyMatch(p -> home.equals(p) || home.startsWith(p + "."))) {
                throw new IllegalStateException("the deployed environment " + env + " refuses the mock binding " + c.getClass().getName()
                        + " (scheme " + c.scheme() + "): mocks run in dev and ci only (ARCHITECTURE §11)");
            }
        }
    }

    /** The components by scheme; two for one scheme are refused, in every environment — list order never picks one. */
    private static Map<String, Component> byScheme(List<Component> components) {
        Map<String, Component> byScheme = new HashMap<>();
        for (Component c : components) {
            Component other = byScheme.putIfAbsent(c.scheme(), c);
            if (other != null) {
                throw new IllegalStateException("two components for the scheme " + c.scheme() + ": " + other.getClass().getName() + " and "
                        + c.getClass().getName() + "; a scheme has one component");
            }
        }
        return byScheme;
    }
}
