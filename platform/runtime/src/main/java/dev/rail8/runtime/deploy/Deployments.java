package dev.rail8.runtime.deploy;

import dev.rail8.api.Ack;
import dev.rail8.api.Component;
import dev.rail8.api.Connection;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.Consumer;
import dev.rail8.api.EndpointConfig;
import dev.rail8.api.Entry;
import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.Health;
import dev.rail8.api.Inbound;
import dev.rail8.api.Runtime;
import dev.rail8.api.Secret;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.Timer;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import dev.rail8.core.admission.TargetLimit;
import dev.rail8.core.admission.Targets;
import dev.rail8.core.audit.Actor;
import dev.rail8.core.cache.Caches;
import dev.rail8.core.cache.InMemoryCache;
import dev.rail8.core.dlq.Dlq;
import dev.rail8.core.flow.AdapterUse;
import dev.rail8.core.flow.Delivery;
import dev.rail8.core.flow.EndpointUse;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.flow.FlowSecrets;
import dev.rail8.core.flow.FlowWorker;
import dev.rail8.core.flow.Intake;
import dev.rail8.core.flow.Runs;
import dev.rail8.core.flow.Scrubber;
import dev.rail8.core.record.Stamps;
import dev.rail8.core.flow.SecretSource;
import dev.rail8.core.flow.SequentialIntake;
import dev.rail8.core.flow.WorkSignals;
import dev.rail8.core.flow.WorkerPolicy;
import dev.rail8.core.node.Holdings;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Schedule;
import dev.rail8.core.flow.Workers;
import dev.rail8.core.key.Keys;
import dev.rail8.core.key.Names;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.core.record.Meter;
import dev.rail8.core.record.MessageStore;
import dev.rail8.core.scope.MessageContext;
import dev.rail8.ingress.SharedHttpPort;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.RetryCondition;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.config.ConfigStore;
import dev.rail8.runtime.config.ObjectNames;
import dev.rail8.runtime.config.ConnectionState;
import dev.rail8.runtime.config.Environment;
import dev.rail8.runtime.config.Ref;
import dev.rail8.runtime.deploy.DeployRefusedException.Kind;
import dev.rail8.runtime.deploy.DeploymentStore.Listings;
import dev.rail8.runtime.deploy.DeploymentStore.NodePackage;
import dev.rail8.runtime.deploy.DeploymentStore.PoolLock;
import dev.rail8.runtime.deploy.DeploymentStore.Snapshot;
import dev.rail8.runtime.git.Commit;
import dev.rail8.runtime.git.CredentialsCheck;
import dev.rail8.runtime.git.GitCache;
import dev.rail8.runtime.git.GitFailure;
import dev.rail8.runtime.git.PackageRepositories;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.plugin.ComponentTexts;
import dev.rail8.runtime.refusal.RefusalCode;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.runtime.text.PhraseWire;
import dev.rail8.runtime.text.StepChains;
import dev.rail8.schemas.Package;
import dev.rail8.schemas.Schemas;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.jspecify.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The packages deployed on this node and their running flows. The listing lives in memory; each deploy from git writes its
 * package's {@link DeploymentRecord} (a deploy with no origin writes none), and the records say what every node of the pool runs.
 * {@link #restore} installs what they name at the node's start, and {@link #follow}, a tick on the node's timer every
 * {@link #FOLLOW_EVERY} once {@link #startFollowing} was called, brings the node to them since: it installs a record whose content
 * this node does not run, undeploys a package deployed from git that no record names, and tries again, at every tick, a package
 * it could not install. A tick writes no record. A deploy of a package that runs already is a redeploy: it swaps only the flows
 * whose effective hash changed; a deploy of a package listed {@link DeployedPackage.State#FAILED} (no install of its record
 * succeeded on this node) is a first deploy.
 *
 * <p>{@link #deploy(String, String, String, Actor)} blocks: call it on a virtual thread. Its order: a bad repository name or commit,
 * a ref in a deployed environment, or an expected state that is none of a commit's 40 lower-case hex digits, {@link #NONE} and
 * {@link #ANY} ({@link Kind#BAD_REQUEST}); a node without {@code RAIL8_GIT_BASE} ({@link Kind#FORBIDDEN}); a
 * closing node
 * ({@link Kind#STOPPING}); another deploy, an undeploy or a restore holding the node's lock ({@link Kind#CONFLICT}: one deploy at
 * a time per node, whatever the package), or a tick holding it, which the deploy waits for within the stop deadline
 * ({@link Kind#BUSY} after it); then the pool's lock ({@link DeploymentStore#lock}), never waited for: {@link Kind#CONFLICT} while a
 * deploy or an undeploy on any node of the pool holds it — one at a time per pool — and {@link Kind#BUSY} when the store does not
 * answer within the stop deadline. Under it the node reads the pool's generation and records and, when the generation is not the
 * one it applied last or a package is behind, installs and undeploys what they name first, as a tick does; a package other than
 * the one deployed that runs a version other than its record's then is {@link Kind#BUSY}, the reason named. {@link #check} takes
 * no pool lock and catches nothing up. All of this before anything of the deploy is fetched. Then the commit is read through the node's {@link GitCache}
 * ({@code <dataDir>/git}), fetched when the cache lacks it within {@code RAIL8_GIT_TIMEOUT} and, when {@code RAIL8_GIT_REF} is
 * set, proved reachable from that ref: a commit or ref not found, not reachable or with an incomplete history is
 * {@link Kind#INVALID}, any other failure of git (credentials refused, timed out, the cache full, the transport) is
 * {@link Kind#FAILED}, each the failure's one line. The package's folder in the commit is written into a folder of
 * {@code <dataDir>/.incoming} (a tree the seam refuses is {@link Kind#INVALID}), and its {@code package.yaml}'s name is checked
 * against the package-name pattern ({@link Kind#INVALID}) before it names a directory; a package of that name recorded from
 * another repository is {@link Kind#CONFLICT}. Then the state the deploy expects to replace — the commit of the package's record,
 * {@link #NONE} for no record, or {@link #ANY} for whatever the pool records — is compared with the package's record as the
 * pool's lock read it: another state is {@link Kind#STALE}, naming the commit the pool records ({@link #check} compares it with
 * the records it reads, with no lock). The folder is moved atomically to
 * {@code <dataDir>/packages/<name>/<content hex>/}, the hex of its content digest ({@code Package.content}; a directory an
 * earlier node left there is replaced), unless that directory is one this node keeps for the package (below) and holds the
 * files recorded when it was written, path and SHA-256 alike: then it is used as it is and the folder is deleted. A kept
 * directory whose files differ (one written into it, changed, deleted, or one the node cannot read) is not trusted: the folder
 * replaces it, and it stays kept whatever happens next. Then the package is checked whole — {@code Package.problems()}, the
 * manifest's name, its dependencies ({@link #dependencies}), a component for every scheme that serves the endpoint's direction,
 * every endpoint's config (its environment's keys laid over it) against its component's forms ({@code Component.forms()},
 * split as {@link EndpointUse#check} splits it), no in endpoint setting {@code flow} or {@code maxBodyBytes}, one flow per in endpoint,
 * no flow from an out endpoint, every flow definition, no {@code delivery.queue} on a flow that is not at-least-once and none of
 * {@code kafka}, the optional add-on not in this build, no at-least-once flow above {@code RAIL8_BLOB_DURABLE_MAX}, no
 * in endpoint feeding a flow whose consumer would listen where another of the package, the node's admin API, its peer link or a running flow of
 * another package listens (one listener per host:port on a node, {@code Component.listensOn}, {@link #listeners}; the node's
 * HTTP port is one of them), no in endpoint feeding a flow at a path of the node's HTTP port that another flow of the package or a
 * running flow of another package takes requests at (its component's prefix and its {@code address}, {@code Component.httpPrefix},
 * {@link #paths}), no flow
 * serving a node-local address another of the package or a running flow of another package serves and no cycle of calls between
 * flows ({@code Component.internalAddress}, {@link #links}, {@link Calls#check}) — and every flow built: its delivery, its worker (at-least-once)
 * and its effective hash ({@link DeployedFlow#hash()}). Each flow is then added (an id the package does not run, or one it lists
 * {@link DeployedFlow.State#FAILED}: nothing of that one runs), unchanged (the hash of the flow running: that flow runs on
 * untouched, with the stamps it was built with, and the new build is stopped with a zero deadline and closed), changed, or removed
 * (the package lists it, the new version has no such flow; a FAILED one has nothing to stop); a consumer is built for each added
 * and changed flow. Every problem is one line of one {@link Kind#INVALID}, and nothing running stops and nothing starts before
 * every check passed (a file the hash cannot read is the node's {@link IOException}). {@link #check} ends here: it answers what
 * the deploy would do, stops and closes what it built, deletes the directories it wrote and changes nothing else; the commits it
 * fetched stay in the cache.
 *
 * <p>Then the install, in this order. It builds each drain the install needs from the record the pool's lock read for the
 * package. It closes the ways in of every changed and removed flow at once: their consumers stop, each stop bounded by the node's
 * stop deadline, which frees their listener, path, address or place; their deliveries and workers go on with what they hold, and
 * a stop that fails or does not complete is a WARNING. It starts every added and changed flow, and the drains, shut: each
 * consumer, its start bounded by the node's stop deadline on the node's timer, then, once that start succeeded, its worker, as
 * worker {@code nodeId}, under a closed fence. A shut flow takes nothing: its entry refuses {@code BUSY} (503 with
 * {@code Retry-After: 1} on HTTP, a retryable Nack for a direct caller), its worker claims nothing and its exclusive input asks for
 * no grant. A new flow on the in endpoint of an old one never meets the old consumer there. Then the
 * deploy saves its {@link DeploymentRecord} (name, version,
 * repository, commit, content digest, the package's {@code deployedAt}, the pins of its dependencies and its at-least-once flows)
 * under the pool's lock, in one transaction that raises the pool's generation and fails when the generation is no longer the one
 * read under the lock, and waits for it within twice the stop deadline, longer than the store's own bound: the commit point. A
 * save known to have written nothing refuses a first deploy ({@link Kind#FAILED} "the deploy record was not written: &lt;cause&gt;";
 * the cleanup below) and refuses a redeploy as a failed start does (below), with that line as its first problem. A save whose
 * answer was lost ({@link DeploymentStore.RecordUnknown}), or that did not answer within that wait, refuses a first deploy, a
 * redeploy and an undeploy alike with {@link RefusalCode#DEPLOY_RECORD_UNKNOWN} ("whether the deploy record was written is
 * unknown: ...; this node runs what it ran before and follows the pool's record"), a redeploy refused as above; its audit
 * row says {@code unknown}, and once the node's locks are free the node asks for a tick of {@link #follow} at once. Either way the
 * generation this node applied stays behind, so its next tick installs whatever the pool's records hold. Only once the record is written
 * does each flow open, flow by flow — its fence opens, its worker is woken, its entry and its exclusive input open — and only
 * then is the listing replaced; then what it replaced retires: the workers and deliveries of the flows replaced or removed, and
 * the drains brought back, stop and close, waited for within the stop deadline (what has not closed by then is a WARNING, and the
 * node's {@link #close} waits for it). Nothing after the record throws past the deploy. Then {@code packages/<name>/} is pruned to the current directory, the previous one (the last other content the
 * package ran: a deploy of the running content keeps it), every one a running flow was built from — the directories this node
 * keeps — and every one a record pins (a
 * package's record, FAILED ones included, or during a restore any row read); one that cannot be deleted is a WARNING. Each call of
 * the package's flows that no flow on the node serves, and each call of another package's flow to an address the replaced
 * version served and no flow serves now, is then a WARNING, never a refusal.
 *
 * <p>An at-least-once flow the pool no longer runs at-least-once — the new version removes it or runs it otherwise, or its
 * package is undeployed — is retired. The save or the delete of the record marks it in the pool ({@link DeploymentStore}), with
 * a copy of the record it ran under; once the record is written this node starts the flow's drain: the flow built again from
 * its directory, with no consumer, its worker started, running what the work queue holds of the flow (queued, leased, held
 * or stopped) through its own producers. A message for a flow is admitted to the work queue only while a record runs the flow
 * at-least-once, a mark retires it, or this node runs it with no record naming it yet (a deploy with no origin, or the install
 * of a deploy before its save): a node that still runs a retired flow until its next tick writes into the drain, and one whose
 * write comes after the mark ended is refused, nothing kept. Each tick first ends, in the store, the mark of every retired flow
 * with no work row left ({@link DeploymentStore#endMarks}), then stops each drain whose flow no mark names and whose items the
 * work queue says are gone, and prunes its directories; a drain whose queue does not answer runs on. A drain that does not build
 * or start is a WARNING and is tried again at every tick, and {@link #health} is DEGRADED while one is (UNDRAINED). A deploy that
 * runs the flow at-least-once again ends its mark and stops its drain before the new flow starts. At a restore, and at each tick
 * after its drains settled, a node builds a drain from the mark of each flow the pool retires that it runs no drain of and does
 * not run at-least-once itself, unless the work queue answers that it holds no item of the flow: a node that restarted while the
 * flow drained, or one that never ran it. The mark's copy of the record is installed as a restore installs a record — its commit
 * read from the git cache, fetched when the cache lacks it, and its content checked against the copy's — and only its flow is
 * built, asked nothing about a consumer, its worker started; such a drain ends as any other. One that does not build or start is
 * a WARNING once per reason, listed UNDRAINED, and every tick tries again.
 *
 * <p>A deploy is atomic to readers: while it runs, {@link #flows()} and {@link #packages()} answer what they
 * answered before it, a refusal included; the listing changes once, when the deploy returns (the new version) or throws (the
 * version before, its closed ways in open again).
 *
 * <p>A flow that does not start — its consumer's start fails, throws, or has not completed at the deadline (then it is stopped
 * once that start completes), or its worker's start throws — is {@link Kind#FAILED}. On a first deploy that is the
 * refusal "flow '&lt;id&gt;' did not start: ..." and the cleanup below. On a redeploy the deploy is refused: every flow and drain it
 * started stops — one that started within the stop deadline, the others at once — and closes (one whose start was still pending
 * at the deadline stops only once that start completes); none took a message. Each way in the install closed opens again through
 * a fresh {@link RestartingConsumer} with no first consumer, over the old flow's own entry and delivery, beside its worker, which
 * never stopped: its first attempt builds the consumer, retried as below, and meanwhile the flow is listed
 * {@link DeployedFlow.State#RESTARTING}. Nothing is built again and no kept directory is read. The refusal (500) is "version X did
 * not start; Y runs again" ("was not recorded" for a failed save, 503 when the pool refused it) with a problem line per flow that
 * did not start; the package's listing and record are unchanged.
 *
 * <p>Every deploy that held the lock, refused or not ({@link #check} excepted), writes one audit row: the actor, the repository,
 * the commit (its id once read, else as the deploy named it), the commit's author once the commit is read, and the outcome. A
 * deploy that writes its record writes its row in the same transaction ({@link PoolLock#save}): a row that cannot be written
 * fails the save, and the deploy is refused as after any other failed save. A refused deploy writes its row after the refusal
 * ({@link DeploymentStore#audit}), waited for within the stop deadline; one that is not written then is a WARNING and changes
 * nothing more.
 *
 * <p>Whatever refuses the deploy after the write began stops every flow it built and did not close yet (zero deadline), then
 * closes their deliveries' producers and asks their workers to close theirs, a worker's once the items it still runs finished
 * — a flow that failed half way does the same for what it built of itself at once — and deletes the directories it
 * wrote, each {@code packages/<name>/} too when nothing else is in it: nothing of it is started again, is listed or stays on disk, and
 * no producer stays open past the last item that sends. Every flow is stopped whatever another's stop does; a cleanup step that
 * fails does not replace the refusal: its failure is added to it as suppressed, and the steps after it run all the same.
 *
 * <p>{@link #restore} runs at the node's start, before the node's admin port opens, under the deploy lock: each record's commit
 * is read from the git cache, fetched only when the cache lacks it and never checked for reachability, written into
 * {@code .incoming}, its content checked against the record's, and installed in restore mode — the record's repository, commit
 * and {@code deployedAt}; no record and no audit; a flow whose consumer does not start runs, its
 * consumer tried again (below), one whose worker's start throws is FAILED, and the others run; each pin of the record is read
 * from its own repository and commit the same way — and a package refused whole is listed FAILED with its problems (one whose
 * consumer would listen where a package restored before it does, or that serves an address one of those serves or closes a
 * cycle of calls with them, included). A tick installs a record the same way, and a package it cannot install is tried again at
 * every tick: one that ran runs on as it did and is behind, one that did not is listed FAILED. {@link #health} is DEGRADED while
 * anything is listed FAILED or RESTARTING, while a package is behind and while the pool's records could not be read, never DOWN.
 *
 * <p>Every consumer runs in a {@link RestartingConsumer}. Once its flow started, a consumer that breaks
 * ({@code Consumer.broken}) — or, at a restore or a refusal's reopening, one that did not start or build — is stopped, and a fresh
 * one of the same endpoint is built and started after a delay that grows with each failure in a row (1 s, doubling, at most
 * 30 s; a run of 30 s starts the count again), with no limit on the attempts, until the flow stops: no operator is needed, and
 * nothing else stops. Meanwhile the flow is listed {@link DeployedFlow.State#RESTARTING}, read live and never stored, and
 * {@link #restarting} gives its failures, its next attempt and the last cause. A fresh consumer starts only once the one before
 * it stopped: a polling one without a bound, any other within the node's stop deadline.
 *
 * <p>{@link #undeploy} blocks too. Its order: a bad name, or an expected state that is neither a commit's 40 lower-case hex digits
 * nor {@link #ANY} ({@link Kind#BAD_REQUEST}); the node's lock held by a deploy, an undeploy or a restore
 * ({@link Kind#CONFLICT}, or {@link Kind#STOPPING} while closing), or by a tick, waited for as a deploy waits; a closing node
 * ({@link Kind#STOPPING}); the pool's lock, taken and caught up with as a deploy takes it; a package the node does
 * not list ({@link Kind#NOT_FOUND}); an expected commit other than the one the pool's lock read for the package, or {@link #NONE}
 * when it read no record of it ({@link Kind#STALE}, naming what it read; {@link #ANY} compares nothing). Then, under the pool's lock, its record is deleted in one transaction that raises the pool's generation, as a save does, and writes
 * the undeploy's audit row (who undeployed, the state it expected, the package's version, repository and commit): the commit point, waited for as a
 * save is. A delete known to have deleted nothing is the node's {@link IOException}, and changes nothing else; the node's next
 * tick follows whatever the pool's records hold. A delete whose answer was lost, or that did not answer in time, changes
 * nothing else either and is {@link RefusalCode#DEPLOY_RECORD_UNKNOWN} as a save is, with its own audit row saying
 * {@code unknown} ({@link DeploymentStore#auditUndeploy}), and the node asks for a tick of {@link #follow} at once.
 * Then every flow of it that runs stops and closes (a stop that fails is a WARNING and counts as settled),
 * the listing drops it, each at-least-once flow of it starts its drain (above), and {@code packages/<name>/} is pruned of every
 * directory no remaining record pins and no remaining flow or drain reads (a failure is a WARNING, the undeploy stands). A package that pins it runs on: its pin's directory stays while a record
 * pins it, and a restore reads it from the pin's own commit. Deploying a commit of it again is the rollback. The other nodes
 * undeploy it at their next tick, and a restore after it does not install it: its record is gone.
 *
 * <p>A flow runs as {@code <package>/<flow>}: its snapshots, DLQ rows and queue items carry that id, and so does the
 * {@code Inbound} its consumer is built for ({@link EndpointUse#inbound}), with the flow's {@code maxBodyBytes} as its limit. Every message carries the
 * versions {@code package=<name>@<version>} and, for a deploy from git, {@code commit}: the commit its flow was built from.
 *
 * <p>An endpoint that receives on one node at a time — its component names a place it polls ({@code Component.polledPlace},
 * asked in the same try as the consumer's build: a throw is that flow's problem line), an adapter's side that connects or polls
 * among them — runs on the node's holding of its place ({@link HeldConsumer}): the place is the sender's connection key and the
 * component's polled place, so it follows the partner source, not the flow. A deploy's record writes the row of each such place
 * its flows run, with the flow and its hash as the revision, and marks the package's other rows gone ({@link
 * DeploymentStore.PoolLock#save}); an undeploy marks them all gone. A generation starts only once its start barrier clears ({@link
 * Inputs#barrier}): its deploy committed and no older generation of its flow still holds its place on any node; then its node
 * claims the place at its ticks and, once granted, starts its consumer, whose messages pass only while this generation holds the
 * place and the node's fence is open. Its start completes at once, so a consumer whose start fails after the deploy is never
 * the deploy's {@link Kind#FAILED}: the held consumer breaks once its holding is released, and a fresh one is tried again as
 * above. Its stop — an install's close, {@link #close}, a restart — stops the consumer, then releases the holding: the flow that
 * replaces it, or another node, takes the place at its next tick. The consumer of a flow whose input is not exclusive starts at
 * once while the barrier of its flow is clear, and once it cleared otherwise.
 *
 * <p>{@link #close} refuses deploys from then on, cancels the next tick, waits for a running deploy or tick, then stops every
 * flow that runs at once: its worker first, then its delivery (within the node's stop deadline) and its consumer (bounded by the
 * stop deadline once the delivery stopped: ≤ 2× the stop deadline) together; once all have stopped it
 * closes every delivery's producers (a failed close is logged), then waits for every worker's items still running to
 * settle in the work queue and its producers to close — within the stop deadline counted from the start of the close:
 * a flow whose worker has not closed by then is a WARNING naming its count of unsettled items, whose work rows stay claimed
 * and run again once their lease ran out — then returns and rethrows the first stop failure, in flow order.
 * The node lease and each item's lease are renewed while the close waits: the node closes its lease and stores after it.
 * A redeploy or an undeploy never waits for a worker: its items run to their end through the worker's open
 * producers, renewing their lease, and the worker closes its producers once the last of them finished.
 *
 * <p>The {@link Runtime} only goes into each deploy's {@code new FlowBuilder}: nothing here reads it, and no flow or lambda
 * captures it (CLAUDE.md); the components, the clock and the timer come in on their own.
 *
 * @since 0.1
 */
public final class Deployments {

    private static final System.Logger LOG = System.getLogger(Deployments.class.getName());
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,63}");
    /** How the refusal of a record's write whose outcome is unknown ends: what the node does next. */
    private static final String RUNS_BEFORE = "; this node runs what it ran before and follows the pool's record";
    /** The most packages one deploy's dependency closure holds. */
    static final int MAX_CLOSURE = 100;
    /** How often a node follows the pool's records ({@link #startFollowing}). */
    static final Duration FOLLOW_EVERY = Duration.ofSeconds(5);
    private static final String AT_LEAST_ONCE = "at-least-once";
    /** The state a deploy expects when the pool records no package of its name: the package's first deploy. */
    public static final String NONE = "none";
    /** The state a blind overwrite expects: the deploy replaces whatever the pool records of its package. */
    public static final String ANY = "any";
    private static final Pattern EXPECT = Pattern.compile("[0-9a-f]{40}|none|any");
    /** The states an undeploy may expect: the commit of the package's record, or {@link #ANY}. */
    private static final Pattern UNDEPLOY_EXPECT = Pattern.compile("[0-9a-f]{40}|any");
    /** The consumer options the deploy sets on every in endpoint: a package that sets one itself is refused. */
    private static final List<String> RESERVED = List.of("flow", "maxBodyBytes");

    private final NodeConfig config;
    private final Runtime runtime;
    private final Map<String, Component> components;
    /** The translations of the components' texts and the platform's own. */
    private final ComponentTexts texts;
    /** The HTTP prefix of each scheme whose component declares one ({@code Component.httpPrefix}), read once. */
    private final Map<String, String> prefixes;
    private final Clock clock;
    /** The node's monotonic clock, in nanoseconds: it times each call of the node's {@link Holdings}. */
    private final LongSupplier nanos;
    private final Timer timer;
    private final List<StepFactory> steps;
    private final List<Expressions> languages;
    private final MessageStore messages;
    private final Dlq dlq;
    private final WorkQueue queue;
    private final Intake intake;
    private final Meter meter;
    private final DeploymentStore records;
    /** The node's git cache over {@code RAIL8_GIT_*}; empty without {@code RAIL8_GIT_BASE}: no deploy from git, every record FAILED. */
    private final Optional<GitCache> git;
    /** The check of the pool's git credentials over {@link #git}, asking about the first package by name deployed from git. */
    private final Optional<CredentialsCheck> credentials;
    private final Inputs inputs;
    private final Targets targets;
    private final Runs runs;   // every run of every flow deployed here, on the node's clock and timer
    private final Caches caches;   // the cache of custom code, one for the node, kept across redeploys
    private final BooleanSupplier fence;
    private final Workers workers;
    private final WorkSignals signals;
    /** The node's epoch in the pool's membership: the incarnation its rows of what it runs are written as. */
    private final long epoch;
    /** One write of what this node runs at a time ({@link #writeListing}): each takes the listing once it holds this lock. */
    private final ReentrantLock listing = new ReentrantLock();
    /** The rows the last write of what this node runs wrote; null before the first and once one failed. Under {@link #listing}. */
    private List<NodePackage> listed;
    /** Why the last write of what this node runs failed; null once one succeeded. Under {@link #listing}. */
    private String unlisted;
    /**
     * The store's answer to the last write of what this node runs, unbounded: done before the first. A write that did not answer
     * within the stop deadline may still run; no other starts until it ends. Under {@link #listing}.
     */
    private Future<Boolean> writing = Future.succeededFuture(true);
    /** The places this node's held consumers have, and the node's queue in front of {@link #inputs}. */
    private final NodePlaces places = new NodePlaces();
    /** One deploy, undeploy or restore at a time; {@link #close} takes it to wait for the one running. */
    private final ReentrantLock deploying = new ReentrantLock();
    /**
     * By name, so {@link #packages()} is sorted; written under {@link #deploying} — by a deploy once, as it returns or throws, by an
     * undeploy once its record is deleted — read by anyone.
     */
    private final Map<String, Deployed> deployed = new ConcurrentSkipListMap<>();
    private volatile boolean closing;
    /** The rows a {@link #restore} installs, while it runs (under {@link #deploying}): what they pin is never pruned. */
    private List<DeploymentRecord> restoringRows = List.of();

    /** The pool's marks while {@link #reconcile} runs, by flow: what the drain of a flow a restore or a follow no longer runs at-least-once copies. */
    private Map<String, DeploymentRecord> restoringMarks = Map.of();

    /** Guards {@link #pending} and the node's activations ({@link #activated}). */
    private final Object activations = new Object();

    /** The flows an install started and has not listed yet, and the ways in a refused one opened again until listed; guarded by {@link #activations}. */
    private final Set<Flow> pending = Collections.newSetFromMap(new IdentityHashMap<>());

    /** What deploys retired and had not closed within their wait: the node's {@link #close} waits for it. */
    private final List<Future<Void>> late = new CopyOnWriteArrayList<>();
    /**
     * Why a fetch of the running {@link #restore} could not reach the git host — the transport failed, or it timed out — once one
     * did (under {@link #deploying}): the restore fetches nothing more. Null otherwise.
     */
    private GitFailure.Reason unreachable;
    /** The generation of the pool's records this node last brought its listing to (under {@link #deploying}); -1 before its restore. */
    private long applied = -1;
    /**
     * The packages whose listing is not what their record names, by name, each with why its install was refused: each is tried
     * again at every tick of {@link #follow}; written under {@link #deploying}, read by {@link #health}.
     */
    private final Map<String, List<String>> behind = new ConcurrentSkipListMap<>();
    /** Why the last tick could not read the pool's records; null once a tick read them. */
    private volatile String unread;
    /** Why the last tick that read the pool's records failed to bring this node to them; null once one did. */
    private volatile String unreconciled;
    /** Whether a tick of {@link #follow} holds {@link #deploying} now; written under it. */
    private boolean following;
    /** The git session of the install a tick runs now; null otherwise. {@link #close} aborts its fetch. */
    private volatile PackageRepositories tickFetch;
    /** The pool's lock while a deploy or an undeploy holds it (under {@link #deploying}); null otherwise. */
    private PoolLock poolLock;
    /**
     * The drains this node runs, by qualified id: each the worker of an at-least-once flow that the node stopped because the
     * pool no longer runs it at-least-once (a redeploy removed it or runs it otherwise, or its package was undeployed), built again
     * from what it was built from, with no consumer, running what the work queue holds of the flow ({@link #settleDrains}).
     * Written under {@link #deploying}.
     */
    private final Map<String, Flow> draining = new ConcurrentSkipListMap<>();
    /** The flows whose drain did not build or start, by qualified id: every tick tries again ({@link #settleDrains}); under {@link #deploying}. */
    private final Map<String, Flow> undrained = new ConcurrentSkipListMap<>();
    /**
     * The flows the pool marks whose drain this node could not build from the mark, by qualified id, each with why: every tick
     * tries again ({@link #drainMarked}); written under {@link #deploying}, read by {@link #health}.
     */
    private final Map<String, String> unbuilt = new ConcurrentSkipListMap<>();
    /** Why the last end of the pool's marks failed ({@link DeploymentStore#endMarks}); null once one succeeded. Under {@link #deploying}. */
    private String unended;
    /**
     * The records a restore or a tick installed whose secret uses may still be unwritten, by package name: each tick writes them
     * ({@link #backfill}) until the store answers they are known. Under {@link #deploying}.
     */
    private final Map<String, DeploymentRecord> usesToWrite = new HashMap<>();
    /** Why the last write of each package's secret uses failed, by name; under {@link #deploying}. */
    private final Map<String, String> unwrittenUses = new HashMap<>();
    /** Every {@code secret://} reference this node handed to a step: the values {@link #scrubber} replaces. */
    private final Set<String> named = ConcurrentHashMap.newKeySet();
    /**
     * The plain values the deploy, restore or tick that holds {@link #deploying} resolved for its endpoints, by reference: the
     * values its candidates were built with, which {@link #scrubber} replaces until the lock is released.
     */
    private final Map<String, List<Object>> candidates = new ConcurrentHashMap<>();
    /**
     * The qualified ids of the at-least-once flows the install with no origin running now starts, from their start until its
     * listing is written: the work queue admits their messages, which no record will name ({@link #unrecorded}). Empty during an
     * install from git.
     */
    private volatile Set<String> unsaved = Set.of();
    /** The end of the tick of {@link #follow} in flight; null while none runs. Set under {@link #follower}. */
    private volatile Future<Void> ticking;
    /** Guards {@link #nextTick}, and the start of a tick of {@link #follow}: one at a time. */
    private final Object follower = new Object();
    /** Runs on a tick's thread when the tick skips because the node's lock is held, before it returns; a test pauses a tick there. */
    volatile Runnable skippedTick = () -> {};
    /** The next tick {@link #startFollowing} scheduled; null before the first. */
    private Timer.Cancellable nextTick;
    /** The configuration of the environment this node holds: a deploy checks its flows' connections against it. */
    private final Environment environment;
    /** The producers of the connections the flows of {@code schemaVersion: 2} send through, over {@link #environment}. */
    private final EnvironmentSends sends;
    /** The snapshot the last activation handed, which the next one is compared with. */
    private volatile Environment.Snapshot seen;

    /** Deployments whose records live in memory: dev, tests and the command line. */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, new InMemoryDeploymentStore());
    }

    /**
     * Deployments whose at-least-once flows save through a {@link SequentialIntake} over {@code messages} and {@code queue}, handing
     * each item off to the flow's started worker, leased to the node {@code config.nodeId()}: tests and tools; the node
     * passes its Postgres intake.
     */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, DeploymentStore records) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, records, 0);
    }

    /** As the constructor above, the rows of what this node runs written as the node's {@code epoch} in the pool's membership: tests. */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, DeploymentStore records, long epoch) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, records, new Workers(), epoch,
                Environment.fixed(config.env(), Environment.Snapshot.empty()));
    }

    /** As the first constructor, the flows of {@code schemaVersion: 2} reaching their connections through {@code environment}: a tool's node. */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, Environment environment) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, new InMemoryDeploymentStore(), new Workers(), 0,
                environment);
    }

    private Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                        List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, DeploymentStore records,
                        Workers workers, long epoch, Environment environment) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, records,
                new SequentialIntake(messages, queue, workers, config.nodeId()), new OneNodeInputs(clock),
                new Targets(config.targets().defaults(), config.targets().overrides(), timer), () -> true, workers, WorkSignals.NONE,
                new InMemoryCache(clock, InMemoryCache.MAX_ENTRIES, InMemoryCache.MAX_BYTES), epoch, environment, System::nanoTime);
    }

    /** Deployments that run alone: each input that receives on one node at a time is held in this process's memory. */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, DeploymentStore records,
                       Intake intake) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, records, intake,
                new OneNodeInputs(clock));
    }

    /**
     * Deployments whose flows send under limits of their own, built from {@code config}'s {@link NodeConfig#targets()} on
     * {@code timer}: tests and tools; the node passes the one {@link Targets} it built.
     */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, DeploymentStore records,
                       Intake intake, Inputs inputs) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, records, intake, inputs,
                new Targets(config.targets().defaults(), config.targets().overrides(), timer));
    }

    /**
     * Deployments whose workers are never fenced: tests and tools; the node passes its lease's fence.
     */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, DeploymentStore records,
                       Intake intake, Inputs inputs, Targets targets) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, records, intake, inputs, targets,
                () -> true);
    }

    /**
     * @param runtime handed to each deploy's {@code new FlowBuilder} and read nowhere else
     * @param components the node's components by scheme: the consumers, and the settings the endpoints are checked against
     * @param clock {@code deployedAt}
     * @param timer the node's (the one the runtime carries): it bounds a consumer's start and stop by the node's stop deadline, and
     *              runs the ticks of the node's holdings of its exclusive inputs
     * @param records where a deploy writes its package's record, the deploy's commit point, and its audit row
     * @param intake the durable save of every at-least-once flow's delivery: body, ingress record and item, over the
     *               same stores as {@code messages} and {@code queue}
     * @param inputs where the node holds each input that receives on one node at a time (a lasting connection, or a legacy
     *               component that polls), and reads the start barrier of a flow's new generation ({@link HeldConsumer})
     * @param targets the node's limits per target system: every flow built here — deployed, swapped in by a redeploy,
     *                drained, restored — sends under them, so flows naming one target share its limit across packages
     *                and versions; {@link #targets()} lists their gauges
     * @param fence the node's fence ({@code NodeLease}): every at-least-once flow's worker built here sends, completes,
     *              takes the next item of a key and holds only while it is open ({@link FlowBuilder#fence})
     */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, DeploymentStore records,
                       Intake intake, Inputs inputs, Targets targets, BooleanSupplier fence) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, records, intake, inputs, targets, fence,
                new Workers());
    }

    /**
     * Deployments whose at-least-once workers register, while started, in {@code workers} — the node's, the one {@code intake}
     * reserves its hand-off slots in; the other constructors give the deployments a registry of their own.
     */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, DeploymentStore records,
                       Intake intake, Inputs inputs, Targets targets, BooleanSupplier fence, Workers workers) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, records, intake, inputs, targets, fence,
                workers, WorkSignals.NONE);
    }

    /**
     * Deployments whose at-least-once workers register in {@code workers} and announce through {@code signals} — the node's work
     * events: a keyed completion whose key's next row lies on another node tells that node.
     */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, DeploymentStore records,
                       Intake intake, Inputs inputs, Targets targets, BooleanSupplier fence, Workers workers,
                       WorkSignals signals) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, records, intake, inputs, targets, fence,
                workers, signals, new InMemoryCache(clock, InMemoryCache.MAX_ENTRIES, InMemoryCache.MAX_BYTES));
    }

    /**
     * Deployments whose steps' custom code keeps its values in {@code caches}, the node's: in Valkey, shared with the other nodes
     * there, or in the node's memory. The other constructors give the deployments an {@link InMemoryCache} of their own.
     */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, DeploymentStore records,
                       Intake intake, Inputs inputs, Targets targets, BooleanSupplier fence, Workers workers,
                       WorkSignals signals, Caches caches) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, records, intake, inputs, targets, fence,
                workers, signals, caches, 0, System::nanoTime);
    }

    /**
     * Deployments whose rows of what this node runs ({@link DeploymentStore#writeListing}) are written as {@code epoch}, the node's
     * in the pool's membership, and whose holdings of exclusive inputs are timed on {@code nanos}, the node's monotonic clock in
     * nanoseconds, any origin: the node's. The other constructors write the rows as epoch 0, and time the holdings on
     * {@link System#nanoTime}.
     */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, DeploymentStore records,
                       Intake intake, Inputs inputs, Targets targets, BooleanSupplier fence, Workers workers,
                       WorkSignals signals, Caches caches, long epoch, LongSupplier nanos) {
        this(config, runtime, components, clock, timer, steps, languages, messages, dlq, queue, meter, records, intake, inputs, targets, fence,
                workers, signals, caches, epoch, Environment.fixed(config.env(), Environment.Snapshot.empty()), nanos);
    }

    /**
     * Deployments whose flows of {@code schemaVersion: 2} reach their connections through {@code environment}, the node's: a deploy
     * checks them against it, each send reads it, and an activation that changes a polling sender's connection restarts its consumer.
     * The other constructors give the deployments an environment that holds no connection.
     *
     * @param nanos the node's monotonic clock, in nanoseconds, any origin: it bounds each call of the node's holdings of its
     *              exclusive inputs
     */
    public Deployments(NodeConfig config, Runtime runtime, Map<String, Component> components, Clock clock, Timer timer, List<StepFactory> steps,
                       List<Expressions> languages, MessageStore messages, Dlq dlq, WorkQueue queue, Meter meter, DeploymentStore records,
                       Intake intake, Inputs inputs, Targets targets, BooleanSupplier fence, Workers workers,
                       WorkSignals signals, Caches caches, long epoch, Environment environment, LongSupplier nanos) {
        this.epoch = epoch;
        this.nanos = Objects.requireNonNull(nanos, "nanos");
        this.workers = Objects.requireNonNull(workers, "workers");
        this.signals = Objects.requireNonNull(signals, "signals");
        this.config = Objects.requireNonNull(config, "config");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.components = Map.copyOf(components);
        this.texts = ComponentTexts.read(this.components);
        this.prefixes = SharedHttpPort.prefixes(List.copyOf(this.components.values()));
        this.clock = Objects.requireNonNull(clock, "clock");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.steps = List.copyOf(steps);
        this.languages = List.copyOf(languages);
        this.messages = Objects.requireNonNull(messages, "messages");
        this.dlq = Objects.requireNonNull(dlq, "dlq");
        this.queue = Objects.requireNonNull(queue, "queue");
        this.intake = Objects.requireNonNull(intake, "intake");
        this.meter = Objects.requireNonNull(meter, "meter");
        this.records = Objects.requireNonNull(records, "records");
        Optional<SecretStore> store = config.secrets().store();
        this.git = config.git().map(settings -> new GitCache(settings, config.dataDir().resolve("git"), config.maxPackageBytes(), config.deployed(),
                timer, this::named, () -> store.flatMap(s -> s.platform(SecretStore.GIT))));
        this.credentials = git.map(cache -> new CredentialsCheck(cache::check,
                () -> packages().stream().flatMap(p -> p.repository().stream()).findFirst(), config.git().orElseThrow().checkEvery(), clock,
                timer, task -> Thread.ofVirtual().name("rail8-git-check").start(task)));
        // a change of rail8.git brings one extra check of the credentials, coalesced, at least a minute after the last one
        git.ifPresent(cache -> store.ifPresent(s -> {
            CredentialsCheck check = credentials.orElseThrow();
            s.onChange(names -> {
                if (!names.contains(SecretStore.GIT)) return;
                cache.credentialsChanged();
                check.changed();
            });
            cache.credentialsChanged();
        }));
        this.inputs = Objects.requireNonNull(inputs, "inputs");
        this.targets = Objects.requireNonNull(targets, "targets");
        this.fence = Objects.requireNonNull(fence, "fence");
        this.runs = new Runs(clock, timer, WorkerPolicy.DEFAULT.lease());
        this.caches = Objects.requireNonNull(caches, "caches");
        this.environment = Objects.requireNonNull(environment, "environment");
        this.sends = new EnvironmentSends(environment, this.components, config.secrets(), timer, named::add);
        this.seen = environment.current();
        environment.onActivation(this::activated);
    }

    /** Releases {@link #deploying}; once this thread no longer holds it, the values of its candidates leave the scrubber. */
    private void unlock() {
        if (deploying.getHoldCount() == 1) candidates.clear();
        deploying.unlock();
    }

    /**
     * Stops every run of {@code messageId} going on this node, in any flow deployed here, with {@code why}: an operator's cancel
     * taken here. True when one was running.
     */
    public boolean stop(String messageId, Runs.Why why) {
        return runs.stop(messageId, why);
    }

    /** How often the node ticks its holdings of exclusive inputs, and how often a generation barred from its start asks again. */
    static final Duration HOLDING_TICK = Duration.ofSeconds(5);

    /**
     * This node's places ({@link HeldConsumer.Places}): one held consumer per place, claiming or holding it, and the claimant of
     * the node's one {@link Holdings} over {@link #inputs}, started with the first place taken and closed by {@link #close}: as
     * this node's id and epoch, ticking every {@link #HOLDING_TICK}, each call bounded by half the node's lease.
     */
    private final class NodePlaces implements HeldConsumer.Places, Holdings.Claimant {

        private final Map<String, Claimer> held = new ConcurrentHashMap<>();
        private Holdings queue;   // guarded by this

        @Override
        public boolean take(String place, Claimer consumer) {
            if (held.putIfAbsent(place, consumer) != null) return false;
            queue();
            return true;
        }

        @Override
        public void leave(String place, Claimer consumer) {
            held.remove(place, consumer);
        }

        @Override
        public Optional<Claimer> of(String place) {
            return Optional.ofNullable(held.get(place));
        }

        @Override
        public Future<Void> release(Inputs.Holding holding) {
            return queue().release(holding).<Void>mapEmpty().otherwiseEmpty();   // a failed release is the queue's WARNING; its next tick releases it
        }

        @Override
        public Future<Void> release(Inputs.Holding holding, Inputs.Round round, Inputs.Result result) {
            return queue().release(holding, round, result).<Void>mapEmpty().otherwiseEmpty();   // as above
        }

        @Override
        public void claimsAgain(String place) {
            queue().claimsAgain(place);
        }

        @Override
        public void claims(String place) {
            queue().tickNow();
        }

        @Override
        public List<Inputs.Claim> claims() {
            return held.entrySet().stream().filter(e -> e.getValue().claiming())
                    .map(e -> new Inputs.Claim(e.getKey(), e.getValue().revision(), e.getValue().mode(), e.getValue().schedule())).toList();
        }

        @Override
        public void granted(Inputs.Holding holding) {
            claimer(holding).granted(holding);
        }

        @Override
        public void granted(Inputs.Holding holding, Inputs.Round round) {
            claimer(holding).granted(holding, round);
        }

        private Claimer claimer(Inputs.Holding holding) {
            Claimer consumer = held.get(holding.place());
            if (consumer == null) throw new IllegalStateException("no flow of node " + config.nodeId() + " claims input '" + holding.place() + "'");
            return consumer;
        }

        /** The node's queue, started by the first call; the start runs outside this lock, since it asks every consumer. */
        private Holdings queue() {
            Holdings q;
            boolean first;
            synchronized (this) {
                first = queue == null;
                if (first) queue = new Holdings(config.nodeId(), epoch, inputs, HOLDING_TICK, config.nodeLease().dividedBy(2), nanos, timer, this);
                q = queue;
            }
            if (first) q.start();
            return q;
        }

        /** Stops the ticks; releases still go on. */
        synchronized void close() {
            if (queue != null) queue.close();
        }
    }

    /**
     * One flow as the deploy built it: {@code dir} names the directory it was built from ({@code packages/<name>/<dir>}, the hex of
     * its package's content digest) and
     * {@code recipe} what its build took, so a failed redeploy can build it again; {@code from} is its in endpoint as its
     * consumer gets it; {@code worker} is null unless the flow is at-least-once, and {@code consumer} is null until one is built for
     * it ({@link #with}). A {@link DeployedFlow.State#FAILED} flow ({@link #failed}) has no delivery, worker or consumer.
     * {@code uses} names the secrets it uses, by name the kinds each use takes: those its steps took and those its endpoints'
     * options reference; {@code secrets} the handles its consumer is given, whose values its steps' scrubber replaces too; null
     * for a flow that did not build. {@code place} is the place of its in endpoint when that receives on one node at a time
     * ({@link HeldConsumer}), set with its consumer; null otherwise.
     */
    private record Flow(DeployedFlow flow, String dir, Recipe recipe, Delivery delivery, FlowWorker worker, EndpointConfig from,
                        RestartingConsumer consumer, Map<String, Set<Secret.Kind>> uses, FlowSecrets secrets, @Nullable String place) {
        String id() {
            return flow.id();
        }

        /** Whether it runs: a FAILED flow has nothing to stop or close. */
        boolean runs() {
            return flow.state() == DeployedFlow.State.RUNNING;
        }

        Flow with(RestartingConsumer built, @Nullable String held) {
            return new Flow(flow, dir, recipe, delivery, worker, from, built, uses, secrets, held);
        }

        /** Its record as listed now: {@link DeployedFlow.State#RESTARTING} while its consumer waits for its next attempt. */
        DeployedFlow listed() {
            if (consumer == null || consumer.waiting().isEmpty()) return flow;
            DeployedFlow f = flow;
            return new DeployedFlow(f.id(), f.title(), f.pkg(), f.packageVersion(), f.commit(), f.flowVersion(), f.delivery(), f.hash(), DeployedFlow.State.RESTARTING);
        }

        /** This flow as a failed redeploy lists it when it cannot run it again: its record, FAILED; nothing of it built. */
        Flow failed() {
            DeployedFlow f = flow;
            return new Flow(new DeployedFlow(f.id(), f.title(), f.pkg(), f.packageVersion(), f.commit(), f.flowVersion(), f.delivery(), f.hash(), DeployedFlow.State.FAILED),
                    dir, recipe, null, null, from, null, uses, null, null);
        }

        /**
         * Asks its stopped worker to close its producers, never awaited here — that close waits for the items still in flight;
         * only the node's shutdown waits for them ({@link Deployments#drain}) — and closes its delivery's producers once
         * the delivery stopped; completes with the delivery's close, never fails.
         */
        Future<Void> close() {
            if (worker != null) worker.close();
            return delivery.close();
        }
    }

    /**
     * What a flow's build took besides the builder's stamps: its definition, its title, its yaml, the package's endpoints as built — their
     * {@code secret://} references resolved, a secret field's kept for its handle — and as {@code written}, references kept (what its effective hash covers),
     * and where its consumer listens as its check asked the component ({@link #listeners}; empty when it accepts no connections):
     * the address it holds against another package's deploy while it runs; the path of the node's HTTP port it takes requests at
     * ({@link #paths}; empty when its component declares no prefix), held the same way; and the node-local addresses it serves and
     * calls as its check asked the components ({@link #links}), which it holds the same way. The endpoints as built are the one
     * holder of the values its build read from the secret store: a redeploy keeps a running flow only when its hash and these
     * values are what the new build has.
     */
    private record Recipe(FlowDefinition def, String title, Path flowFile, Map<String, EndpointConfig> endpoints, Map<String, EndpointConfig> written,
                          Optional<InetSocketAddress> listensOn, Optional<String> httpPath, Calls.Links calls, Visible dependencies) {}

    /**
     * The package's direct dependencies as its steps read them: each name to the directory of the version its lock
     * resolved to, and to that version.
     */
    private record Visible(Map<String, Path> dirs, Map<String, String> versions) {}

    /**
     * The dependencies a check resolved: the direct ones {@code visible} to the steps, the closure as the record {@code pins}
     * it, in the order resolved, and as the package lists it ({@code listed}, each marked direct or not).
     */
    private record Resolved(Visible visible, List<DeploymentRecord.Pin> pins, List<DeployedPackage.Dependency> listed) {}

    /**
     * A package deployed: its listing, its flows, the directories this node keeps for it — current, previous and in use —
     * by name, each with the files written into it (path and SHA-256, as {@link DeployedPackage#files()}), {@code previous},
     * the directory of the last other content the package ran (null when there was none), the pins of its record, and the record
     * it runs as this node installed it — the one its deploy wrote or its install read; null for a deploy with no origin.
     */
    private record Deployed(DeployedPackage pkg, List<Flow> flows, Map<String, List<DeployedPackage.PackageFile>> kept, String previous,
                            List<DeploymentRecord.Pin> pins, DeploymentRecord record) {}

    /**
     * A flow an install started ({@code failure} null) or did not ({@link #start}); {@code retried} is its consumer's failed start
     * when that consumer is tried again, else null.
     */
    private record Start(Flow flow, Throwable failure, Throwable retried) {}

    /**
     * What the checks hand the build: each valid endpoint's scheme and config (environment laid over) as written and with its
     * {@code secret://} references resolved, a secret field's kept for its handle ({@code resolved}), each valid flow's definition, the qualified ids of the
     * at-least-once flows running that the new version does not run at-least-once, where each flow's consumer listens, by
     * the flow's local id (a flow whose consumer accepts no connections is not in it), the path of the node's HTTP port each flow
     * takes requests at, by its local id (a flow whose component declares no prefix is not in it), the node-local addresses each
     * flow serves and calls, by its local id, and the package's dependencies as resolved.
     */
    private record Checked(Map<String, String> schemes, Map<String, JsonObject> configs, Map<String, JsonObject> resolved,
                           Map<String, FlowDefinition> flows, Set<String> leaving, Map<String, InetSocketAddress> listening,
                           Map<String, String> paths, Map<String, Calls.Links> calls, Resolved dependencies,
                           DeploymentStore.Configuration configuration) {}

    /** Where {@code holder} — a flow and its in endpoint, or the node's admin API — listens. */
    private record Listener(String holder, InetSocketAddress at) {}

    /**
     * The repository and the commit a package's folder was written from; for a deploy, who deploys it and the commit's author,
     * which its record's audit row names, the state the deploy expected ({@code expect}) and the commit of the record it replaces,
     * or {@link #NONE} ({@code replaces}). {@code by} is null for a check; all four are null for a restore and a tick: they write no
     * record.
     */
    private record Origin(String repository, String commit, Actor by, String author, String expect, String replaces) {}

    /** A version an off-node validate holds: its manifest's name and version, its content digest, and its folder. */
    private record Held(String name, String version, String content, Path dir) {}

    /** Reads the commit a record or a pin names: a deploy's checks it is reachable, a restore's reads the cache first. */
    @FunctionalInterface
    private interface Commits {
        Commit read(String repository, String commit) throws GitFailure;
    }

    /** A cleanup or housekeeping step that may fail. */
    @FunctionalInterface
    private interface Cleanup {
        void run() throws IOException;
    }

    /** {@code <dataDir>/.incoming}: commits and copies are written here, on the file system of the packages, so the move is atomic. */
    public Path incomingDir() {
        return config.dataDir().resolve(".incoming");
    }

    /** The node's environment, {@code RAIL8_ENV}: every endpoint is deployed with its {@code environments.<env>.config} overlay. */
    public String environment() {
        return config.env();
    }

    /** The origin senders call the node's HTTP port at, {@code RAIL8_HTTP_ORIGIN}, when the node is given one. */
    public Optional<String> httpOrigin() {
        return config.http().origin();
    }

    /** The HTTP prefix of the component of {@code scheme} ({@code Component.httpPrefix}), when it declares one. */
    public Optional<String> httpPrefix(String scheme) {
        return Optional.ofNullable(prefixes.get(scheme));
    }

    /**
     * The exchange the receive side of the adapter of {@code scheme} takes, which decides the delivery modes a flow on it may use;
     * empty for a legacy component, whose exchange is unknown, for an adapter that does not receive, and for no component.
     */
    public Optional<Exchange> receiveExchange(String scheme) {
        return components.get(scheme) instanceof AdapterComponent adapter ? adapter.description().receive().map(ReceiveSide::exchange) : Optional.empty();
    }

    /**
     * The retry conditions the send side of the adapter of {@code scheme} offers, in the order declared; empty for an adapter
     * that offers none or does not send, a legacy component, and no component.
     */
    public List<RetryCondition> retryConditions(String scheme) {
        return components.get(scheme) instanceof AdapterComponent adapter ? adapter.description().send().map(SendSide::retryConditions).orElse(List.of())
                : List.of();
    }

    /** The English title of the adapter of {@code scheme}; empty for an adapter without one, a legacy component, and no component. */
    public Optional<String> title(String scheme) {
        return components.get(scheme) instanceof AdapterComponent adapter ? adapter.description().title() : Optional.empty();
    }

    /**
     * How the receive side of the adapter of {@code scheme} takes messages, which decides whether a flow on it gives a schedule;
     * empty for a legacy component, for an adapter that does not receive, and for no component.
     */
    public Optional<Mode> receiveMode(String scheme) {
        return components.get(scheme) instanceof AdapterComponent adapter ? adapter.receiveMode() : Optional.empty();
    }

    /** The forms of every component the node serves, by scheme in name order. */
    public SortedMap<String, Forms> forms() {
        SortedMap<String, Forms> all = new TreeMap<>();
        components.forEach((scheme, component) -> all.put(scheme, component.forms()));
        return Collections.unmodifiableSortedMap(all);
    }

    /** The translations of the texts every component declares, and of the platform's own, read as the deployments were built. */
    public ComponentTexts texts() {
        return texts;
    }

    /** The {@code configSchema()} of every step type that a module or plugin of the node builds, by type in name order. */
    public SortedMap<String, String> stepSchemas() {
        SortedMap<String, String> all = new TreeMap<>();
        steps.forEach(factory -> all.put(factory.type(), factory.configSchema()));
        return Collections.unmodifiableSortedMap(all);
    }

    /** The gauge of every target the flows built here named so far, sorted by target; never an unshared limit. */
    public List<TargetLimit.Gauge> targets() {
        return targets.gauges();
    }

    /**
     * Every flow of every package deployed, RUNNING, RESTARTING or FAILED, sorted by its qualified id; during a deploy as before
     * it, each RESTARTING while its consumer waits for its next attempt.
     */
    public List<DeployedFlow> flows() {
        return deployed.values().stream().flatMap(d -> d.flows().stream()).map(Flow::listed).sorted(Comparator.comparing(DeployedFlow::id)).toList();
    }

    /**
     * A flow whose consumer waits for its next attempt, listed {@link DeployedFlow.State#RESTARTING}.
     *
     * @param failures the failures in a row so far
     * @param next when the next attempt is due
     * @param cause the last failure: its start's, or its break's
     */
    public record Restarting(int failures, Instant next, String cause) {}

    /** The flows whose consumer waits for its next attempt now, by qualified id, sorted; during a deploy as before it. */
    public SortedMap<String, Restarting> restarting() {
        SortedMap<String, Restarting> all = new TreeMap<>();
        deployed.values().stream().flatMap(d -> d.flows().stream()).filter(f -> f.consumer() != null).forEach(f -> f.consumer().waiting()
                .ifPresent(w -> all.put(f.id(), new Restarting(w.failures(), w.next(), reason(w.cause())))));
        Scrubber scrubber = scrubber();
        all.replaceAll((id, r) -> new Restarting(r.failures(), r.next(), scrubber.text(r.cause())));
        return Collections.unmodifiableSortedMap(all);
    }

    /**
     * The deliveries in flight now, summed over every flow that runs ({@link Delivery#inFlight}): an at-most-once run counts until
     * it ended and its trail closed, though it answered Accepted at once. During a deploy, those of the flows listed before it.
     */
    public int inFlight() {
        return deployed.values().stream().flatMap(d -> d.flows().stream()).filter(Flow::runs).mapToInt(f -> f.delivery().inFlight()).sum();
    }

    /**
     * The check of the pool's git credentials, which {@link #close} ends; empty without {@code RAIL8_GIT_BASE}. It asks the git host
     * about the first package by name this node lists from git, and asks nothing while it lists none.
     */
    public Optional<CredentialsCheck> credentials() {
        return credentials;
    }

    /** The node's secret store, whose rows the flows' references read first; empty for a node built without one. */
    public Optional<SecretStore> secretStore() {
        return config.secrets().store();
    }

    /** Every package deployed, sorted by name; during a deploy as before it. */
    public List<DeployedPackage> packages() {
        return deployed.values().stream().map(Deployed::pkg).toList();
    }

    /**
     * The qualified ids of the at-least-once flows this node runs that no record of the pool names: those of a package deployed
     * with no origin, and those an install with no origin starts until its listing is written. A flow an install from git brings is
     * never among them: the work queue admits its messages only through its committed record or a mark of the pool, and it takes
     * none before its record is written. The work queue admits a message of one of them as it admits one of a flow a record or a
     * mark of the pool names.
     */
    public Set<String> unrecorded() {
        Set<String> ids = new HashSet<>(unsaved);
        deployed.values().stream().filter(d -> d.record() == null).flatMap(d -> d.flows().stream()).filter(Flow::runs)
                .filter(f -> AT_LEAST_ONCE.equals(f.flow().delivery())).forEach(f -> ids.add(f.id()));
        return Set.copyOf(ids);
    }

    /**
     * The definition of the flow {@code flowId} ({@code <package>/<flow>}) deployed here now, {@link DeployedFlow.State#RUNNING} or
     * FAILED — what an admin restart reads its delivery mode and its {@code partitionBy} from; empty for a flow not
     * deployed here. During a deploy, the version listed before it.
     */
    public Optional<FlowDefinition> definition(String flowId) {
        return deployed.values().stream().flatMap(d -> d.flows().stream()).filter(f -> f.id().equals(flowId)).findFirst().map(f -> f.recipe().def());
    }

    /**
     * A flow deployed here now.
     *
     * @param flow its record, as {@link #flows} lists it
     * @param definition the definition it was built from
     */
    public record Running(DeployedFlow flow, FlowDefinition definition) {}

    /** The step labels documents of {@code keys} the pool keeps, by key, read in one call; a key with none is absent. */
    public Future<Map<StepLabels.Key, JsonObject>> stepLabels(Collection<StepLabels.Key> keys) {
        return records.stepLabels(keys);
    }

    /**
     * The flow {@code flowId} ({@code <package>/<flow>}) deployed here now, its record and its definition of one version; empty for
     * a flow not deployed here. During a deploy, the version listed before it.
     */
    public Optional<Running> running(String flowId) {
        return deployed.values().stream().flatMap(d -> d.flows().stream()).filter(f -> f.id().equals(flowId)).findFirst()
                .map(f -> new Running(f.listed(), f.recipe().def()));
    }

    /**
     * Deploys the package at {@code commitOrRef} of {@code repository}, or redeploys it when the package runs already; see the class
     * comment for the order. In {@code dev} and {@code ci} the commit may be a ref ({@code HEAD}, a branch or tag name, or a full name
     * under {@code refs/heads/} or {@code refs/tags/}), resolved in the repository at the fetch. Blocking: on a virtual thread.
     *
     * @param expect the state the deploy expects to replace: the commit of the package's record as 40 lower-case hex digits,
     *               {@link #NONE} when the pool records no such package, or {@link #ANY} to replace whatever it records
     * @param by who deploys, as the audit row names them
     * @return the package deployed, the flows added, swapped and removed, and the commit of the record it replaced or {@link #NONE}
     * @throws DeployRefusedException what the admin API answers with its own status
     * @throws IOException the data directory or the git cache cannot be written: the node's failure, not the package's
     */
    public DeployResult deploy(String repository, String commitOrRef, String expect, Actor by) throws DeployRefusedException, IOException {
        return fromGit(repository, commitOrRef, Objects.requireNonNull(expect, "expect"), Objects.requireNonNull(by, "by"));
    }

    /**
     * What {@link #deploy(String, String, String, Actor)} of {@code commitOrRef} of {@code repository} would do, with every problem: the
     * same refusals, fetch, write, dependencies and checks, then the flows it built are stopped and closed and the directories it
     * wrote deleted. Nothing that runs changes, no record and no audit row is written; the commits fetched stay in the git cache.
     * {@code expect} is compared with the package's record as the check reads the records, with no lock; {@link #ANY} compares
     * nothing. Blocking: on a virtual thread.
     *
     * @return the package as the deploy would list it, the flows it would add, swap and remove, and the commit of the record it
     *         would replace or {@link #NONE}
     * @throws DeployRefusedException as {@link #deploy(String, String, String, Actor)}
     * @throws IOException as {@link #deploy(String, String, String, Actor)}
     */
    public DeployResult check(String repository, String commitOrRef, String expect) throws DeployRefusedException, IOException {
        return fromGit(repository, commitOrRef, Objects.requireNonNull(expect, "expect"), null);
    }

    /**
     * A deploy from git ({@code actor} given) or its check ({@code actor} null); once a deploy freed the node's lock and the pool's,
     * the rows of what this node runs are written ({@link #writeListing}).
     */
    private DeployResult fromGit(String repository, String commitOrRef, String expect, Actor actor) throws DeployRefusedException, IOException {
        try {
            PackageRepositories.checkNames(repository, commitOrRef, config.deployed());
        } catch (IllegalArgumentException refused) {
            throw refused(Kind.BAD_REQUEST, RefusalCode.BAD_REQUEST, refused.getMessage(), Map.of());
        }
        if (!EXPECT.matcher(expect).matches()) {
            throw refused(Kind.BAD_REQUEST, RefusalCode.BAD_REQUEST,
                    "expect is the commit of the package's record as 40 lower-case hex digits, none or any, was '" + expect + "'", Map.of());
        }
        GitCache cache = git.orElseThrow(() -> refused(Kind.FORBIDDEN, RefusalCode.NO_GIT_BASE, "the node has no RAIL8_GIT_BASE: it deploys nothing", Map.of()));
        // closing is read where the lock decides: a close that holds the lock (stopping) or took it before this deploy (closed)
        // has set it first, so no deploy starts a flow after close stopped them all
        lockForChange();
        boolean unknown = false;   // the record's answer was lost: the node follows the pool's record once its locks are free
        try {
            if (closing) throw stopping();
            // the commit's id and its author once it is read: what the audit row names
            String[] read = {commitOrRef, null};
            try {
                if (actor != null) poolLocked();   // a check writes nothing: it takes no pool lock
                try (PackageRepositories repos = cache.open()) {
                    return fromCommit(repos, repository, commitOrRef, expect, read, actor);   // its record's save wrote its audit row
                }
            } catch (DeployRefusedException refused) {
                DeployRefusedException shown = scrubbed(refused);
                unknown = refused.code() == RefusalCode.DEPLOY_RECORD_UNKNOWN;
                if (actor != null) {
                    audit(actor, repository, read, new JsonObject().put("expect", expect).put("outcome", unknown ? "unknown" : "refused").put("error", shown.error()));
                }
                throw shown;
            } catch (IOException | RuntimeException failed) {
                if (actor != null) {
                    audit(actor, repository, read, new JsonObject().put("expect", expect).put("outcome", "failed").put("error", scrubber().text(reason(failed))));
                }
                throw failed;
            } finally {
                releasePool();
            }
        } finally {
            unlock();
            if (unknown) followNow();
            if (actor != null) writeListing();
        }
    }

    /**
     * Reads {@code commitOrRef} of {@code repository} through {@code repos}, writes its package folder into {@code .incoming}, checks
     * its manifest's name and the repository the package is recorded from, then installs it ({@link #install}) with its pins read
     * through {@code repos} too; {@code read[0]} is set to the commit's id once it is read, {@code read[1]} to its author. A deploy
     * names who deploys ({@code by}), a check none. Once the package is named, {@code expect} is compared with its record
     * ({@link #replaces}): another state is {@link Kind#STALE}, unless it is {@link #ANY}.
     */
    private DeployResult fromCommit(PackageRepositories repos, String repository, String commitOrRef, String expect, String[] read, Actor by)
            throws DeployRefusedException, IOException {
        boolean check = by == null;
        Commit commit;
        try {
            commit = repos.forDeploy(repository, commitOrRef);
        } catch (GitFailure failed) {
            throw refused(failed, "");
        }
        read[0] = commit.id();
        read[1] = commit.author();
        Path folder = checkout(commit, "");
        return installed(folder, () -> {
            String name = named(folder, commit);
            Deployed listed = deployed.get(name);
            Optional<String> recorded = listed == null ? Optional.empty() : listed.pkg().repository();
            if (recorded.isPresent() && !recorded.get().equals(repository)) {
                throw refused(Kind.CONFLICT, RefusalCode.PACKAGE_OTHER_REPOSITORY, "package '" + name + "' is deployed from the repository '" + recorded.get()
                        + "', not '" + repository + "': a package comes from one repository; undeploy it first to deploy it from another",
                        Map.of("package", name, "recorded", recorded.get(), "repository", repository));
            }
            String replaces = replaces(name, check);
            if (!expect.equals(ANY) && !expect.equals(replaces)) throw stale(name, expect, replaces, commit.id());
            List<String> lagging = behind.keySet().stream().filter(other -> !other.equals(name) && runs(other)).toList();
            if (!check && !lagging.isEmpty()) {   // the checks would run against a version the pool no longer records
                throw refused(Kind.BUSY, RefusalCode.POOL_LAGGING, "this node does not run what the pool recorded for " + lagging + ": "
                        + lagging.stream().map(behind::get).toList() + "; try again once it does", Map.of("packages", String.join(", ", lagging)));
            }
            return install(name, Optional.of(new Origin(repository, commit.id(), by, commit.author(), expect, replaces)), folder,
                    hex(Package.content(folder)), repos::forDeploy, repos, null, check, true);
        });
    }

    /**
     * The commit of the pool's record of package {@code name}, or {@link #NONE} when it records none: for a deploy or an undeploy,
     * as the pool's lock read it; for a check, from the records it reads, within the stop deadline, with no lock.
     *
     * @throws IOException a check whose read of the records fails or does not answer in time: the node's failure
     */
    private String replaces(String name, boolean check) throws IOException {
        Snapshot pool;
        if (check) {
            Future<Snapshot> read = bounded(records.read(), "the read of the pool's records");
            read.otherwiseEmpty().await();
            if (read.failed()) throw new IOException("the pool's records could not be read: " + reason(read.cause()), read.cause());
            pool = read.result();
        } else {
            pool = poolLock.snapshot();
        }
        return pool.records().stream().filter(r -> r.name().equals(name)).map(DeploymentRecord::commit).findFirst().orElse(NONE);
    }

    /**
     * The refusal of a deploy of package {@code name} that expects {@code expect} while the pool records {@code replaces}: it names
     * what the pool records, and says so when that is {@code commit}, the commit the deploy names, as after a retry of a deploy
     * whose answer was lost.
     */
    private static DeployRefusedException stale(String name, String expect, String replaces, String commit) {
        String records = replaces.equals(NONE) ? "the pool records no package '" + name + "'" : "the pool records package '" + name + "' at " + replaces;
        String landed = replaces.equals(commit) ? "; that is the commit this deploy names: an earlier try of it may have landed" : "";
        return new DeployRefusedException(Kind.STALE, RefusalCode.DEPLOY_STALE, records + ", but this deploy expects " + expect + landed
                + "; check again, and deploy expecting what the pool records", Map.of("package", name, "expect", expect, "records", replaces),
                List.of(), Optional.of(replaces));
    }

    /**
     * The name {@code package.yaml} of the folder written from {@code commit} gives the package, once it is a package's name: a lower-case
     * letter, then at most 63 lower-case letters, digits and dashes. Checked before the name names a directory; a manifest that does
     * not read, or a name that is not one, is {@link Kind#INVALID}.
     */
    private static String named(Path folder, Commit commit) throws DeployRefusedException, IOException {
        Object name;
        try {
            name = Package.load(folder).manifest().getValue("name");
        } catch (IllegalArgumentException unreadable) {
            throw new DeployRefusedException(Kind.INVALID, RefusalCode.PACKAGE_UNREADABLE, "the package of " + commit.repository() + " at " + commit.id()
                    + " cannot be read", Map.of("repository", commit.repository(), "commit", commit.id()),
                    List.of(unreadable.getMessage()));
        }
        if (!(name instanceof String n) || !NAME.matcher(n).matches()) {
            throw refused(Kind.INVALID, RefusalCode.PACKAGE_NAME_INVALID, "the package.yaml of " + commit.repository() + " at " + commit.id()
                    + " names the package '" + name + "': a package name is a lower-case letter, then at most 63 lower-case letters, digits and dashes",
                    Map.of("repository", commit.repository(), "commit", commit.id(), "name", String.valueOf(name)));
        }
        return n;
    }

    /**
     * The package folder of {@code commit} written into a fresh folder of {@code .incoming}, the caller's to move or delete; a tree the
     * seam refuses is {@link Kind#INVALID} and a cache that lacks one of its objects the refusal of its {@link GitFailure}, each after
     * {@code of} ({@code ""}, or the dependency it is); whatever stops the write deletes what it wrote.
     */
    private Path checkout(Commit commit, String of) throws DeployRefusedException, IOException {
        return written(Files.createTempDirectory(Files.createDirectories(incomingDir()), "commit-"), into -> {
            try {
                commit.write(into);
            } catch (GitFailure failed) {
                throw refused(failed, of);
            } catch (IllegalArgumentException refused) {
                throw refused(Kind.INVALID, RefusalCode.PACKAGE_TREE_REFUSED, of + commit.repository() + " at " + commit.id() + " is refused: " + refused.getMessage(),
                        Map.of("repository", commit.repository(), "commit", commit.id()));
            } catch (UncheckedIOException disk) {
                throw disk.getCause();
            }
        });
    }

    /**
     * The refusal of a git failure, its one line after {@code of}: a commit or ref not found, not reachable from the pool's ref or
     * with an incomplete history is the deploy's {@link Kind#INVALID}; credentials refused or unreadable, a timeout, a full cache
     * or a failed transport are the node's {@link Kind#FAILED}.
     */
    private static DeployRefusedException refused(GitFailure failed, String of) {
        Kind kind = switch (failed.reason()) {
            case NOT_FOUND, NOT_REACHABLE, HISTORY_INCOMPLETE -> Kind.INVALID;
            case CREDENTIALS_REFUSED, CREDENTIALS_UNREADABLE, TIMED_OUT, CACHE_FULL, TRANSPORT_FAILED -> Kind.FAILED;
        };
        return refused(kind, code(failed), of + failed.getMessage(), Map.of());
    }

    /** The code of a git failure: one for each of its reasons, the credentials refused and unreadable sharing theirs. */
    private static RefusalCode code(GitFailure failed) {
        return switch (failed.reason()) {
            case NOT_FOUND -> RefusalCode.GIT_NOT_FOUND;
            case NOT_REACHABLE -> RefusalCode.GIT_NOT_REACHABLE;
            case HISTORY_INCOMPLETE -> RefusalCode.GIT_HISTORY_INCOMPLETE;
            case CREDENTIALS_REFUSED, CREDENTIALS_UNREADABLE -> RefusalCode.GIT_CREDENTIALS_REFUSED;
            case TIMED_OUT -> RefusalCode.GIT_TIMED_OUT;
            case CACHE_FULL -> RefusalCode.GIT_CACHE_FULL;
            case TRANSPORT_FAILED -> RefusalCode.GIT_TRANSPORT_FAILED;
        };
    }

    /**
     * Writes the audit row of a deploy that wrote no record, waited for within the stop deadline; one that is not written then is
     * a WARNING. {@code read} is the commit as the deploy read it, and its author, null until the commit was read.
     */
    private void audit(Actor actor, String repository, String[] read, JsonObject outcome) {
        JsonObject detail = detail(repository, read[0], read[1], outcome);
        Future<Void> written = armedFirst(() -> records.audit(actor, repository, detail), config.stopDeadline(),
                "the write of the audit row did not complete within the stop deadline");
        written.otherwiseEmpty().await();
        if (written.failed()) log(System.Logger.Level.WARNING, "the audit row of a deploy of " + repository + " at " + read[0] + " was not written: "
                + reason(written.cause()), written.cause());
    }

    /** The detail of a deploy's audit row: the repository, the commit, its author unless it is null, then {@code outcome}. */
    private static JsonObject detail(String repository, String commit, String author, JsonObject outcome) {
        JsonObject detail = new JsonObject().put("repository", repository).put("commit", commit);
        if (author != null) detail.put("author", author);
        return detail.mergeIn(outcome);
    }

    /**
     * Deploys the package folder {@code folder} as {@code name} with no origin: {@code rail8 test}'s deploy, the only one that uses
     * it. The deploy works on a copy of the folder, made once the lock is held, and never writes into {@code folder}: an edit of it
     * while the deploy or its flows run changes nothing of them. No record and no audit row is written, so a restore never installs
     * it, and the package lists no repository and no commit. Its dependencies are read only from the directories the node has
     * with the content their lock pins: nothing is fetched. Otherwise its order is the one of
     * {@link #deploy(String, String, String, Actor)}: a bad name ({@link Kind#BAD_REQUEST}); a deployed environment ({@link Kind#FORBIDDEN}:
     * a deploy with no origin is dev and ci only); a closing node ({@link Kind#STOPPING}); another deploy holding the lock
     * ({@link Kind#CONFLICT}); then the copy, in which anything but a regular file or a directory is {@link Kind#BAD_REQUEST}; then
     * the checks, the build and the swap. The checks of its systems and connections are those of the package alone, as a validate
     * makes them: the pool holds no record of its dependencies, and the environment is not checked. Blocking: on a virtual thread.
     *
     * @return the package deployed and the flows added, swapped and removed
     * @throws DeployRefusedException as {@link #deploy(String, String, String, Actor)}
     * @throws IOException {@code folder} cannot be read or the data directory written: the caller's or the node's failure
     */
    public DeployResult deploy(String name, Path folder) throws DeployRefusedException, IOException {
        return deploy(name, folder, true);
    }

    /**
     * Deploys the package folder {@code folder} as {@code name} with no origin, as a dependency of the package {@code rail8 test}
     * deploys after it: as {@link #deploy(String, Path)} does, except that the package was not submitted, so a system file it
     * holds is neither read nor a problem. Blocking: on a virtual thread.
     *
     * @return the package deployed and the flows added, swapped and removed
     * @throws DeployRefusedException as {@link #deploy(String, Path)}
     * @throws IOException as {@link #deploy(String, Path)}
     */
    public DeployResult deployDependency(String name, Path folder) throws DeployRefusedException, IOException {
        return deploy(name, folder, false);
    }

    private DeployResult deploy(String name, Path folder, boolean submitted) throws DeployRefusedException, IOException {
        Objects.requireNonNull(folder, "folder");
        if (!NAME.matcher(name).matches()) throw badName(name);
        if (config.deployed()) throw refused(Kind.FORBIDDEN, RefusalCode.DEPLOY_WITHOUT_ORIGIN, "a deploy with no origin is dev and ci only: it writes no record", Map.of());
        lockForChange();
        try {
            if (closing) throw stopping();
            Path copy = copied(folder);
            return installed(copy, () -> install(name, Optional.empty(), copy, hex(Package.content(copy)), null, null, null, false, submitted));
        } catch (DeployRefusedException refused) {
            throw scrubbed(refused);
        } finally {
            unlock();
            writeListing();   // a package from git it replaced is no longer this node's to list
        }
    }

    /** One install of a deploy, as {@link #installed} runs it. */
    @FunctionalInterface
    private interface Install {
        DeployResult run() throws DeployRefusedException, IOException;
    }

    /**
     * Runs {@code install}, then deletes {@code folder}, the deploy's folder of {@code .incoming}: by then the install moved it into
     * {@code packages/}, unless the deploy was refused or a kept directory served. A delete that fails is added to a refusal as
     * suppressed, and after a deploy that took effect it is a WARNING: the deploy stands.
     */
    private static DeployResult installed(Path folder, Install install) throws DeployRefusedException, IOException {
        DeployResult result;
        try {
            result = install.run();
        } catch (Throwable failure) {
            cleanUp(failure, () -> deleteTree(folder));
            throw failure;
        }
        quietly("the folder " + folder.getFileName() + " of .incoming could not be deleted", () -> deleteTree(folder));
        return result;
    }

    /**
     * Undeploys the package {@code name}; see the class comment for the order. Blocking: on a virtual thread.
     *
     * @param expect the state the undeploy expects: the commit of the package's record as 40 lower-case hex digits, or {@link #ANY}
     *               to undeploy whatever the pool records, which the audit row records as it records a commit
     * @param by who undeploys, as the audit row names them
     * @return the package undeployed, the version it was listed with and its flows, by qualified id
     * @throws DeployRefusedException what the admin API answers with its own status
     * @throws IOException the package's record could not be deleted: the node's failure, and nothing else changed
     */
    public UndeployResult undeploy(String name, String expect, Actor by) throws DeployRefusedException, IOException {
        Objects.requireNonNull(expect, "expect");
        Objects.requireNonNull(by, "by");
        if (!NAME.matcher(name).matches()) throw badName(name);
        if (!UNDEPLOY_EXPECT.matcher(expect).matches()) {
            throw refused(Kind.BAD_REQUEST, RefusalCode.BAD_REQUEST,
                    "expect is the commit of the package's record as 40 lower-case hex digits, or any, was '" + expect + "'", Map.of());
        }
        lockForChange();   // closing read where the lock decides, as a deploy reads it
        boolean unknown = false;   // the delete's answer was lost: the node follows the pool's record once its locks are free
        try {
            if (closing) throw stopping();
            try {
                poolLocked();
                Deployed listed = deployed.get(name);
                if (listed == null) throw refused(Kind.NOT_FOUND, RefusalCode.PACKAGE_NOT_DEPLOYED, "no package '" + name + "' is deployed", Map.of("package", name));
                String records = replaces(name, false);
                if (!expect.equals(ANY) && !expect.equals(records)) throw staleUndeploy(name, expect, records);
                String version = listed.pkg().version();
                List<Flow> running = listed.flows().stream().filter(Flow::runs).toList();
                if (listed.record() != null) {   // a deploy with no origin wrote none
                    // the commit point: the record is deleted before anything stops; a delete that fails changes nothing else
                    PoolLock pool = poolLock;
                    DeploymentRecord record = listed.record();
                    JsonObject audited = new JsonObject().put("expect", expect).put("version", record.version()).put("repository", record.repository()).put("commit", record.commit());
                    Future<Long> deleted = armedFirst(() -> pool.delete(name, by, audited), recordWait(), "the delete of the deploy record did not complete within");
                    deleted.otherwiseEmpty().await();
                    if (deleted.failed() && unknown(deleted.cause())) {   // nothing else changed; the node follows whatever the pool holds
                        unknown = true;
                        String why = "whether the deploy record of package '" + name + "' was deleted is unknown: " + reason(deleted.cause()) + RUNS_BEFORE;
                        auditUndeploy(by, name, audited.copy().put("outcome", "unknown").put("error", scrubber().text(why)));
                        throw refused(Kind.FAILED, RefusalCode.DEPLOY_RECORD_UNKNOWN, why, Map.of("package", name));
                    }
                    if (deleted.failed()) {   // nothing else changed; the node's next tick follows whatever the pool holds
                        throw new IOException("the deploy record of package '" + name + "' was not deleted: " + reason(deleted.cause()), deleted.cause());
                    }
                    applied = deleted.result();
                } else {   // the labels of its flows, under the empty commit, retired: no later deploy with no origin may come to retire them
                    Future<Void> retired = this.records.replaceStepLabels(name, List.<StepLabels>of());
                    retired.otherwiseEmpty().await();
                    if (retired.failed()) {
                        log(System.Logger.Level.WARNING, "package '" + name + "': the labels of its steps were not retired; retention keeps them: "
                                + reason(retired.cause()), retired.cause());
                    }
                }
                undeployed(listed, running, "its package was undeployed; the undeploy goes on");
                return new UndeployResult(name, version, listed.flows().stream().map(Flow::id).toList());
            } finally {
                releasePool();
            }
        } finally {
            unlock();
            if (unknown) followNow();
            writeListing();
        }
    }

    /** The refusal of an undeploy of package {@code name} that expects {@code expect} while the pool records {@code records}. */
    private static DeployRefusedException staleUndeploy(String name, String expect, String records) {
        String recorded = records.equals(NONE) ? "the pool records no package '" + name + "'" : "the pool records package '" + name + "' at " + records;
        return new DeployRefusedException(Kind.STALE, RefusalCode.UNDEPLOY_STALE, recorded + ", but this undeploy expects " + expect
                + "; check again, and undeploy expecting what the pool records", Map.of("package", name, "expect", expect, "records", records),
                List.of(), Optional.of(records));
    }

    /**
     * Writes the audit row of an undeploy whose delete's answer was lost, waited for within the stop deadline; one that is not
     * written then is a WARNING.
     */
    private void auditUndeploy(Actor by, String name, JsonObject detail) {
        Future<Void> written = armedFirst(() -> records.auditUndeploy(by, name, detail), config.stopDeadline(),
                "the write of the audit row did not complete within the stop deadline");
        written.otherwiseEmpty().await();
        if (written.failed()) log(System.Logger.Level.WARNING, "the audit row of an undeploy of package '" + name + "' was not written: "
                + reason(written.cause()), written.cause());
    }

    /**
     * Ends {@code listed} on this node once its record is gone: its {@code running} flows stop and close
     * (a stop that fails is a WARNING and counts as settled), the listing drops it, a drain starts for each at-least-once one
     * ({@link #startDrains}), and {@code packages/<name>/} is pruned of every directory no remaining record pins and no remaining
     * flow or drain reads (a failure is a WARNING).
     */
    private void undeployed(Deployed listed, List<Flow> running, String why) {
        String name = listed.pkg().name();
        try {
            retire(running, why);
        } finally {
            deployed.remove(name);   // the record is gone: whatever the stop did, the package is no longer listed
            behind.remove(name);
        }
        startDrains(running.stream().filter(f -> AT_LEAST_ONCE.equals(f.flow().delivery())).toList());
        pruneLeft(name);
    }

    /**
     * Prunes {@code packages/<name>/} to the directories the node keeps for the package while it is listed, every one a record
     * pins and every one a listed flow, a drain or a flow whose drain did not start reads (a failure is a WARNING); a package with
     * no directory is left alone.
     */
    private void pruneLeft(String name) {
        Path packageDir = config.dataDir().resolve("packages").resolve(name);
        if (!Files.isDirectory(packageDir)) return;   // a package listed FAILED by a restore on a fresh data directory has none
        Set<String> keep = new HashSet<>(pinned(name));
        keep.addAll(read(name));
        Deployed listed = deployed.get(name);
        if (listed != null) keep.addAll(listed.kept().keySet());
        prune(name, packageDir, keep);
    }

    /**
     * Takes the node's lock for a deploy or an undeploy: at once, or — while a tick of {@link #follow} holds it — once that tick
     * ended, waiting at most the stop deadline ({@link Kind#BUSY} after it); held by a deploy, an undeploy or a restore, the
     * refusal of {@link #busy}.
     */
    private void lockForChange() throws DeployRefusedException {
        Future<Void> tick;
        synchronized (follower) {   // a tick takes the lock and sets ticking, and frees both, under the guard
            if (deploying.tryLock()) return;
            tick = ticking;
        }
        if (tick == null) throw busy();
        Future<Void> ended = bounded(tick, "the tick that follows the pool's records");
        ended.otherwiseEmpty().await();
        if (ended.failed()) throw refused(Kind.BUSY, RefusalCode.POOL_FOLLOWING, "this node is following the pool's records: try again once it is done", Map.of());
        if (!deploying.tryLock()) throw busy();
    }

    /**
     * Takes the pool's lock for a deploy or an undeploy, under the node's, and brings this node to the records read under it
     * ({@link #reconcile}): {@link Kind#CONFLICT} while another deploy or undeploy of the pool holds it, {@link Kind#BUSY} when the
     * store does not answer within the stop deadline (a lock it answers with later is freed at once). {@link #releasePool} frees it.
     */
    private void poolLocked() throws DeployRefusedException, IOException {
        Future<Optional<PoolLock>> asked = records.lock();
        Future<Optional<PoolLock>> taken = bounded(asked, "taking the pool's lock");
        taken.otherwiseEmpty().await();
        if (taken.failed()) {
            asked.onSuccess(late -> late.ifPresent(PoolLock::close));
            throw refused(Kind.BUSY, RefusalCode.POOL_LOCK_FAILED, "the pool's lock could not be taken: " + reason(taken.cause()), Map.of());
        }
        poolLock = taken.result().orElseThrow(() -> refused(Kind.CONFLICT, RefusalCode.POOL_DEPLOY_RUNNING,
                "another deploy or undeploy of the pool is running: try again once it is done", Map.of()));
        reconcile(poolLock.snapshot());
    }

    /** Whether the package {@code name} is listed and not {@link DeployedPackage.State#FAILED}: something of it runs. */
    private boolean runs(String name) {
        Deployed d = deployed.get(name);
        return d != null && d.pkg().state() != DeployedPackage.State.FAILED;
    }

    /**
     * Frees the pool's lock this node holds, if it holds it, waiting at most the stop deadline; never fails. A close whose bound
     * the timer refuses to arm, or that throws, is a WARNING: the close is asked for and not waited for.
     */
    private void releasePool() {
        PoolLock held = poolLock;
        poolLock = null;
        if (held == null) return;
        try {
            bounded(held.close(), "freeing the pool's lock").otherwiseEmpty().await();
        } catch (RuntimeException failed) {
            log(System.Logger.Level.WARNING, "the pool's lock is freed without waiting for it: " + reason(failed), failed);
        }
    }

    /**
     * The dry run of a deploy of the package directory {@code dir} as {@code name}: the document checks
     * ({@code Package.problems()} and the package-level ones), each endpoint's config in this node's environment against its
     * component's schema, and the dry build of every flow with this node's steps — against the flows the node runs — then stop
     * and close whatever was built. Nothing is fetched, written, locked, recorded, enqueued or started, no consumer is built, and the
     * listing stays as it was; a dependency is read only from a directory the node has with the content its lock pins. Blocking: on
     * a virtual thread.
     *
     * <p>It reports what the load, the check and the build refuse. It does not reach what only {@link #deploy(String, String, String, Actor)}
     * and its install check: the package name's pattern, the fetch and the write of the commit with
     * their limits, the dependencies a deploy would fetch, the consumer of each flow (its component may still refuse it), the start
     * of each flow and the write of its record. An empty list is no promise that a deploy succeeds.
     *
     * @return the problems the load, the check and the build find, each path in it from the package root; empty when they find none
     * @throws IOException a file the build read cannot be hashed: the node's failure
     */
    public List<String> validate(String name, Path dir) throws IOException {
        return validate(name, dir, List.of());
    }

    /**
     * Off-node validation: {@link #validate(String, Path)} of {@code dir} as {@code name} with the package's dependency
     * closure handed over as package folders, {@code held}. For this call only, each held folder counts as a version this node has —
     * its name and version from its {@code package.yaml}, its content {@code Package.content} of the folder — in the resolution
     * ({@link #dependencies}: the missing version, the content, the cycle, the {@code <dep>:<path>} file checks run as for a deployed
     * version) and in the build, which reads a {@code <dep>:<path>} from the folder. In the call checks each held package other
     * than {@code name} stands in for the version of it the node runs ({@link #others}): its flows' endpoints are asked which
     * node-local addresses they serve and call, as a deploy of it would ask them, and what of it does not check is left out
     * silently. Nothing of a held folder is deployed, written, recorded, built, started or listed, in any environment (no
     * {@link Kind#FORBIDDEN}: nothing is deployed), and after the call nothing of it is visible. Blocking: on a virtual thread.
     *
     * @param held the closure's package folders, each a package that loads with a name and a version
     * @return the problems, as {@link #validate(String, Path)} returns them
     * @throws IOException a held folder or a file of it cannot be read, or a file the build read cannot be hashed: the node's failure
     * @throws IllegalArgumentException a file of a held folder does not parse ({@code Package.load})
     */
    public List<String> validate(String name, Path dir, List<Path> held) throws IOException {
        List<Held> versions = new ArrayList<>();
        for (Path folder : held) {
            JsonObject manifest = Package.load(folder).manifest();
            versions.add(new Held(manifest.getString("name"), manifest.getString("version"), Package.content(folder), folder));
        }
        Deployed listed = deployed.get(name);
        List<Flow> before = listed == null ? List.of() : listed.flows();   // a package listed FAILED lists no flows (restore)
        List<Flow> built = new ArrayList<>();
        try {
            Package pkg = load(name, dir);
            Checked checked = check(name, pkg, dir, before, versions, null, new ArrayList<>(), Optional.empty(), false, true);
            return build(name, Optional.empty(), pkg.manifest().getString("version"), "validate", pkg, dir, checked, built, null);
        } catch (DeployRefusedException refused) {
            if (refused.kind() == Kind.BUSY) throw new IOException(refused.error(), refused);   // a pool refusal lists no problem: the node's failure
            return refused.problems();
        } finally {
            Future.join(built.stream().map(Deployments::dropBuilt).toList()).await();   // each never fails
        }
    }

    /**
     * Stops at once and closes a flow {@link #validate} built — never started, no consumer — as {@link #flow} stops its own when
     * its build fails: its worker's stop, its delivery's zero-deadline stop, then its close ({@link Flow#close}). Unlike
     * {@link #discard} it schedules nothing on the node's timer: there is no consumer stop to bound. Never fails: a flow that
     * does not stop cleanly is a WARNING.
     */
    private static Future<Void> dropBuilt(Flow f) {
        return Future.<Void>future(done -> {
            if (f.worker() != null) f.worker().stop();
            f.delivery().stop(Duration.ZERO).eventually(f::close).onComplete(done);
        }).onFailure(failed -> LOG.log(System.Logger.Level.WARNING, "flow '" + f.id() + "', built by a validate, did not stop cleanly: " + failed, failed))
                .otherwiseEmpty();
    }

    /**
     * Refuses deploys from now on, waits for a running one, then stops every flow at once and closes their producers (see the
     * class comment) and returns once all have stopped and every delivery's producers closed, and every worker closed — its
     * items settled — or the stop deadline, counted from now, passed ({@link #drain}); the first stop failure, in flow order, is
     * rethrown then. Blocking: on a virtual thread.
     */
    public void close() {
        closing = true;
        credentials.ifPresent(CredentialsCheck::close);
        synchronized (follower) {
            if (nextTick != null) nextTick.cancel();   // a tick in flight ends before the lock is taken below
        }
        PackageRepositories fetch = tickFetch;
        if (fetch != null) fetch.abort();   // a tick's git fetch stops now, not at RAIL8_GIT_TIMEOUT; one it opens later is aborted at its open
        deploying.lock();
        try {
            List<Flow> running = Stream.concat(deployed.values().stream().flatMap(d -> d.flows().stream()).filter(Flow::runs), draining.values().stream())
                    .toList();
            deployed.clear();
            draining.clear();
            undrained.clear();
            unbuilt.clear();
            Future<Void> stopped = stop(running, config.stopDeadline());   // every worker stopped first: no claim from here on
            Future<Void> drained = drain(running, stopped);                 // its bound runs from here, the start of the close
            stopped.eventually(() -> close(running)).eventually(() -> drained).eventually(this::lateCloses).eventually(sends::close).await();
        } finally {
            places.close();   // the ticks stop; every flow's release was asked before
            unlock();
        }
    }

    /** What deploys retired and had not closed within their wait ({@link #retireWithin}), bounded by the node's stop deadline from now. */
    private Future<Void> lateCloses() {
        List<Future<Void>> left = List.copyOf(late);
        late.clear();
        return bounded(Future.join(left).<Void>mapEmpty(), "what a deploy retired").otherwiseEmpty();
    }

    /**
     * Installs, at the node's start, every package the pool's records name, one at a time in name order, under the deploy
     * lock — a deploy meanwhile is {@link Kind#CONFLICT} — and returns once each one is installed or listed FAILED. Each record's
     * commit is read from the git cache, and fetched only when the cache lacks it, with no check of reachability: a warm cache
     * restores with git unreachable. Its package folder is written into a folder of {@link #incomingDir()}, its content checked
     * against the record's, and installed in restore mode ({@link #install}): no deployed-environment refusal, no record and no audit
     * row written; repository, commit and {@code deployedAt} are the record's; each pin is read from its own repository and commit
     * the same way and checked against the pin; a flow that does not start is listed {@link DeployedFlow.State#FAILED} and the
     * others run. A package refused whole — a commit that cannot be read (the node has no {@code RAIL8_GIT_BASE}, or git fails), a
     * content other than its record's (a node configured with another base or path), a tree the seam refuses, problems — is listed
     * {@link DeployedPackage.State#FAILED} with its record's version, repository, commit and {@code deployedAt}, its problems and no
     * flows or files, with an ERROR log naming it, and every tick of {@link #follow} tries it again; the next one is restored all
     * the same — a package that serves an address a
     * package restored before it serves, or whose calls close a cycle with those, among them. Once a fetch fails because the git
     * host could not be reached (the transport failed) or timed out, the restore fetches nothing more: every commit the cache lacks
     * fails at once with that reason, so the admin port is not held back for a timeout per record. Once every record is in, each
     * call of a running flow that no running flow serves is a WARNING. Blocking: on a virtual thread.
     *
     * @throws IOException the data directory cannot be written or a folder written into it read: the node's failure, not a package's
     *                     (the packages restored so far run on until {@link #close})
     * @throws IllegalStateException the node lists a package already (a deploy or a restore installed one) or {@link #close} began:
     *                               a restore runs at the node's start, before anything else
     */
    public void restore() throws IOException {
        deploying.lock();
        try {
            if (closing || !deployed.isEmpty()) throw new IllegalStateException("a restore runs at the node's start, before anything is deployed and before close");
            Snapshot pool = records.read().await();   // records that cannot be read: the node does not start
            reconcile(pool);
            backfill();
            drainMarked(pool.marks());
        } finally {
            unlock();
        }
        writeListing();
    }

    /**
     * Follows the pool's records from now on: a tick ({@link #follow}) every {@link #FOLLOW_EVERY} on the node's timer, each on a
     * virtual thread of its own and the next scheduled once the one before ended — at most one in flight — until {@link #close}.
     */
    public void startFollowing() {
        synchronized (follower) {
            if (!closing) nextTick = timer.schedule(FOLLOW_EVERY, () -> Thread.ofVirtual().name("rail8-follow").start(this::tick));
        }
    }

    /**
     * Asks for a tick of {@link #follow} now, on a virtual thread of its own, beside the scheduled ones: after a record's write
     * whose answer was lost, once the node's locks are free, so the node runs what the pool records without waiting for the next
     * tick. A tick that runs already makes this one do nothing; a tick that fails is a WARNING.
     */
    private void followNow() {
        Thread.ofVirtual().name("rail8-follow").start(() -> {
            try {
                follow();
            } catch (IOException | RuntimeException failed) {
                log(System.Logger.Level.WARNING, "a tick that follows the pool's records failed; the next one tries again: " + reason(failed), failed);
            }
        });
    }

    /** One scheduled tick, then the next one scheduled; a tick that fails is a WARNING. */
    private void tick() {
        try {
            follow();
        } catch (IOException | RuntimeException failed) {
            log(System.Logger.Level.WARNING, "a tick that follows the pool's records failed; the next one tries again: " + reason(failed), failed);
        }
        startFollowing();
    }

    /**
     * One tick: brings this node to the pool's records ({@link #reconcile}) — reads the pool's generation and records and, when the
     * generation moved since this node last applied one or a package is behind, installs and undeploys here what they name. It
     * writes no record and no audit row. A deploy, an undeploy or a restore holding the node's lock skips the tick, and one that
     * comes while the tick runs waits for it ({@link #lockForChange}). One tick runs at a time: one asked for while another runs
     * returns at once. A read that fails or does not answer within the stop
     * deadline changes nothing and turns {@link #health} DEGRADED until a tick reads the records; so does a tick that fails, until a
     * tick brings the node to them. {@link #close} aborts a git fetch the tick runs. A tick that took the node's lock writes what
     * this node runs ({@link #writeListing}) once it has ended, so a deploy waiting for it never waits for that write. Blocking: on
     * a virtual thread.
     *
     * @throws IOException the data directory cannot be written: the node's failure
     */
    public void follow() throws IOException {
        Promise<Void> ended = Promise.promise();
        boolean locked;
        synchronized (follower) {
            if (ticking != null) return;   // a tick runs: one at a time, and the next one follows
            // published only with the lock: a tick that skips never makes a tick asked for meanwhile return
            locked = deploying.tryLock();
            if (locked) ticking = ended.future();
        }
        if (!locked) {
            skippedTick.run();
            return;
        }
        try {
            try {
                if (closing) return;
                endMarks();
                Future<Snapshot> read = bounded(records.read(), "the read of the pool's records");
                read.otherwiseEmpty().await();
                if (read.failed()) {
                    String why = reason(read.cause());
                    if (!why.equals(unread)) {
                        log(System.Logger.Level.WARNING, "this node could not read the pool's records; every tick tries again: " + why, read.cause());
                    }
                    unread = why;
                    return;
                }
                unread = null;
                following = true;
                try {
                    try {
                        reconcile(read.result());
                        backfill();   // what was installed, and what a busy pool's lock held back at an earlier tick
                        unreconciled = null;
                    } catch (IOException | RuntimeException failed) {
                        unreconciled = reason(failed);
                        throw failed;
                    }
                    settleDrains(read.result());
                } finally {
                    following = false;
                }
            } finally {
                synchronized (follower) {   // freed with the lock: lockForChange reads both under the guard
                    ticking = null;
                    unlock();
                }
            }
        } finally {
            ended.complete();
            writeListing();
        }
    }

    /**
     * {@code recipe} with its endpoints' written references resolved anew from the secret store; null, with each problem added,
     * when one does not resolve.
     */
    private Recipe resolvedAnew(Recipe recipe, List<String> problems) {
        int before = problems.size();
        Map<String, EndpointConfig> endpoints = new LinkedHashMap<>();
        Map<String, Optional<SecretStore.Held>> rows = new HashMap<>();
        recipe.written().forEach((id, written) -> {
            JsonObject values = resolved(id, components.get(written.uri().getScheme()), new JsonObject(written.options()), rows, problems);
            if (values != null) endpoints.put(id, endpoint(id, written.uri().getScheme(), values));
        });
        if (problems.size() > before) return null;
        return new Recipe(recipe.def(), recipe.title(), recipe.flowFile(), Map.copyOf(endpoints), recipe.written(), recipe.listensOn(), recipe.httpPath(),
                recipe.calls(), recipe.dependencies());
    }

    /**
     * Writes the secret uses of each record in {@link #usesToWrite} that this node still runs as installed, unless they are known
     * ({@link DeploymentStore#backfillUses}): the flows it built, each with the names it uses. A record whose write waits for the
     * pool's lock, fails or does not answer within the stop deadline stays for the next tick; a failure is a WARNING once per
     * reason. Under {@link #deploying}.
     */
    private void backfill() {
        for (Map.Entry<String, DeploymentRecord> each : List.copyOf(usesToWrite.entrySet())) {
            String name = each.getKey();
            Deployed d = deployed.get(name);
            if (d == null || !each.getValue().equals(d.record()) || d.pkg().state() == DeployedPackage.State.FAILED) {
                usesToWrite.remove(name);
                unwrittenUses.remove(name);
                continue;
            }
            Future<Boolean> written = bounded(records.backfillUses(name, d.record().content(), uses(d.flows())), "the write of package '" + name + "''s secret uses");
            written.otherwiseEmpty().await();
            if (written.succeeded()) {
                if (written.result()) {
                    usesToWrite.remove(name);
                    unwrittenUses.remove(name);
                }
                continue;
            }
            String why = written.cause() instanceof SecretUsesRefused refused ? refused.problems().toString() : reason(written.cause());
            if (!why.equals(unwrittenUses.put(name, why))) {
                log(System.Logger.Level.WARNING, "package '" + name + "': the record of the secrets its flows use could not be written; every tick "
                        + "tries again: " + why, written.cause());
            }
        }
    }

    /**
     * Ends every mark of the pool whose flow has no work row left ({@link DeploymentStore#endMarks}), within the stop deadline; a
     * failure is a WARNING, logged once per reason, and the next tick tries again.
     */
    private void endMarks() {
        Future<Void> ended = bounded(records.endMarks(), "the end of the pool's marks");
        ended.otherwiseEmpty().await();
        if (ended.succeeded()) {
            unended = null;
            return;
        }
        String why = reason(ended.cause());
        if (!why.equals(unended)) log(System.Logger.Level.WARNING, "the pool's marks could not be ended; every tick tries again: " + why, ended.cause());
        unended = why;
    }

    /**
     * Stops each drain whose flow is done — no mark of the pool names it ({@code marked}) and the work queue holds no item of it —
     * and closes it, then prunes what it read; starts again each drain that did not start, unless its flow is done, and builds
     * the drains of the pool's marks that this node runs none of ({@link #drainMarked}). A queue that cannot answer leaves the
     * drain as it is until the next tick.
     */
    private void settleDrains(Snapshot pool) {
        Set<String> held = pool.marks().keySet();
        List<Flow> done = new ArrayList<>();
        for (Flow f : List.copyOf(draining.values())) {
            if (done(f, held)) done.add(draining.remove(f.id()));
        }
        retire(done, "its drain ended");
        List<Flow> again = new ArrayList<>();
        for (Flow f : List.copyOf(undrained.values())) {
            if (done(f, held)) done.add(undrained.remove(f.id()));
            else again.add(f);
        }
        startDrains(again);
        drainMarked(pool.marks());
        Set<String> names = new HashSet<>();
        done.forEach(f -> {
            names.add(f.flow().pkg());
            names.addAll(f.recipe().dependencies().dirs().keySet());
        });
        names.forEach(this::pruneLeft);
    }

    /** Whether the drain of {@code f} is done: no mark of {@code marked} names the flow and the work queue holds no item of it. */
    private boolean done(Flow f, Set<String> marked) {
        if (marked.contains(f.id())) return false;
        Future<Boolean> items = bounded(queue.hasItems(f.id()), "the work queue's answer for flow '" + f.id() + "'");
        return Boolean.FALSE.equals(items.otherwiseEmpty().await());
    }

    /**
     * Starts a drain for each of {@code retired}, at-least-once flows this node stopped: the flow built again from the directory it
     * was built from, with its stamps, its endpoints' written references resolved anew and no consumer ({@link #rebuild}), and its
     * worker started. One that does not build or start is a WARNING and is tried again at every tick ({@link #undrained}).
     */
    private void startDrains(List<Flow> retired) {
        for (Flow f : retired) {
            List<String> problems = new ArrayList<>();
            Recipe fresh = resolvedAnew(f.recipe(), problems);
            Flow drain = fresh == null ? null : rebuild(f, fresh, config.dataDir().resolve("packages").resolve(f.flow().pkg()), problems, null);
            try {
                if (drain == null) throw new IllegalStateException(problems.getFirst());
                drain.worker().start();
                draining.put(f.id(), drain);
                undrained.remove(f.id());
            } catch (RuntimeException failed) {
                if (drain != null) dropBuilt(drain);
                if (undrained.put(f.id(), f) == null) {
                    log(System.Logger.Level.WARNING, "flow '" + f.id() + "' is retired, but its drain did not start; every tick tries again: " + reason(failed), failed);
                }
            }
        }
    }

    /**
     * Builds a drain from its mark ({@link #drainOf}) for each flow of {@code marks} — the pool's marks, each with the copy of the
     * record its flow ran under — that this node runs no drain of, has no drain to start again of, and does not run at-least-once
     * itself, unless the work queue answers that it holds no item of the flow. One that does not build or start is a WARNING once
     * per reason, listed UNDRAINED ({@link #unbuilt}), and every tick tries again; once a fetch of this pass could not reach the
     * git host, the pass fetches nothing more. Under {@link #deploying}.
     */
    private void drainMarked(SortedMap<String, DeploymentRecord> marks) {
        unbuilt.keySet().retainAll(marks.keySet());
        try {
            for (Map.Entry<String, DeploymentRecord> mark : marks.entrySet()) {
                String id = mark.getKey();
                if (draining.containsKey(id) || undrained.containsKey(id) || runsAtLeastOnce(id)
                        || Boolean.FALSE.equals(bounded(queue.hasItems(id), "the work queue's answer for flow '" + id + "'").otherwiseEmpty().await())) {
                    unbuilt.remove(id);
                    continue;
                }
                try {
                    draining.put(id, drainOf(id, mark.getValue(), null));
                    unbuilt.remove(id);
                } catch (DeployRefusedException refused) {
                    unbuilt(id, String.join("; ", scrubber().texts(Stream.concat(Stream.of(refused.error()), refused.problems().stream()).toList())), refused);
                } catch (IOException | RuntimeException failed) {
                    unbuilt(id, reason(failed), failed);
                }
            }
        } finally {
            unreachable = null;
        }
    }

    /** Lists {@code id} UNDRAINED for {@code why}, a WARNING when that is a new reason. */
    private void unbuilt(String id, String why, Throwable failed) {
        if (!why.equals(unbuilt.put(id, why))) {
            log(System.Logger.Level.WARNING, "flow '" + id + "' is retired, but its drain did not start; every tick tries again: " + why, failed);
        }
    }

    /** Whether this node runs the flow {@code id} at-least-once, as a deploy or an install listed it: its own worker runs its items. */
    private boolean runsAtLeastOnce(String id) {
        return deployed.values().stream().flatMap(d -> d.flows().stream()).anyMatch(f -> f.id().equals(id) && f.runs() && AT_LEAST_ONCE.equals(f.flow().delivery()));
    }

    /**
     * The drain of the flow {@code id} built from {@code copy}, the record its mark keeps, its worker started. The copy is installed
     * as a restore installs a record: {@code packages/<name>/<content hex>/} is used when it holds the copy's content; else the
     * commit is read from the git cache, fetched when the cache lacks it, written into {@code .incoming}, its content checked
     * against the copy's and moved there. The package is checked as a restore checks it, its pins read the same way, but no
     * consumer is asked where it listens or what it serves: a drain has none. Only the flow is built — delivery, worker, no
     * consumer — stamped with the copy's version and commit. Built by an install ({@code opening} given), its worker starts shut,
     * under the fence of its flow's gate there. Whatever refuses it stops what it built and deletes what it wrote that the node
     * does not keep.
     *
     * @throws DeployRefusedException the commit cannot be read, its content is not the copy's, or the package or the flow does not
     *                                check or build
     * @throws IOException            the data directory cannot be written
     * @throws IllegalStateException  the commit holds no at-least-once flow of the id
     */
    private Flow drainOf(String id, DeploymentRecord copy, @Nullable Opening opening) throws DeployRefusedException, IOException {
        GitCache cache = git.orElseThrow(() -> refused(Kind.FAILED, RefusalCode.NO_GIT_BASE, "the node has no RAIL8_GIT_BASE: it reads no commit", Map.of()));
        String name = copy.name();
        String hex = hex(copy.content());
        Path dir = config.dataDir().resolve("packages").resolve(name).resolve(hex);
        List<Path> written = new ArrayList<>();   // what this build wrote that the node does not keep: a refusal deletes it
        List<Flow> built = new ArrayList<>();
        Path folder = null;
        boolean started = false;
        try (PackageRepositories repos = fetching(cache.open())) {
            Commits commits = (repository, commit) -> restored(cache, repos, repository, commit);
            if (!holds(dir, copy.content())) {
                Commit commit;
                try {
                    commit = commits.read(copy.repository(), copy.commit());
                } catch (GitFailure failed) {
                    throw refused(Kind.FAILED, code(failed), failed.getMessage(), Map.of());
                }
                folder = checkout(commit, "");
                String content = Package.content(folder);
                if (!content.equals(copy.content())) {
                    throw refused(Kind.FAILED, RefusalCode.CONTENT_MISMATCH, copy.repository() + " at " + copy.commit() + " holds the content " + content
                            + ", its mark " + copy.content() + ": the node reads another RAIL8_GIT_BASE or RAIL8_GIT_PATH than the deploy did",
                            Map.of("repository", copy.repository(), "commit", copy.commit()));
                }
                if (!keeps(name, hex)) written.add(dir);
                deleteTree(dir);   // what an earlier node left there is replaced, never merged
                Files.createDirectories(dir.getParent());
                Files.move(folder, dir, StandardCopyOption.ATOMIC_MOVE);
                folder = null;
            }
            Package pkg = load(name, dir);
            Checked checked = check(name, pkg, dir, List.of(), List.of(), commits, written, Optional.empty(), true, false);
            String local = id.substring(name.length() + 1);
            FlowDefinition def = checked.flows().get(local);
            if (def == null || !AT_LEAST_ONCE.equals(def.deliveryMode())) {
                throw new IllegalStateException(copy.repository() + " at " + copy.commit() + " runs no at-least-once flow '" + local + "'");
            }
            Checked one = new Checked(checked.schemes(), checked.configs(), checked.resolved(), Map.of(local, def), checked.leaving(), checked.listening(),
                    checked.paths(), checked.calls(), checked.dependencies(), checked.configuration());
            List<String> problems = build(name, Optional.of(copy.commit()), copy.version(), hex, pkg, dir, one, built, opening);
            if (!problems.isEmpty()) throw invalid(name, problems);
            Flow drain = built.getFirst();
            drain.worker().start();
            started = true;
            return drain;
        } finally {
            tickFetch = null;
            if (!started) {
                Future.join(built.stream().map(Deployments::dropBuilt).toList()).await();   // each never fails
                for (Path w : written) quietly("the directory " + w + " a drain's build wrote could not be deleted", () -> deleteWritten(w));
            }
            Path left = folder;   // moved by now, unless the copy was refused
            if (left != null) quietly("the folder " + left.getFileName() + " of .incoming could not be deleted", () -> deleteTree(left));
        }
    }

    /**
     * Brings this node's listing to {@code pool}, under the deploy lock, unless it is there: the generation it applied last and
     * nothing {@link #behind}. First every package deployed from git that no record names any more is undeployed here
     * ({@link #undeployed}); then each record this node does not run as recorded — its package not listed, listed
     * {@link DeployedPackage.State#FAILED}, or installed from another record — is installed ({@link #restore(DeploymentRecord)}),
     * and each one refused is tried once more at the end, after the others are in. Once every fetch of the pass has been tried,
     * each call of a running flow that no running flow serves is a WARNING. What the pass pins is never pruned while it runs; once a
     * fetch of it cannot reach the git host, it fetches nothing more ({@link #unreachable}).
     */
    private void reconcile(Snapshot pool) throws IOException {
        if (pool.generation() == applied && behind.isEmpty()) return;
        Files.createDirectories(incomingDir());
        restoringRows = pool.records();
        restoringMarks = pool.marks();
        try {
            Set<String> named = new HashSet<>();
            pool.records().forEach(r -> named.add(r.name()));
            for (Deployed d : List.copyOf(deployed.values())) {
                if (d.record() == null || named.contains(d.pkg().name())) continue;   // a deploy with no origin is this node's own
                undeployed(d, d.flows().stream().filter(Flow::runs).toList(), "its package was undeployed in the pool");
            }
            List<DeploymentRecord> refused = new ArrayList<>();
            for (DeploymentRecord r : pool.records()) {
                Deployed d = deployed.get(r.name());
                if (d != null && r.equals(d.record()) && d.pkg().state() != DeployedPackage.State.FAILED) behind.remove(r.name());
                else if (!restore(r)) refused.add(r);
            }
            for (DeploymentRecord r : refused) restore(r);   // one refused for what a record installed after it ran
            warnUnserved((f, a) -> true);   // once every package is in: a callee installed after its caller is no false warning
            applied = pool.generation();
        } finally {
            restoringRows = List.of();
            restoringMarks = Map.of();
            unreachable = null;
        }
    }

    /**
     * The {@code deployments} check of the node's {@code /health}: DEGRADED while a package or a flow is listed FAILED or a
     * flow's consumer waits for its next attempt, UP otherwise. It is never DOWN: what one package cannot run is that
     * package's problem, and the node and its other packages keep running. The detail names each FAILED package and flow,
     * then each RESTARTING flow with its failures in a row and when the next attempt is due, never the cause; the wire
     * shows the status only.
     */
    public Health health() {
        List<String> failed = new ArrayList<>();
        packages().stream().filter(p -> p.state() == DeployedPackage.State.FAILED).forEach(p -> failed.add("package " + p.name()));
        flows().stream().filter(f -> f.state() == DeployedFlow.State.FAILED).forEach(f -> failed.add("flow " + f.id()));
        List<String> waiting = restarting().entrySet().stream()
                .map(e -> "flow " + e.getKey() + " (failure " + e.getValue().failures() + ", next attempt at " + e.getValue().next() + ")").toList();
        List<String> lagging = new ArrayList<>();
        String notRead = unread;
        if (notRead != null) lagging.add("the pool's records could not be read: " + notRead);
        String notReconciled = unreconciled;
        if (notReconciled != null) lagging.add("the last tick could not bring this node to the pool's records: " + notReconciled);
        behind.forEach((name, why) -> {
            if (runs(name)) lagging.add("package " + name + " runs version " + deployed.get(name).pkg().version() + ": " + why);
        });
        List<String> detail = new ArrayList<>();
        if (!failed.isEmpty()) detail.add("FAILED: " + String.join(", ", failed));
        Set<String> notDrained = new TreeSet<>(undrained.keySet());
        notDrained.addAll(unbuilt.keySet());
        if (!notDrained.isEmpty()) detail.add("UNDRAINED: " + String.join(", ", notDrained.stream().map(id -> "flow " + id).toList()));
        if (!waiting.isEmpty()) detail.add("RESTARTING: " + String.join(", ", waiting));
        if (!lagging.isEmpty()) detail.add("BEHIND: " + String.join(", ", lagging));
        return detail.isEmpty() ? Health.up() : Health.degraded(String.join("; ", detail));
    }

    /**
     * What the pool runs and what each node of it runs ({@link DeploymentStore#listings}), read within the stop deadline. Blocking:
     * on a virtual thread.
     *
     * @throws DeployRefusedException {@link Kind#FAILED} when the store fails, the pool holding more than
     *                                {@link DeploymentStore#LISTINGS_MAX} rows and records together among the reasons, or does not
     *                                answer within the stop deadline
     */
    public Listings listings() throws DeployRefusedException {
        Future<Listings> read = bounded(records.listings(), "the read of what each node runs");
        read.otherwiseEmpty().await();
        if (read.failed()) throw refused(Kind.FAILED, RefusalCode.LISTINGS_UNREADABLE, "what each node runs could not be read: " + reason(read.cause()), Map.of());
        return read.result();
    }

    /**
     * Writes the rows of what this node runs ({@link #rows}) as the node's epoch ({@link DeploymentStore#writeListing}), unless they
     * are the rows the last write wrote; nothing once {@link #close} began. One write at a time: each takes the listing once it
     * holds {@link #listing}, so a later write carries a later listing. A write that did not answer within the stop deadline may
     * still run in the store: no other starts until it ended, so it never lands after a later one. A write that fails, is refused
     * (the node's lease ended or a newer incarnation of it joined), does not answer within the stop deadline or waits for one that
     * did not, or whose bound the node's timer refuses to arm, is a WARNING once per reason, and the next one writes again. Called
     * once the node's lock and the pool's are free: after a restore, a deploy, an undeploy and a tick. Never throws.
     */
    private void writeListing() {
        if (closing) return;
        listing.lock();
        try {
            List<NodePackage> rows = rows();
            if (rows.equals(listed)) return;
            listed = null;
            Throwable cause = null;
            String why;
            if (!writing.isComplete()) {
                why = "the write before it, which did not answer within the stop deadline, has not ended";
            } else {
                Future<Boolean> written;
                try {
                    writing = records.writeListing(config.nodeId(), epoch, rows);
                    written = bounded(writing, "the write of what this node runs");
                } catch (RuntimeException refused) {   // the write, or its bound, threw: not waited for, and due at the next tick
                    written = Future.failedFuture(refused);
                }
                written.otherwiseEmpty().await();
                cause = written.cause();
                why = written.failed() ? reason(cause)
                        : written.result() ? null : "the pool's membership holds no lease of this node at epoch " + epoch;
            }
            if (why == null) {
                listed = rows;
                unlisted = null;
                return;
            }
            if (!why.equals(unlisted)) {
                log(System.Logger.Level.WARNING, "what this node runs could not be written; its next deploy, undeploy or tick writes again: " + why, cause);
            }
            unlisted = why;
        } finally {
            listing.unlock();
        }
    }

    /**
     * The rows of what this node runs: each package it lists with a repository and a commit, by name, with its state and why the
     * last install of its record here was refused ({@link #behind}), at most {@link DeploymentStore#BEHIND_LINES} lines of at
     * most {@link DeploymentStore#BEHIND_LINE_MAX} code points each. A package deployed with no origin is not among them.
     */
    private List<NodePackage> rows() {
        List<NodePackage> rows = new ArrayList<>();
        for (Deployed d : deployed.values()) {
            DeployedPackage p = d.pkg();
            if (p.repository().isEmpty() || p.commit().isEmpty()) continue;
            List<String> why = behind.getOrDefault(p.name(), List.of()).stream().limit(DeploymentStore.BEHIND_LINES)
                    .map(line -> line.codePointCount(0, line.length()) <= DeploymentStore.BEHIND_LINE_MAX ? line
                            : line.substring(0, line.offsetByCodePoints(0, DeploymentStore.BEHIND_LINE_MAX)))
                    .toList();
            rows.add(new NodePackage(p.name(), p.version(), p.repository().get(), p.commit().get(), p.deployedAt(), p.state(), why));
        }
        return rows;
    }

    /**
     * {@code repos}, kept as {@link #tickFetch} while a tick runs so that {@link #close} can abort its fetch; aborted at once when a
     * close began before it was kept.
     */
    private PackageRepositories fetching(PackageRepositories repos) {
        if (!following) return repos;
        tickFetch = repos;
        if (closing) repos.abort();   // a close that read tickFetch before it was set aborted nothing
        return repos;
    }

    /**
     * One record of {@link #reconcile}: installed — true — or, refused, {@link #behind} with its problems: a package that ran
     * runs on as it did, one that did not is listed FAILED; either is an ERROR log once per new reason. Only an IOException of the
     * data directory throws.
     */
    private boolean restore(DeploymentRecord row) throws IOException {
        Path folder = null;
        try {
            GitCache cache = git.orElseThrow(() -> refused(Kind.FAILED, RefusalCode.NO_GIT_BASE, "the node has no RAIL8_GIT_BASE: it reads no commit", Map.of()));
            try (PackageRepositories repos = fetching(cache.open())) {
                Commits commits = (repository, commit) -> restored(cache, repos, repository, commit);
                Commit commit;
                try {
                    commit = commits.read(row.repository(), row.commit());
                } catch (GitFailure failed) {
                    throw refused(Kind.FAILED, code(failed), failed.getMessage(), Map.of());
                }
                folder = checkout(commit, "");
                String content = Package.content(folder);
                if (!content.equals(row.content())) {   // other files under the record's commit: nothing of them runs
                    throw refused(Kind.FAILED, RefusalCode.CONTENT_MISMATCH, row.repository() + " at " + row.commit() + " holds the content " + content
                            + ", its record " + row.content() + ": the node reads another RAIL8_GIT_BASE or RAIL8_GIT_PATH than the deploy did",
                            Map.of("repository", row.repository(), "commit", row.commit()));
                }
                install(row.name(), Optional.of(new Origin(row.repository(), row.commit(), null, null, null, null)), folder, hex(content), commits, repos, row, false, false);
                behind.remove(row.name());
                usesToWrite.put(row.name(), row);
                return true;
            }
        } catch (DeployRefusedException refused) {
            List<String> problems = scrubber().texts(Stream.concat(Stream.of(refused.error()), refused.problems().stream()).toList());
            boolean runs = runs(row.name());
            if (!problems.equals(behind.put(row.name(), problems))) {
                log(System.Logger.Level.ERROR, "package '" + row.name() + "' (" + row.repository() + " at " + row.commit() + ") could not be installed; "
                        + (runs ? "version " + deployed.get(row.name()).pkg().version() + " runs on" : "it is listed FAILED") + ", and every tick tries it again: "
                        + problems);
            }
            if (runs) return false;
            deployed.put(row.name(), new Deployed(new DeployedPackage(row.name(), Optional.empty(), row.version(), Optional.of(row.repository()), Optional.of(row.commit()), List.of(),
                    row.deployedAt(), List.of(), List.of(), List.of(), DeployedPackage.State.FAILED, problems, null, List.of()), List.of(), Map.of(), null,
                    row.dependencies(), row));
            return false;
        } finally {
            tickFetch = null;
            Path left = folder;   // moved into packages/ by now, unless the package was refused or a kept directory served
            if (left != null) quietly("the folder " + left.getFileName() + " of .incoming could not be deleted", () -> deleteTree(left));
        }
    }

    /**
     * A commit a restore reads: from the cache, fetched through {@code repos} when the cache lacks it — unless a fetch of this
     * restore could not reach the git host already ({@link #unreachable}): then one the cache lacks fails at once with that reason.
     * A fetch that fails because the transport failed or timed out sets it.
     */
    private Commit restored(GitCache cache, PackageRepositories repos, String repository, String commit) throws GitFailure {
        if (unreachable != null) {
            try (PackageRepositories cached = cache.cached(unreachable)) {
                return cached.recorded(repository, commit);
            }
        }
        try {
            return repos.recorded(repository, commit);
        } catch (GitFailure failed) {
            if (failed.reason() == GitFailure.Reason.TRANSPORT_FAILED || failed.reason() == GitFailure.Reason.TIMED_OUT) unreachable = failed.reason();
            throw failed;
        }
    }

    // --- one deploy, under the lock

    /**
     * Moves the folder in place (or reuses a kept directory that holds what was written into it), resolves the dependencies,
     * checks, builds and classifies — a check stops here, stops what it built and deletes what it wrote — then installs in this
     * order, so that no flow it brings takes a message, claims a work row, takes a hand-off or polls before its record is written:
     * <ol>
     *     <li>prepare: the drains the version needs are built from what their marks copy ({@link #drainFor});</li>
     *     <li>close: the consumers of the flows it replaces or removes stop ({@link #closeWaysIn}); their workers, their deliveries
     *     and the drains of flows it brings back go on;</li>
     *     <li>start shut: every consumer and worker it brings starts behind its gate ({@link Opening}), each consumer reached by an
     *     activation from now on ({@link #pending});</li>
     *     <li>commit: a deploy from git saves the package's record;</li>
     *     <li>open, flow by flow ({@link #opened});</li>
     *     <li>publish the listing;</li>
     *     <li>retire what it replaced, waited for within the stop deadline ({@link #retireWithin}), and prune.</li>
     * </ol>
     * A start that fails, a record known not written and a record whose write's answer is lost refuse it before anything opens:
     * every flow and drain it built stops, and the ways in it closed open again with nothing rebuilt ({@link #refusal}). Whatever
     * refuses it stops what it built and deletes what it wrote, unchecked failures included. It writes {@code deployed} once: the
     * new version once it opened, or — thrown once it closed ways in — the version before with each closed flow that did not open
     * again listed FAILED ({@link #afterFailure}); {@code deployed.get(name)} is {@code running} until then. A package listed
     * {@link DeployedPackage.State#FAILED} runs nothing: a deploy over it is a first deploy. Once the record is written nothing
     * undoes the install or throws past it.
     *
     * <p>{@code folder} holds the package's files in {@code .incoming}: the install moves it under {@code packages/<name>/<hex>/},
     * {@code hex} the hex of its content digest, or leaves it to the caller to delete. {@code origin} is the repository and commit the
     * folder was written from, named by the record and the listing; empty for a deploy with no origin, which writes no record.
     * {@code commits} reads the commits the dependencies' pins name: a deploy's checks reachability, a restore's reads the cache
     * first; null for a deploy with no origin, which fetches nothing. {@code fetching} is the git session {@code commits} reads
     * through, closed once the pins are read so its deadline bounds the fetches only; null when nothing is fetched. {@code restoring} is null for a deploy; for a restore
     * ({@link #restore}) it is the package's record, and the install runs in restore mode: no record is written,
     * {@code deployedAt} is the record's; over a running package a flow that does not start refuses it as it refuses a deploy, and
     * onto nothing such a flow is stopped, closed and listed {@link DeployedFlow.State#FAILED} while the others run — the
     * package is installed all the same. {@code submitted} is false for a restore, a follow and a dependency {@code rail8 test}
     * deploys: a system file of such a package is not a problem.
     */
    private DeployResult install(String name, Optional<Origin> origin, Path folder, String hex, Commits commits, PackageRepositories fetching,
                                 DeploymentRecord restoring, boolean check, boolean submitted) throws DeployRefusedException, IOException {
        Deployed listed = deployed.get(name);
        Deployed running = listed == null || listed.pkg().state() == DeployedPackage.State.FAILED ? null : listed;   // a FAILED package runs nothing
        List<Flow> before = running == null ? List.of() : running.flows();
        List<DeployedPackage.PackageFile> writtenInto = running == null ? null : running.kept().get(hex);   // null: no kept directory
        Path packageDir = config.dataDir().resolve("packages").resolve(name);
        Path dir = packageDir.resolve(hex);
        Files.createDirectories(packageDir);
        List<Path> written = new ArrayList<>();   // what this deploy wrote: a refusal deletes it
        List<Flow> built = new ArrayList<>();     // every flow built and neither run nor closed yet: a refusal stops and closes them
        List<Flow> closed = List.of();            // the running flows whose ways in the install closed: a refusal opens them again
        List<Flow> again = new ArrayList<>();     // of those, the ones a refusal opened again
        AtomicBoolean reopened = new AtomicBoolean();   // whether a refusal opened them again already
        List<Flow> revived = new ArrayList<>();   // the drains of flows this version runs at-least-once again: they retire once it opens
        List<Flow> drains = new ArrayList<>();    // the drains of the flows this version no longer runs at-least-once, started shut
        List<Flow> opens = List.of();             // what the install opens once its record is written
        List<Flow> pended = new ArrayList<>();    // what an activation reaches before the listing: settled however the install ends
        Opening opening = new Opening();          // the gates of the flows it brings, each shut until it opens
        Deployed next;
        DeployResult result;
        try {
            if (writtenInto == null || !holds(dir, writtenInto)) {   // a kept directory is reused only as it was written
                // a kept directory written afresh stays whatever happens: it runs or ran; so does a pinned one, a record pins it,
                // and one a listed flow reads as a dependency
                if (writtenInto == null && !pinned(name).contains(hex) && !read(name).contains(hex)) written.add(dir);
                deleteTree(dir);   // what an earlier node left there, or a kept directory's changed files, is replaced, never merged
                Files.move(folder, dir, StandardCopyOption.ATOMIC_MOVE);
            }
            Package pkg = load(name, dir);
            // only a deploy of a commit checks the environment and the pool's senders; a restore and a follow install what it checked,
            // and a deploy of a folder (rail8 test) writes no record, so it records no use
            Optional<NamedChecks.Pooled> pooled = restoring == null && origin.isPresent() ? Optional.of(pooled()) : Optional.empty();
            Checked checked = check(name, pkg, dir, before, List.of(), commits, written, pooled, false, submitted);
            if (fetching != null) fetching.close();   // every pin is read: the fetches' deadline ends before a flow starts
            String version = pkg.manifest().getString("version");
            Optional<String> commit = origin.map(Origin::commit);
            List<String> problems = build(name, commit, version, hex, pkg, dir, checked, built, opening);

            Map<String, Flow> gone = new LinkedHashMap<>();   // by id: the flows listed that the new version has not classified yet
            before.forEach(f -> gone.put(f.id(), f));
            List<Flow> now = new ArrayList<>();        // the package's flows once deployed
            List<Flow> retiring = new ArrayList<>();   // the running flows changed or removed: closed, then retired once the others open
            List<Flow> spare = new ArrayList<>();      // the new builds of unchanged flows: closed, never run
            List<String> added = new ArrayList<>();
            List<String> swapped = new ArrayList<>();
            for (Iterator<Flow> it = built.iterator(); it.hasNext(); ) {
                Flow f = it.next();
                Flow old = gone.remove(f.id());
                boolean runs = old != null && old.runs();   // a FAILED flow counts as added: nothing of it runs to stop
                if (runs && old.flow().hash().equals(f.flow().hash()) && endpointValues(old.recipe()).equals(endpointValues(f.recipe()))) {
                    it.remove();
                    spare.add(f);
                    now.add(old);
                } else if (runs) {
                    swapped.add(f.id());
                    retiring.add(old);
                } else {
                    added.add(f.id());
                }
            }
            gone.values().stream().filter(Flow::runs).forEach(retiring::add);   // removed: a FAILED one has nothing to stop
            discard(List.of(), spare);
            List<Flow> starting = consumers(built, problems, opening, true);   // added and changed, each with its consumer, none started
            if (!problems.isEmpty()) throw invalid(name, problems);
            now.addAll(starting);
            now.sort(Comparator.comparing(Flow::id));
            Instant deployedAt = restoring == null ? clock.instant() : restoring.deployedAt();
            DeployedPackage deployedPackage = new DeployedPackage(name, Optional.of(pkg.title()), version, origin.map(Origin::repository), commit, now.stream().map(Flow::id).toList(),
                    deployedAt, files(dir), pkg.folders(), pkg.artifacts(), DeployedPackage.State.RUNNING, List.of(), Package.content(dir),
                    checked.dependencies().listed());
            List<DeploymentRecord.Pin> pins = checked.dependencies().pins();
            if (check) {   // a check ends here: what it built stops and closes, what it wrote goes, and nothing that runs changed
                Throwable unstopped = discard(List.of(), built);
                if (unstopped != null) log(System.Logger.Level.WARNING, "package '" + name + "': a flow its check built did not stop cleanly: " + unstopped, unstopped);
                built.clear();
                for (Path p : written) quietly("package '" + name + "': the directory " + p.getFileName() + " its check wrote could not be deleted", () -> deleteWritten(p));
                quietly("package '" + name + "': its directory could not be deleted after its check", () -> deleteIfEmpty(packageDir));
                return new DeployResult(deployedPackage, added, swapped, List.copyOf(gone.keySet()), origin.map(Origin::replaces), List.of());
            }
            for (Flow f : now) {   // a drain of a flow this version runs at-least-once again drains on until that flow opens
                Flow drain = AT_LEAST_ONCE.equals(f.flow().delivery()) ? draining.remove(f.id()) : null;
                if (drain != null) revived.add(drain);
            }
            built.clear();
            built.addAll(starting);   // from here on a refusal stops their consumers too
            for (Flow f : retiring) {   // the drains this version needs, built from what their marks copy and started shut
                if (!checked.leaving().contains(f.id())) continue;
                Flow drain = drainFor(f, restoring != null, opening);
                if (drain != null) {
                    built.add(drain);
                    drains.add(drain);
                }
            }
            // the close: the ways in of the flows replaced or removed; their workers, and the drains brought back, claim on
            closeWaysIn(retiring);
            closed = retiring;
            if (origin.isEmpty()) {   // only a deploy with no origin, which writes no record, is admitted from the node's memory
                unsaved = Set.copyOf(starting.stream().filter(f -> AT_LEAST_ONCE.equals(f.flow().delivery())).map(Flow::id).toList());
            }
            pending(starting);   // from here on an activation reaches their consumers
            pended.addAll(starting);
            List<Start> started = start(starting, restoring != null, opening);   // shut; a restore tries a consumer that did not start again
            List<Start> failed = started.stream().filter(s -> s.failure() != null).toList();
            if (!failed.isEmpty()) {
                if (restoring == null && running == null) {   // a first deploy: the cleanup stops them all
                    throw refused(Kind.FAILED, RefusalCode.FLOW_DID_NOT_START, problem(failed.getFirst(), "did not start"),
                            Map.of("flow", failed.getFirst().flow().id())).with(cause(failed.getFirst().failure(), now, deployedPackage));
                }
                if (running != null) {
                    throw refusal(Kind.FAILED, RefusalCode.ROLLED_BACK_UNSTARTED, version, "did not start", List.of(), running, closed, started, built, again, reopened);
                }
                unstarted(name, failed, now);   // a restore onto nothing: those are listed FAILED, the others run
                Set<String> ids = new HashSet<>();
                failed.forEach(s -> ids.add(s.flow().id()));
                built.removeIf(f -> ids.contains(f.id()));
            }
            // a restore or a follow installs the record it read; a deploy with no origin has none to write
            DeploymentRecord record = restoring == null && origin.isPresent() ? new DeploymentRecord(name, version, origin.get().repository(),
                    origin.get().commit(), deployedPackage.content(), deployedAt, pins,
                    now.stream().filter(f -> AT_LEAST_ONCE.equals(f.flow().delivery())).map(Flow::id).toList()) : restoring;
            // the listing and the result, built before the record is written: a throw here refuses the install, the pool unmoved
            String previous = null;   // the directory of the last other content the package ran: none on a first deploy
            if (running != null) {
                String current = hex(running.pkg().content());
                previous = hex.equals(current) ? running.previous() : current;
            }
            Map<String, List<DeployedPackage.PackageFile>> kept = new HashMap<>();
            kept.put(hex, deployedPackage.files());
            if (previous != null) kept.put(previous, running.kept().get(previous));
            now.forEach(f -> kept.computeIfAbsent(f.dir(), d -> running.kept().get(d)));   // in use: an old flow's was kept with it
            next = new Deployed(deployedPackage, List.copyOf(now), Map.copyOf(kept), previous, pins, record);
            result = new DeployResult(deployedPackage, added, swapped, List.copyOf(gone.keySet()), origin.map(Origin::replaces), List.of());
            if (restoring == null && origin.isPresent()) {
                // the commit point: the package's record, written while every flow it brings is shut; nothing opens before it
                PoolLock pool = poolLock;
                Origin from = origin.get();
                JsonObject audited = detail(from.repository(), from.commit(), from.author(),
                        new JsonObject().put("expect", from.expect()).put("outcome", "deployed").put("package", name).put("version", version)
                                .put("replaces", from.replaces()));
                Map<String, Map<String, Set<Secret.Kind>>> uses = uses(now);
                DeploymentStore.Configuration configuration = checked.configuration();
                List<Inputs.Placed> held = exclusive(now);
                List<StepLabels> labels = labels(now);
                Future<Long> saved = armedFirst(() -> pool.save(record, uses, configuration, held, labels, from.by(), audited), recordWait(),
                        "the write of the deploy record did not complete within");
                saved.otherwiseEmpty().await();
                List<String> changed = saved.failed() && saved.cause() instanceof SecretUsesRefused refused ? refused.problems()
                        : saved.failed() && saved.cause() instanceof DeploymentStore.ConfigurationChanged moved ? moved.problems() : null;
                if (changed != null) {   // checked again in the record's transaction
                    if (running == null) throw invalid(name, changed);
                    throw refusal(Kind.INVALID, RefusalCode.ROLLED_BACK_UNRECORDED, version, "was not recorded", changed, running, closed, started, built, again, reopened);
                }
                if (saved.failed()) {
                    // the generation this node applied stays behind: its next tick installs whatever the pool holds
                    if (unknown(saved.cause())) {   // nothing prepared opens: the node runs the version before until it follows the record
                        String why = "whether the deploy record was written is unknown: " + reason(saved.cause()) + RUNS_BEFORE;
                        if (running == null) throw refused(Kind.FAILED, RefusalCode.DEPLOY_RECORD_UNKNOWN, why, Map.of());   // the cleanup stops what started
                        throw refusal(Kind.FAILED, RefusalCode.DEPLOY_RECORD_UNKNOWN, version, "may or may not be recorded", List.of(why), running, closed, started,
                                built, again, reopened);
                    }
                    String unrecorded = "the deploy record was not written: " + reason(saved.cause());
                    if (running == null) {   // a first deploy: the cleanup stops the flows that started
                        throw refused(Kind.FAILED, RefusalCode.DEPLOY_UNRECORDED, unrecorded, Map.of());
                    }
                    throw refusal(Kind.FAILED, RefusalCode.ROLLED_BACK_UNRECORDED, version, "was not recorded", List.of(unrecorded), running, closed, started, built,
                            again, reopened);
                }
                applied = saved.result();
                List<String> paused = pool.paused();   // the inputs whose pause the deploy kept, read in its save's own transaction
                result = new DeployResult(result.pkg(), result.added(), result.swapped(), result.removed(), result.replaces(), paused);
            } else {   // a deploy with no origin replaces its flows' labels under the empty commit; a restore adds those its record lacks
                Future<Void> labelled = restoring == null ? records.replaceStepLabels(name, labels(now)) : records.addStepLabels(labels(now));
                labelled.otherwiseEmpty().await();
                if (labelled.failed()) {
                    log(System.Logger.Level.WARNING, "package '" + name + "': the labels of its steps were not written; its history shows them by number: "
                            + reason(labelled.cause()), labelled.cause());
                }
            }
            opens = List.copyOf(built);   // what started, the drains included: the record is written, or the install writes none
        } catch (Throwable failure) {
            unsaved = Set.of();
            cleanUp(failure, () -> {
                Throwable unstopped = discard(List.of(), built);
                built.clear();
                if (unstopped != null) failure.addSuppressed(unstopped);
            });
            List<Flow> toReopen = closed;
            if (!toReopen.isEmpty() && !reopened.get()) cleanUp(failure, () -> again.addAll(reopen(toReopen, new ArrayList<>())));
            revived.forEach(f -> draining.put(f.id(), f));   // never stopped: they drain on
            if (!closed.isEmpty()) deployed.put(name, afterFailure(running, closed, again));   // the one write of a refused deploy
            settled(pended);
            settled(again);
            for (Path p : written) cleanUp(failure, () -> deleteWritten(p));
            cleanUp(failure, () -> deleteIfEmpty(packageDir));   // packages/<name>/ goes with a refused first deploy; an earlier node's leftovers stay
            throw failure;
        }
        // from here on nothing undoes the install, and nothing throws past it
        List<Future<Void>> startedAtOpening = new ArrayList<>(opens.size());
        for (Flow f : opens) startedAtOpening.add(opened(f, opening));   // the opening, flow by flow, before the listing names any of them
        Future.join(startedAtOpening).otherwiseEmpty().await();   // a listener that starts at the opening serves before the deploy answers; one that failed is tried again
        deployed.put(name, next);
        settled(pended);
        settled(opens);
        unsaved = Set.of();
        behind.remove(name);   // what runs is what the deploy recorded, or the record a restore or a tick installed
        next.flows().stream().filter(f -> AT_LEAST_ONCE.equals(f.flow().delivery())).forEach(f -> undrained.remove(f.id()));
        for (Flow d : drains) {
            draining.put(d.id(), d);
            undrained.remove(d.id());
        }
        // the retire: what the opened flows replace stops and closes, the drains brought back and the workers now drained too
        retireWithin(Stream.concat(closed.stream(), revived.stream()).toList(), "the redeploy replaced or removed it");
        try {
            if (restoring == null) {   // its own calls no flow serves, and others' calls to an address the replaced version served
                Set<Calls.Address> left = new HashSet<>();
                before.stream().filter(Flow::runs).forEach(f -> f.recipe().calls().serves().ifPresent(left::add));
                warnUnserved((f, a) -> f.flow().pkg().equals(name) || left.contains(a));
            }
            Set<String> keep = new HashSet<>(next.kept().keySet());
            keep.addAll(pinned(name));
            keep.addAll(read(name));
            prune(name, packageDir, keep);
        } catch (RuntimeException failed) {
            log(System.Logger.Level.WARNING, "package '" + name + "' is installed, but what follows its install failed: " + failed, failed);
        }
        return result;
    }

    /**
     * The flows of a restore that did not start ({@code failed}: a worker's start threw; a consumer that did not start is tried
     * again instead): each is stopped at once and closed ({@link #discard}) and replaced in {@code now} by itself
     * {@link DeployedFlow.State#FAILED} ({@link Flow#failed}: nothing of it runs), with an ERROR log naming it. None of them
     * opened, so none took a message.
     */
    private void unstarted(String name, List<Start> failed, List<Flow> now) {
        Set<String> ids = new HashSet<>();
        for (Start s : failed) {
            ids.add(s.flow().id());
            log(System.Logger.Level.ERROR, "package '" + name + "' is restored, but " + problem(s, "did not start") + "; it is listed FAILED until a "
                    + "deploy of the package starts it");
        }
        discard(List.of(), failed.stream().map(Start::flow).toList());   // never throws; a flow that does not stop cleanly is a WARNING
        now.replaceAll(f -> ids.contains(f.id()) ? f.failed() : f);
    }

    /**
     * Undoes an install refused before or at its commit, or whose commit's answer was lost, and returns the refusal to throw; it
     * writes no listing and no record. Every flow and drain the install built ({@code built}) stops — one whose start completed
     * within the node's stop deadline, the others at once — and closes, and {@code built} is cleared; then the ways in it closed
     * ({@code closed}) open again ({@link #reopen}), added to {@code again}, and {@code reopened} is set. The workers and the
     * deliveries of the flows it replaced never stopped, and nothing of them is built again. The refusal is of {@code kind}:
     * "version {@code version} &lt;why&gt;; &lt;running version&gt; runs again", with "; flows [..] FAILED" naming every flow the
     * package lists FAILED after it, the {@code causes} first among its problems, then a problem line per flow of the install that
     * did not start ({@code phaseB}) and per way in that did not open again, and a stop failure added as suppressed.
     */
    private DeployRefusedException refusal(Kind kind, RefusalCode code, String version, String why, List<String> causes, Deployed running, List<Flow> closed,
                                           List<Start> phaseB, List<Flow> built, List<Flow> again, AtomicBoolean reopened) {
        List<String> problems = new ArrayList<>(causes);
        Set<Flow> ran = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Start s : phaseB) {
            if (s.failure() == null) ran.add(s.flow());
            else problems.add(problem(s, "did not start"));
        }
        Throwable unstopped = discard(built.stream().filter(ran::contains).toList(), built.stream().filter(f -> !ran.contains(f)).toList());
        built.clear();
        reopened.set(true);
        again.addAll(reopen(closed, problems));
        List<String> failed = afterFailure(running, closed, again).flows().stream().filter(f -> !f.runs()).map(Flow::id).sorted().toList();
        DeployRefusedException refusal = new DeployRefusedException(kind, code, "version " + version + " " + why + "; " + running.pkg().version()
                + " runs again" + (failed.isEmpty() ? "" : "; flows " + failed + " FAILED"), Map.of("version", version, "running", running.pkg().version()),
                problems);
        if (unstopped != null) refusal.addSuppressed(unstopped);
        return refusal;
    }

    /**
     * Opens again the ways in of {@code closed}, the running flows whose ways in an install closed and that run on after all: each
     * through a fresh {@link RestartingConsumer} with no first consumer, over the flow's own delivery, beside the worker and the
     * delivery that ran on; nothing of the flow is built again and its directory is not read. Its first attempt is its start, and
     * one that fails is tried again by the restart's rule (the flow listed RESTARTING meanwhile); an exclusive input's generation
     * is of the old revision, granted its place at its next tick. Returns once every start settled, the flows with their fresh
     * consumers; each start that failed is a line added to {@code problems}, "... did not start again: ...; its consumer is tried again". A flow whose consumer does not build again is one line added to {@code problems}, and its worker and delivery
     * stop and close: it is listed FAILED.
     */
    private List<Flow> reopen(List<Flow> closed, List<String> problems) {
        List<Flow> back = consumers(closed, problems, null, false);
        Set<String> ids = new HashSet<>();
        back.forEach(f -> ids.add(f.id()));
        retire(closed.stream().filter(f -> !ids.contains(f.id())).toList(), "its way in could not be opened again after its deploy was refused");
        pending(back);
        List<Future<Void>> starts = new ArrayList<>(back.size());
        for (Flow f : back) {
            starts.add(Future.<Void>future(done -> f.consumer().start().onComplete(done)).onFailure(failed -> f.consumer().retry(failed)));
        }
        Future.join(starts).otherwiseEmpty().await();
        for (int i = 0; i < back.size(); i++) {
            Throwable failed = starts.get(i).cause();
            if (failed != null) problems.add("flow '" + back.get(i).id() + "' did not start again: " + reason(failed) + "; its consumer is tried again");
        }
        return back;
    }

    /**
     * The flow {@code ran} built again — delivery, worker, effective hash; no consumer yet — from the directory it was built from,
     * as {@code recipe} takes it and with its stamps; null when it does not build, one problem line added, its paths from the
     * package root and its dependencies' ({@link #fromRoot}). Its worker claims under {@code opening}'s gate of the flow, or the
     * node's fence when none is given.
     */
    private Flow rebuild(Flow ran, Recipe recipe, Path packageDir, List<String> problems, @Nullable Opening opening) {
        DeployedFlow f = ran.flow();
        Path dir = packageDir.resolve(ran.dir());
        try {
            return flow(builder(f.pkg(), f.packageVersion(), f.commit(), recipe.endpoints()), f.pkg(), f.packageVersion(), f.commit(), ran.dir(),
                    recipe, dir, opening);
        } catch (IOException | RuntimeException refused) {
            problems.add("flow '" + local(f) + "' does not build again: " + fromRoot(reason(refused), dir, ran.recipe().dependencies()));
            return null;
        }
    }

    /**
     * The package as a deploy refused once its install closed the ways in of {@code retired} leaves it listed: {@code running} with each
     * retired flow replaced by the flow of its id in {@code again} (its way in opened again), else by itself {@link DeployedFlow.State#FAILED}
     * ({@link Flow#failed}); every other flow, the record, the kept directories and previous as they are. Pure: {@code deployed}
     * holds {@code running} until {@link #install} writes this.
     */
    private static Deployed afterFailure(Deployed running, List<Flow> retired, List<Flow> again) {
        Map<String, Flow> back = new HashMap<>();
        again.forEach(f -> back.put(f.id(), f));
        return relisted(running, retired.stream().map(f -> back.getOrDefault(f.id(), f.failed())).toList());
    }

    /** {@code d} with each of {@code flows} listed in place of the flow of its id; its record, kept directories and previous as they are. */
    private static Deployed relisted(Deployed d, List<Flow> flows) {
        Map<String, Flow> byId = new HashMap<>();
        flows.forEach(f -> byId.put(f.id(), f));
        return new Deployed(d.pkg(), d.flows().stream().map(f -> byId.getOrDefault(f.id(), f)).toList(), d.kept(), d.previous(), d.pins(), d.record());
    }

    /**
     * A copy of the package folder {@code folder} in a fresh folder of {@code .incoming}, walked without following links: its
     * directories and regular files; anything else (a symbolic link, a device) is {@link Kind#BAD_REQUEST}. The copy is the
     * caller's to move or delete. Whatever stops the copy deletes what it wrote.
     */
    private Path copied(Path folder) throws DeployRefusedException, IOException {
        Path from = folder.toAbsolutePath().normalize();
        return written(Files.createTempDirectory(Files.createDirectories(incomingDir()), "copy-"), into -> {
            List<Path> paths;
            try (Stream<Path> walk = Files.walk(from)) {
                paths = walk.sorted().toList();
            }
            for (Path p : paths) {
                Path target = into.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(target);
                } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    Files.copy(p, target, LinkOption.NOFOLLOW_LINKS);
                } else {
                    throw refused(Kind.BAD_REQUEST, RefusalCode.BAD_REQUEST, "the package folder is refused: '"
                            + from.relativize(p).toString().replace(File.separatorChar, '/') + "' is neither a regular file nor a directory", Map.of());
                }
            }
        });
    }

    /** What one writing step writes into an empty folder. */
    @FunctionalInterface
    private interface Writing {
        void into(Path dir) throws DeployRefusedException, IOException;
    }

    /** {@code dir} once {@code writing} filled it; a writing that throws deletes {@code dir} first. */
    private static Path written(Path dir, Writing writing) throws DeployRefusedException, IOException {
        try {
            writing.into(dir);
            return dir;
        } catch (Throwable failure) {
            cleanUp(failure, () -> deleteTree(dir));
            throw failure;
        }
    }

    /** The package as written; a file that does not parse stops the load, and the 422 names it (package-relative). */
    private static Package load(String name, Path dir) throws DeployRefusedException, IOException {
        try {
            return Package.load(dir);
        } catch (IllegalArgumentException unreadable) {
            throw new DeployRefusedException(Kind.INVALID, RefusalCode.PACKAGE_FOLDER_UNREADABLE, "package '" + name + "' cannot be read",
                    Map.of("package", name), List.of(unreadable.getMessage()));
        }
    }

    /**
     * What is wrong with {@code cfg}, an endpoint's config as written, for an endpoint of {@code direction} ({@code in} or
     * {@code out}) served by {@code component}: each {@code '<pointer>': <message>}, as {@link EndpointUse#check} judges it
     * against the component's forms. A direction the component does not serve is one line saying so.
     */
    private static List<String> refusedBy(Component component, JsonObject cfg, String direction) {
        Forms forms = component.forms();
        Direction d = direction(direction);
        if (!forms.serves(d)) return List.of("the adapter of scheme '" + component.scheme() + "' does not serve the " + direction + " direction");
        List<String> refused = new ArrayList<>();
        for (Settings.Problem p : EndpointUse.check(forms, d, cfg.getMap())) refused.add("'" + p.path() + "': " + p.message());
        return refused;
    }

    /** The direction an endpoint file names, {@code in} or {@code out}. */
    private static Direction direction(String direction) {
        return "in".equals(direction) ? Direction.IN : Direction.OUT;
    }

    /**
     * Every check that needs no component built; all problems at once, as one {@link Kind#INVALID}. Each endpoint's
     * {@code secret://} references are resolved after its schema check, which sees them as written ({@link #resolved}). Of the flows
     * {@code running} (the package's, empty on a first deploy), the at-least-once ones the new version does not run at-least-once
     * — removed, or another delivery mode — are the ones leaving: the deploy drains them. Against the flows the node runs, each flow's consumer is asked where it
     * listens ({@link #listeners}), and each flow which node-local addresses it serves and calls ({@link #links}): one flow per address
     * and no cycle of calls ({@link Calls#check}, against {@link #others}). {@code held} holds the versions an off-node validate
     * holds, empty otherwise; {@code commits} and {@code written} are as {@link #dependencies} takes them. For a {@code drain}, no
     * consumer is asked where it listens or what it serves: a drain has none. A package {@code submitted} — deployed, checked or
     * validated, not installed from a record — is refused for each system file it carries, and for each step's file reference that
     * names a system file of it or of a dependency; a record's install reads no system file, its deploy decided.
     */
    private Checked check(String name, Package pkg, Path dir, List<Flow> running, List<Held> held, Commits commits, List<Path> written,
                          Optional<NamedChecks.Pooled> pooled, boolean drain, boolean submitted) throws DeployRefusedException, IOException {
        List<String> problems = new ArrayList<>(submitted ? pkg.systemFileProblems() : List.of());
        problems.addAll(pkg.problems());
        JsonObject manifest = pkg.manifest();
        if (!name.equals(manifest.getValue("name"))) problems.add("package.yaml names the package '" + manifest.getValue("name") + "', the deploy '" + name + "'");
        Resolved dependencies = dependencies(name, pkg, dir, held, commits, written, submitted, problems);
        Map<String, String> schemes = new LinkedHashMap<>();
        Map<String, JsonObject> configs = new LinkedHashMap<>();
        Map<String, JsonObject> resolved = new LinkedHashMap<>();   // as the build takes them: references resolved, a secret field's checked and kept
        Map<String, Optional<SecretStore.Held>> rows = new HashMap<>();   // each reference's row, read once for the build
        Set<String> outs = new HashSet<>();
        Set<String> ins = new HashSet<>();   // the in endpoints whose component takes their config: the ones asked where they listen
        Map<String, EndpointConfig> callable = new HashMap<>();   // the out endpoints whose component takes their config, as resolved holds them
        pkg.endpoints().forEach((id, endpoint) -> {
            if (!Schemas.ENDPOINT.validate(endpoint).valid()) return;   // what its schema says is listed already; nothing here relies on its shape
            String scheme = endpoint.getString("scheme");
            JsonObject cfg = overlaid(endpoint);
            schemes.put(id, scheme);
            configs.put(id, cfg);
            Component component = components.get(scheme);
            boolean valid = false;
            if (component == null) {
                problems.add("endpoint '" + id + "': no component on this node serves the scheme '" + scheme + "'");
            } else if (!component.forms().serves(direction(endpoint.getString("direction")))) {
                problems.add("endpoint '" + id + "' is " + endpoint.getString("direction") + ": " + refusedBy(component, cfg, endpoint.getString("direction")).getFirst());
            } else {
                List<String> refused = refusedBy(component, cfg, endpoint.getString("direction"));
                for (String p : refused) problems.add("endpoint '" + id + "' config (environment " + config.env() + ") at " + p);
                valid = refused.isEmpty();
            }
            JsonObject values = resolved(id, component, cfg, rows, problems);   // null: a reference did not resolve, its problem is listed
            if (values != null) resolved.put(id, values);
            if ("in".equals(endpoint.getString("direction"))) {
                for (String key : RESERVED) {
                    if (cfg.containsKey(key)) problems.add("endpoint '" + id + "' sets '" + key + "': the deploy sets it on every in endpoint (the flow's qualified id, its maxBodyBytes)");
                }
                if (valid && values != null) ins.add(id);
            } else {
                outs.add(id);   // the schema allows in and out only
                if (valid && values != null) callable.put(id, endpoint(id, scheme, values));
            }
        });
        Map<String, FlowDefinition> flows = new LinkedHashMap<>();
        Map<String, FlowDefinition> named = new LinkedHashMap<>();   // the flows of schemaVersion 2, which name connections
        Map<String, List<String>> feeds = new LinkedHashMap<>();
        pkg.flows().forEach((id, flow) -> {
            if (!Schemas.FLOW.validate(flow).valid()) return;
            FlowDefinition def;
            try {
                def = FlowDefinition.from(map(flow.put("id", name + "/" + id)));
            } catch (RuntimeException refused) {
                problems.add("flow '" + id + "': " + reason(refused));
                return;
            }
            flows.put(id, def);
            problems.addAll(optionProblems(id, def.steps()));
            def.sender().ifPresent(sender -> {   // its sender stands as an in endpoint of its own, named after the flow
                named.put(id, def);
                problems.addAll(NamedChecks.flow(id, def, components));
                JsonObject settings = (JsonObject) json(sender.settings());
                schemes.put(def.fromEndpoint(), sender.adapter());
                configs.put(def.fromEndpoint(), settings);
                resolved.put(def.fromEndpoint(), settings.copy());
                Component component = components.get(sender.adapter());
                if (component != null && component.forms().serves(Direction.IN)) ins.add(def.fromEndpoint());
            });
            feeds.computeIfAbsent(def.fromEndpoint(), endpoint -> new ArrayList<>()).add(id);
            String scheme = schemes.get(def.fromEndpoint());   // none for an endpoint missing or refused, whose lines say so
            if (scheme != null) exchangeProblem(id, def, components.get(scheme)).ifPresent(problems::add);
            if (scheme != null) roundsProblem(id, def, components.get(scheme)).ifPresent(problems::add);
            if (outs.contains(def.fromEndpoint())) {
                problems.add("flow '" + id + "' consumes from endpoint '" + def.fromEndpoint() + "', whose direction is out: a flow's from is an in endpoint");
            }
            String queued = flow.getJsonObject("delivery").getString("queue");   // absent or postgres: the node's work queue
            if (queued != null && !AT_LEAST_ONCE.equals(def.deliveryMode())) {
                problems.add("flow '" + id + "' is " + def.deliveryMode() + " and sets delivery.queue " + queued + ": only an at-least-once flow has a work queue");
            } else if ("kafka".equals(queued)) {
                problems.add("flow '" + id + "' sets delivery.queue kafka: Kafka is an optional add-on, not in this build; omit it or use postgres");
            }
            long durableMax = config.blobs().durableMax();
            if (AT_LEAST_ONCE.equals(def.deliveryMode()) && def.maxBodyBytes() > durableMax) {
                problems.add("flow '" + id + "' is at-least-once with limits.maxBodyBytes " + def.maxBodyBytes() + " above RAIL8_BLOB_DURABLE_MAX " + durableMax + " (D-058)");
            }
        });
        Map<String, EndpointConfig> asked = new TreeMap<>();   // by the local id of the flow each feeds: a pair's line goes on the later one
        feeds.forEach((endpoint, fed) -> {
            if (fed.size() > 1) problems.add("endpoint '" + endpoint + "' is the from endpoint of the flows " + fed + ": an in endpoint feeds one flow");
            if (ins.contains(endpoint) && !drain) asked.put(fed.getFirst(), endpoint(endpoint, schemes.get(endpoint), resolved.get(endpoint)));
        });
        Map<String, InetSocketAddress> listening = listeners(name, asked, flows, problems);
        Map<String, String> paths = paths(name, asked, configs, problems);
        Map<String, Calls.Links> calls = links(flows, asked, callable, problems);
        List<Calls.Node> fresh = new ArrayList<>();
        calls.forEach((id, links) -> fresh.add(new Calls.Node(id, flows.get(id).fromEndpoint(), links)));
        Calls.check(fresh, others(name, held), problems);
        Set<String> stayQueued = new HashSet<>();   // the qualified ids the new version runs at-least-once
        flows.values().forEach(def -> {
            if (AT_LEAST_ONCE.equals(def.deliveryMode())) stayQueued.add(def.id());
        });
        Set<String> unread = new HashSet<>(pkg.flows().keySet());   // the flows the new version names whose yaml did not read: their problems say it all
        unread.removeAll(flows.keySet());
        Set<String> leaving = new HashSet<>();   // their drains run what the work queue holds of them
        for (Flow f : running) {
            if (AT_LEAST_ONCE.equals(f.flow().delivery()) && !stayQueued.contains(f.id()) && !unread.contains(local(f.flow()))) leaving.add(f.id());
        }
        DeploymentStore.Configuration configuration = NamedChecks.check(name, named, components, config.secrets(), pooled, problems);
        if (!problems.isEmpty()) throw invalid(name, problems);
        return new Checked(schemes, configs, resolved, flows, Set.copyOf(leaving), Map.copyOf(listening), Map.copyOf(paths), Map.copyOf(calls),
                dependencies, configuration);
    }

    /**
     * The package's dependencies resolved, every problem one line added to {@code problems} (a line {@code pkg}'s own problems hold
     * already is not added again). Each entry of its {@code package.lock} is resolved to a directory that holds the content the entry
     * pins ({@link #located}), and so is each entry of that version's own lock, to the closure, which holds at most
     * {@value #MAX_CLOSURE} packages; a name met again on the way is a cycle ({@code dependency cycle: a -> b -> a}). Then each
     * step's {@code stylesheet} or {@code schema} naming a resolved direct dependency, {@code <dep>:<path>}, must be a file of it;
     * for a package {@code submitted}, no such reference, nor a path from the package root, may name a system file
     * ({@code Package.systemFiles}). {@code held} are the versions an off-node validate holds; {@code commits} reads the commits the pins name, null when nothing is
     * fetched; every directory this resolution writes that the node did not keep goes on {@code written}.
     *
     * @throws IOException a directory of the node cannot be read or written
     */
    private Resolved dependencies(String name, Package pkg, Path dir, List<Held> held, Commits commits, List<Path> written, boolean submitted,
                                  List<String> problems) throws IOException {
        Set<String> lines = new LinkedHashSet<>();
        Map<DeploymentRecord.Pin, Path> closure = new LinkedHashMap<>();   // each pin to its directory, in the order resolved
        Map<Path, Set<Path>> systemFiles = new HashMap<>();   // each resolved directory to its system files, absolute
        Set<DeploymentRecord.Pin> direct = new HashSet<>();
        Map<String, Path> dirs = new LinkedHashMap<>();
        Map<String, String> versions = new LinkedHashMap<>();
        List<String> path = new ArrayList<>(List.of(name));
        resolve(pkg.lock(), path, held, commits, written, closure, direct, systemFiles, lines);
        systemFiles.put(dir, absolute(dir, pkg.systemFiles()));
        for (DeploymentRecord.Pin p : direct) {
            dirs.put(p.name(), closure.get(p));
            versions.put(p.name(), p.version());
        }
        pkg.flows().forEach((id, flow) -> {
            if (!Schemas.FLOW.validate(flow).valid()) return;   // its schema problems are listed
            for (Package.WrittenStep step : Package.writtenSteps(flow)) {
                JsonObject entry = step.entry();
                for (String key : List.of("stylesheet", "schema")) {
                    if (!(entry.getValue(key) instanceof String reference)) continue;
                    Optional<String> dep = Package.dependencyOf(reference);
                    Path root = dep.isPresent() ? dirs.get(dep.get()) : dir;   // null: a dependency not resolved
                    if (root == null) continue;
                    Path file = root.resolve(dep.isPresent() ? reference.substring(dep.get().length() + 1) : reference).normalize();
                    String where = dir.relativize(pkg.flowFile(id)).toString().replace(File.separatorChar, '/') + ": flow '" + id + "' "
                            + step.label() + " " + key + " '" + reference + "'";
                    if (dep.isPresent() && !Files.isRegularFile(file)) {
                        lines.add(where + " does not exist in " + dep.get() + "@" + versions.get(dep.get()));
                    } else if (submitted && systemFiles.getOrDefault(root, Set.of()).contains(file)) {
                        lines.add(where + " is a system file: a system and its connections are set in the environment, never read from a package");
                    }
                }
            }
        });
        lines.removeAll(problems);   // a package depending on itself: its own problems name the cycle
        problems.addAll(lines);
        List<DeployedPackage.Dependency> listed = new ArrayList<>();
        closure.keySet().forEach(p -> listed.add(new DeployedPackage.Dependency(p.name(), p.version(), p.content(), p.repository(), p.commit(), direct.contains(p))));
        return new Resolved(new Visible(Map.copyOf(dirs), Map.copyOf(versions)), List.copyOf(closure.keySet()), List.copyOf(listed));
    }

    /** Each of {@code paths}, {@code /}-separated from {@code dir}, as an absolute and normalised path below it. */
    private static Set<Path> absolute(Path dir, List<String> paths) {
        Set<Path> absolute = new HashSet<>();
        for (String path : paths) absolute.add(dir.resolve(path).normalize());
        return absolute;
    }

    /**
     * Resolves each of {@code entries} — the lock of the last package on {@code path} — to its directory ({@link #located}), adds its
     * pin to {@code closure} ({@code direct} when {@code path} holds the deployed package alone) and its directory's system files to
     * {@code systemFiles} (read by their kind alone, never refused here), then follows that version's own lock
     * with its name on {@code path}; a name {@code path} holds already is a cycle, not followed, and a closure that would pass
     * {@value #MAX_CLOSURE} packages stops. Every problem is a line of {@code lines}.
     */
    private void resolve(List<Package.Locked> entries, List<String> path, List<Held> held, Commits commits, List<Path> written,
                         Map<DeploymentRecord.Pin, Path> closure, Set<DeploymentRecord.Pin> direct, Map<Path, Set<Path>> systemFiles, Set<String> lines)
            throws IOException {
        for (Package.Locked entry : entries) {
            if (path.contains(entry.name())) {
                lines.add("dependency cycle: " + String.join(" -> ", path) + " -> " + entry.name());
                continue;
            }
            DeploymentRecord.Pin pin = new DeploymentRecord.Pin(entry.name(), entry.version(), entry.content(), entry.repository(), entry.commit());
            if (!closure.containsKey(pin) && closure.size() >= MAX_CLOSURE) {
                lines.add("the dependency closure holds more than " + MAX_CLOSURE + " packages");
                return;
            }
            Path at = located(pin, held, commits, written, lines);
            if (at == null) continue;
            Package dependency;
            try {
                dependency = Package.load(at);
            } catch (IllegalArgumentException unreadable) {
                lines.add("dependency " + pin.name() + "@" + pin.version() + " cannot be read: " + unreadable.getMessage());
                continue;
            }
            closure.put(pin, at);
            systemFiles.put(at, absolute(at, dependency.systemFiles()));
            if (path.size() == 1) direct.add(pin);
            path.add(entry.name());
            resolve(dependency.lock(), path, held, commits, written, closure, direct, systemFiles, lines);
            path.removeLast();
        }
    }

    /**
     * The directory the version {@code pin} names is read from, or null with a line added to {@code lines}: a folder {@code held}
     * with its name, version and content; else {@code packages/<name>/<content hex>/} when it holds that content (a directory the
     * node keeps is used as it is); else, when {@code commits} is given, the pin's commit read through it and written into
     * {@code .incoming}, its manifest's name and version and its content checked against the pin, then moved there — on
     * {@code written} unless the node keeps that directory. Without {@code commits} nothing is fetched.
     */
    private Path located(DeploymentRecord.Pin pin, List<Held> held, Commits commits, List<Path> written, Set<String> lines) throws IOException {
        for (Held h : held) {
            if (h.name().equals(pin.name()) && h.version().equals(pin.version()) && h.content().equals(pin.content())) return h.dir();
        }
        Path dir = pinDir(pin);
        if (holds(dir, pin.content())) return dir;
        String dependency = "dependency " + pin.name() + "@" + pin.version();
        if (commits == null) {
            lines.add(unheld(pin, held));
            return null;
        }
        Path folder = null;
        try {
            folder = checkout(commits.read(pin.repository(), pin.commit()), dependency + ": ");
            String at = pin.repository() + " at " + pin.commit();
            JsonObject manifest = Package.load(folder).manifest();
            if (!pin.name().equals(manifest.getValue("name")) || !pin.version().equals(manifest.getValue("version"))) {
                lines.add(dependency + ": " + at + " holds " + manifest.getValue("name") + "@" + manifest.getValue("version"));
                return null;
            }
            String content = Package.content(folder);
            if (!content.equals(pin.content())) {
                lines.add(dependency + ": " + at + " has content " + content + ", package.lock pins " + pin.content());
                return null;
            }
            if (!keeps(pin.name(), hex(pin.content()))) written.add(dir);
            deleteTree(dir);   // what an earlier node left there, or a kept directory's changed files, is replaced, never merged
            Files.createDirectories(dir.getParent());
            Files.move(folder, dir, StandardCopyOption.ATOMIC_MOVE);
            return dir;
        } catch (GitFailure failed) {
            lines.add(dependency + ": " + failed.getMessage());
            return null;
        } catch (DeployRefusedException refused) {
            lines.add(refused.error());
            return null;
        } catch (IllegalArgumentException unreadable) {
            lines.add(dependency + " cannot be read: " + unreadable.getMessage());
            return null;
        } finally {
            Path left = folder;   // moved by now, unless it was refused
            if (left != null) deleteTree(left);
        }
    }

    /**
     * The line of a dependency that nothing on the node holds with the content its pin names, for a resolution that fetches
     * nothing: the contents the node and {@code held} have of its version, or the versions they have of it. A package listed FAILED
     * has none: its directory may not be on disk, nor what its record pins.
     */
    private String unheld(DeploymentRecord.Pin pin, List<Held> held) {
        Map<String, Set<String>> contents = new TreeMap<>();   // each version of the dependency to its contents
        held.stream().filter(h -> h.name().equals(pin.name())).forEach(h -> contents.computeIfAbsent(h.version(), v -> new TreeSet<>()).add(h.content()));
        for (Deployed d : deployed.values()) {
            if (d.pkg().state() == DeployedPackage.State.FAILED) continue;
            if (d.pkg().name().equals(pin.name())) contents.computeIfAbsent(d.pkg().version(), v -> new TreeSet<>()).add(d.pkg().content());
            d.pins().stream().filter(p -> p.name().equals(pin.name())).forEach(p -> contents.computeIfAbsent(p.version(), v -> new TreeSet<>()).add(p.content()));
        }
        String dependency = "dependency " + pin.name() + "@" + pin.version();
        Set<String> found = contents.get(pin.version());
        if (found != null) return dependency + " has content " + String.join(", ", found) + " on this node, package.lock pins " + pin.content();
        return dependency + " is not deployed on this node (" + (contents.isEmpty() ? "no package " + pin.name() : "it has " + pin.name() + " "
                + String.join(", ", contents.keySet())) + ")";
    }

    /** The content hexes of {@code name} that a record pins — the listing's, FAILED packages included, and a restore's rows'. */
    private Set<String> pinned(String name) {
        Set<String> pinned = new HashSet<>();
        Stream.concat(deployed.values().stream().flatMap(d -> d.pins().stream()), restoringRows.stream().flatMap(r -> r.dependencies().stream()))
                .filter(p -> p.name().equals(name)).forEach(p -> pinned.add(hex(p.content())));
        return pinned;
    }

    /**
     * The content hexes of {@code name} whose directories a listed flow's recipe reads as a dependency — a flow kept by hash
     * across a lock bump reads the directory it was built from — and those a drain, or a
     * flow whose drain did not start, was built from or reads as a dependency.
     */
    private Set<String> read(String name) {
        Set<String> read = new HashSet<>();
        List<Flow> drains = Stream.concat(draining.values().stream(), undrained.values().stream()).toList();
        Stream.concat(deployed.values().stream().flatMap(d -> d.flows().stream()), drains.stream()).forEach(f -> {
            Path dir = f.recipe().dependencies().dirs().get(name);
            if (dir != null) read.add(dir.getFileName().toString());
        });
        drains.stream().filter(f -> f.flow().pkg().equals(name)).forEach(f -> read.add(f.dir()));
        return read;
    }

    /** Whether the node keeps {@code packages/<name>/<hex>/}: the package's own (current, previous, in use), pinned or read. */
    private boolean keeps(String name, String hex) {
        Deployed listed = deployed.get(name);
        return listed != null && listed.kept().containsKey(hex) || pinned(name).contains(hex) || read(name).contains(hex);
    }

    /**
     * The repositories a record names, its own or a pin's — the listing's, FAILED packages included, and a restore's rows' — which
     * the git cache keeps when it is full.
     */
    private Set<String> named() {
        Set<String> named = new HashSet<>();
        for (Deployed d : deployed.values()) {
            d.pkg().repository().ifPresent(named::add);
            d.pins().forEach(p -> named.add(p.repository()));
        }
        for (DeploymentRecord r : restoringRows) {
            named.add(r.repository());
            r.dependencies().forEach(p -> named.add(p.repository()));
        }
        return named;
    }

    /** {@code packages/<name>/<content hex>/} of a pin: where its version is written. */
    private Path pinDir(DeploymentRecord.Pin pin) {
        return config.dataDir().resolve("packages").resolve(pin.name()).resolve(hex(pin.content()));
    }

    /**
     * One listener per host:port on a node. Asks the component of each of {@code asked} — an in endpoint whose config its
     * schema takes, this node's environment laid over it and every {@code secret://} reference resolved (one that does
     * not resolve is not asked), by the local id of the flow it feeds — where its consumer would listen,
     * and adds a line to {@code problems} for every address that overlaps ({@link Listeners#overlap}) the address of a flow before
     * it in id order (once per pair, on the later flow), the node's admin API ({@code RAIL8_ADMIN_HOST/PORT}), its HTTP port
     * ({@code RAIL8_HTTP_HOST/PORT}), its peer link ({@code RAIL8_PEER_BIND/PORT}: Vert.x lets a second server of the node join a port the node already listens on, and then
     * hands its connections to either server, so the port must be refused here), or a running
     * flow of another package, as that flow's check answered it. A FAILED flow holds no port, nor does a FAILED package (it
     * lists no flows), nor the version of {@code name} this deploy replaces. A component that throws is one line naming the
     * endpoint and its scheme. Called under the deploy lock: the flows it compares with change only when a deploy returns.
     *
     * @return the address each flow's consumer listens on, by its local id
     */
    private Map<String, InetSocketAddress> listeners(String name, Map<String, EndpointConfig> asked, Map<String, FlowDefinition> flows,
                                                     List<String> problems) {
        List<Listener> taken = new ArrayList<>();   // the new version's flows asked so far
        List<Listener> held = new ArrayList<>();    // the admin API, the HTTP port, the peer link, then every other package's running flows
        held.add(new Listener("the node's admin API (RAIL8_ADMIN_HOST/PORT)", InetSocketAddress.createUnresolved(config.admin().host(), config.admin().port())));
        held.add(new Listener("the node's HTTP port (RAIL8_HTTP_HOST/PORT)", InetSocketAddress.createUnresolved(config.http().host(), config.http().port())));
        held.add(new Listener("the node's peer link (RAIL8_PEER_BIND/PORT)", InetSocketAddress.createUnresolved(config.peer().bind(), config.peer().port())));
        for (Deployed d : deployed.values()) {
            if (d.pkg().name().equals(name)) continue;   // the version this deploy replaces
            for (Flow f : d.flows()) {
                if (f.runs()) f.recipe().listensOn().ifPresent(at -> held.add(new Listener(listener(f.id(), f.from().name()), at)));
            }
        }
        Map<String, InetSocketAddress> listening = new LinkedHashMap<>();
        for (Map.Entry<String, EndpointConfig> each : asked.entrySet()) {
            EndpointConfig endpoint = each.getValue();
            Optional<InetSocketAddress> answer;
            try {
                Component component = components.get(endpoint.scheme());
                FlowDefinition def = flows.get(each.getKey());
                Inbound in = EndpointUse.inbound(component.forms(), endpoint, def.id(), def.maxBodyBytes());
                answer = Objects.requireNonNull(component.listensOn(in), "listensOn answered null");
            } catch (RuntimeException thrown) {
                problems.add("endpoint '" + endpoint.name() + "' (scheme '" + endpoint.scheme() + "'): its component cannot say where its consumer listens: "
                        + reason(thrown));
                continue;
            }
            if (answer.isEmpty()) continue;
            Listener at = new Listener(listener(each.getKey(), endpoint.name()), answer.get());
            Stream.concat(taken.stream(), held.stream()).filter(other -> Listeners.overlap(at.at(), other.at())).forEach(other -> problems.add(at.holder()
                    + " listens on " + Listeners.shown(at.at()) + ", which overlaps " + Listeners.shown(other.at()) + " of " + other.holder()
                    + ": one listener per port on a node (D-072)"));
            taken.add(at);
            listening.put(each.getKey(), at.at());
        }
        return listening;
    }

    /**
     * One flow per path on the node's HTTP port. For each of {@code asked} — as {@link #listeners} takes them — whose component
     * declares a prefix, the path its consumer would mount (the prefix, then its {@code address}, {@link SharedHttpPort#path}), and a
     * line in {@code problems} for an address {@code written} (the endpoint's config before its references were resolved) as a
     * secret reference, one that is not a path, and every path equal to that of a flow before it in id order (once per pair, on the later flow) or of a
     * running flow of another package, as that flow's check answered it. A FAILED flow holds no path, nor does a FAILED package, nor
     * the version of {@code name} this deploy replaces: its paths are free for the new version, whose consumers mount them as the
     * old ones unmount. Called under the deploy lock: the flows it compares with change only when a deploy returns.
     *
     * @return the path each flow's consumer takes requests at, by its local id
     */
    private Map<String, String> paths(String name, Map<String, EndpointConfig> asked, Map<String, JsonObject> written, List<String> problems) {
        Map<String, String> holders = new HashMap<>();   // by path: who takes requests there, every other package's running flows first
        for (Deployed d : deployed.values()) {
            if (d.pkg().name().equals(name)) continue;   // the version this deploy replaces
            for (Flow f : d.flows()) {
                if (f.runs()) f.recipe().httpPath().ifPresent(path -> holders.putIfAbsent(path, listener(f.id(), f.from().name())));
            }
        }
        Map<String, String> paths = new LinkedHashMap<>();
        for (Map.Entry<String, EndpointConfig> each : asked.entrySet()) {
            EndpointConfig endpoint = each.getValue();
            String prefix = prefixes.get(endpoint.scheme());
            if (prefix == null) continue;
            Object address = endpoint.options().get(HttpIngress.ADDRESS.name());
            if (!Objects.equals(address, written.get(endpoint.name()).getValue(HttpIngress.ADDRESS.name()))) {
                problems.add("endpoint '" + endpoint.name() + "' (scheme '" + endpoint.scheme() + "'): its address is written as a secret reference; "
                        + "an address is the path senders call, written as it is");
                continue;
            }
            String path;
            try {
                path = SharedHttpPort.path(prefix, address);
            } catch (IllegalArgumentException bad) {
                problems.add("endpoint '" + endpoint.name() + "' (scheme '" + endpoint.scheme() + "'): " + bad.getMessage());
                continue;
            }
            String holder = listener(each.getKey(), endpoint.name());
            String other = holders.putIfAbsent(path, holder);
            if (other != null) {
                problems.add(holder + " takes requests at " + path + " on the node's HTTP port, where " + other + " takes them: one flow per path");
                continue;
            }
            paths.put(each.getKey(), path);
        }
        return paths;
    }

    /**
     * The systems of this node's environment as {@code GET /admin/systems} answers them: each system a recorded use names, with
     * the connections a use names; with {@code everyRow} also each other system and connection of {@code store} whose removal is
     * not in force. A system carries its name, description and party {@code {key, name}} from {@code store} (null when it holds
     * no row), and its instance name from this node's snapshot. A connection carries its name and description (null when the
     * store holds no row), its adapter (the one its uses name, else its row's), its state in this node's environment
     * ({@code set}, {@code mocked}, {@code stopped} or {@code missing}, never a value) and the flows that can reach it, each
     * {@code {flow: {id, title}, package: {name, title, repository}, step, path, labels}}: the step's path ({@code from} for the
     * sender), its labels in the flow as it runs here and, as {@code step}, their texts joined by {@code /}; for the sender or a
     * flow not deployed here the labels are null and {@code step} is the path. A title null for a flow
     * or package not deployed here, a repository null for a package not deployed here or deployed with no repository. {@code parties} are the listed systems' parties, with {@code everyRow} every party whose removal is
     * not in force, each with its description. Parties are sorted by name; systems by their party's name, those of no party
     * last, then by name; connections by name; names by their fold, a null name last, a key settling a tie. The names of what
     * the uses name are one batched read of {@code store}; with {@code everyRow} its lists are paged after it. Blocking: on a
     * virtual thread.
     *
     * @throws IllegalStateException the pool's uses could not be read: the message names the read
     */
    public JsonObject systems(Optional<ConfigStore> store, boolean everyRow) {
        Future<List<DeploymentStore.ConnectionUse>> read = bounded(records.connectionUses(), "the read of the pool's connection uses");
        read.otherwiseEmpty().await();
        if (read.failed()) throw new IllegalStateException("the pool's systems could not be read: " + reason(read.cause()), read.cause());
        Map<String, String> flowTitles = new HashMap<>();   // by flow id
        flows().forEach(f -> flowTitles.put(f.id(), f.title()));
        Map<String, String> packageTitles = new HashMap<>();   // by package name
        Map<String, String> repositories = new HashMap<>();   // by package name
        packages().forEach(p -> {
            p.title().ifPresent(title -> packageTitles.put(p.name(), title));
            p.repository().ifPresent(repository -> repositories.put(p.name(), repository));
        });
        Map<String, Map<String, StepConfig>> steps = new HashMap<>();   // by flow id, then path: the steps of the flows deployed here
        deployed.values().stream().flatMap(d -> d.flows().stream()).filter(f -> f.recipe() != null)
                .forEach(f -> f.recipe().def().steps().forEach(step -> steps.computeIfAbsent(f.id(), k -> new HashMap<>()).put(step.path(), step)));
        Map<String, JsonArray> reaching = new HashMap<>();   // by connection key: the flows that can reach it
        Map<String, String> usedAdapters = new HashMap<>();   // by connection key
        read.result().stream().sorted(Comparator.comparing(DeploymentStore.ConnectionUse::flow).thenComparing(DeploymentStore.ConnectionUse::step))
                .filter(u -> u.connection().lastIndexOf('/') > 0).forEach(u -> {
                    StepConfig step = steps.getOrDefault(u.flow(), Map.of()).get(u.step());
                    reaching.computeIfAbsent(u.connection(), k -> new JsonArray()).add(new JsonObject()
                            .put("flow", new JsonObject().put("id", u.flow()).put("title", flowTitles.get(u.flow())))
                            .put("package", new JsonObject().put("name", u.deployment()).put("title", packageTitles.get(u.deployment()))
                                    .put("repository", repositories.get(u.deployment())))
                            .put("path", u.step())
                            .put("labels", step == null ? null : StepChains.of(step)));
                    usedAdapters.putIfAbsent(u.connection(), u.adapter());
                });
        Map<String, JsonObject> systems = new HashMap<>();   // by key: name, description, party
        Map<String, JsonObject> connections = new HashMap<>();   // by key: name, description, adapter
        Map<String, JsonObject> partners = new HashMap<>();   // by key
        Set<Ref> refs = new HashSet<>();
        reaching.keySet().forEach(c -> {
            refs.add(Ref.connection(c));
            refs.add(Ref.system(Keys.systemOf(c)));
        });
        Map<Ref, ConfigStore.Label> labels = store.isEmpty() || refs.isEmpty() ? Map.of() : store.get().labels(refs);
        for (String c : reaching.keySet()) {
            Optional<ConfigStore.Label> connection = Optional.ofNullable(labels.get(Ref.connection(c)));
            connections.put(c, new JsonObject().put("name", connection.map(ConfigStore.Label::name).orElse(null))
                    .put("description", connection.flatMap(ConfigStore.Label::description).orElse(null)).put("adapter", usedAdapters.get(c)));
            String key = Keys.systemOf(c);
            Optional<ConfigStore.Label> system = Optional.ofNullable(labels.get(Ref.system(key)));
            Optional<ConfigStore.Label> partner = system.flatMap(ConfigStore.Label::partner);
            partner.ifPresent(p -> partners.putIfAbsent(p.ref().key(), new JsonObject().put("key", p.ref().key()).put("name", p.name())
                    .put("description", p.description().orElse(null))));
            systems.putIfAbsent(key, new JsonObject().put("name", system.map(ConfigStore.Label::name).orElse(null))
                    .put("description", system.flatMap(ConfigStore.Label::description).orElse(null))
                    .put("party", partner.map(p -> new JsonObject().put("key", p.ref().key()).put("name", p.name())).orElse(null)));
        }
        if (everyRow && store.isPresent()) {
            for (JsonObject o : rows(store.get(), Ref.Kind.PARTY)) {
                partners.putIfAbsent(o.getString("key"), new JsonObject().put("key", o.getString("key")).put("name", o.getString("name"))
                        .put("description", o.getString("description")));
            }
            for (JsonObject o : rows(store.get(), Ref.Kind.SYSTEM)) {
                systems.putIfAbsent(o.getString("key"), new JsonObject().put("name", o.getString("name")).put("description", o.getString("description"))
                        .put("party", o.getJsonObject("party")));
            }
            for (JsonObject o : rows(store.get(), Ref.Kind.CONNECTION)) {
                String key = o.getString("key");
                if (key.lastIndexOf('/') <= 0) continue;
                connections.putIfAbsent(key, new JsonObject().put("name", o.getString("name")).put("description", o.getString("description"))
                        .put("adapter", o.getString("adapter")));
                systems.putIfAbsent(Keys.systemOf(key), new JsonObject().putNull("name").putNull("description").putNull("party"));
            }
        }
        Environment.Snapshot snapshot = environment.current();
        Map<String, List<JsonObject>> bySystem = new HashMap<>();
        connections.forEach((key, c) -> {
            String state = snapshot.connection(key).map(held -> held.stopped().isPresent() ? "stopped"
                    : held instanceof ConnectionState.Mocked ? "mocked" : "set").orElse("missing");
            bySystem.computeIfAbsent(Keys.systemOf(key), k -> new ArrayList<>()).add(new JsonObject().put("key", key).put("name", c.getString("name"))
                    .put("description", c.getString("description")).put("adapter", c.getString("adapter")).put("state", state)
                    .put("flows", reaching.getOrDefault(key, new JsonArray())));
        });
        List<JsonObject> listed = new ArrayList<>();
        systems.forEach((key, sys) -> {
            List<JsonObject> its = bySystem.getOrDefault(key, List.of()).stream().sorted(BY_NAME).toList();
            listed.add(new JsonObject().put("key", key).put("name", sys.getString("name")).put("description", sys.getString("description"))
                    .put("party", sys.getJsonObject("party")).put("instanceName", snapshot.instanceName(key).orElse(null))
                    .put("connections", new JsonArray(new ArrayList<>(its))));
        });
        Comparator<JsonObject> byPartner = Comparator.comparing((JsonObject s) -> Optional.ofNullable(s.getJsonObject("party"))
                .map(p -> Names.fold(p.getString("name"))).orElse(null), Comparator.nullsLast(Comparator.naturalOrder()));
        return new JsonObject().put("environment", environment.name())
                .put("parties", new JsonArray(new ArrayList<>(partners.values().stream().sorted(BY_NAME).toList())))
                .put("systems", new JsonArray(new ArrayList<>(listed.stream().sorted(byPartner.thenComparing(BY_NAME)).toList())));
    }

    /** Objects by the fold of their {@code name}, a null name last, then by {@code key}. */
    private static final Comparator<JsonObject> BY_NAME = Comparator.comparing((JsonObject o) -> Optional.ofNullable(o.getString("name"))
            .map(Names::fold).orElse(null), Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(o -> o.getString("key"));

    /** Every object of {@code kind} that {@code store} lists, page by page, but those whose removal is in force, as the lists show them. */
    private static List<JsonObject> rows(ConfigStore store, Ref.Kind kind) {
        List<JsonObject> rows = new ArrayList<>();
        Optional<String> after = Optional.empty();
        do {
            ConfigStore.Page<ConfigStore.ObjectView> page = store.list(new ConfigStore.Query(kind, Optional.empty(), after, ConfigStore.MAX_PAGE, Optional.empty()));
            for (ConfigStore.ObjectView view : page.items()) {
                JsonObject inForce = view.json().getJsonObject("inForce");
                if (inForce == null || !inForce.getBoolean("removed", false)) rows.add(view.json());
            }
            after = page.next();
        } while (after.isPresent());
        return rows;
    }

    /**
     * Whether a running flow of a package deployed here takes requests at {@code path} of the node's HTTP port, as its check
     * answered it, whether or not its consumer has mounted it at the moment (a redeploy swaps it, it restarts, it stops). A
     * FAILED flow does not. Reads the listing as it is, without the deploy lock: called on an event loop for every request no mount
     * takes, it never blocks.
     */
    public boolean serves(String path) {
        for (Deployed d : deployed.values()) {
            for (Flow f : d.flows()) {
                if (f.runs() && f.recipe().httpPath().filter(path::equals).isPresent()) return true;
            }
        }
        return false;
    }

    /** A flow as a listener line names it: {@code flow '<id>' (endpoint '<endpoint>')}. */
    private static String listener(String flow, String endpoint) {
        return "flow '" + flow + "' (endpoint '" + endpoint + "')";
    }

    /**
     * The node-local addresses of each flow of {@code flows}, by its local id, in id order: the one its in endpoint of {@code asked}
     * serves and those of the endpoints of {@code callable} its steps send to ({@link FlowDefinition#referencedEndpoints}: processes
     * expanded, every {@code byProp} choice), as their components answer ({@link Component#internalAddress}). Each endpoint is asked
     * once; an empty answer names no address. A component that throws or answers null is one line in {@code problems} naming the
     * endpoint and its scheme, and the endpoint names no address.
     */
    private Map<String, Calls.Links> links(Map<String, FlowDefinition> flows, Map<String, EndpointConfig> asked, Map<String, EndpointConfig> callable,
                                           List<String> problems) {
        Map<String, Optional<Calls.Address>> answers = new HashMap<>();   // by endpoint name
        Function<EndpointConfig, Optional<Calls.Address>> serving = e -> answers.computeIfAbsent(e.name(), n -> address(e, Direction.IN, problems));
        Function<EndpointConfig, Optional<Calls.Address>> calling = e -> answers.computeIfAbsent(e.name(), n -> address(e, Direction.OUT, problems));
        Map<String, Calls.Links> links = new TreeMap<>();
        flows.forEach((id, def) -> {
            Optional<Calls.Address> serves = Optional.ofNullable(asked.get(id)).flatMap(serving);
            List<Calls.Address> calls = new ArrayList<>(def.referencedEndpoints().stream().map(callable::get).filter(Objects::nonNull).map(calling)
                    .flatMap(Optional::stream).toList());
            for (AdapterUse send : def.sends()) sendAddress(id, send, problems).filter(a -> !calls.contains(a)).ifPresent(calls::add);
            links.put(id, new Calls.Links(serves, calls));
        });
        return links;
    }

    /**
     * The node-local address the send step {@code send} of the flow {@code flow} of {@code schemaVersion: 2} calls, as its adapter
     * answers from its settings with the flow form's defaults filled in; none when its adapter is not on the node, or names none.
     * A throw or a null is a line in {@code problems}.
     */
    private Optional<Calls.Address> sendAddress(String flow, AdapterUse send, List<String> problems) {
        Component component = components.get(send.adapter());
        if (component == null || !component.forms().serves(Direction.OUT)) return Optional.empty();   // its own line says why
        try {
            Map<String, Object> settings = new LinkedHashMap<>(component.forms().flow().defaults(Direction.OUT));
            settings.putAll(send.settings());
            Optional<String> answer = Objects.requireNonNull(component.internalAddress(Direction.OUT, settings), "internalAddress answered null");
            return answer.map(value -> new Calls.Address(send.adapter(), value));
        } catch (RuntimeException thrown) {
            problems.add("flow '" + flow + "' " + send.label() + " (adapter '" + send.adapter() + "'): its adapter cannot say which node-local "
                    + "address it calls: " + reason(thrown));
            return Optional.empty();
        }
    }

    /**
     * The node-local address {@code endpoint}, of {@code direction}, names as its component answers from the settings in the flow
     * ({@link EndpointUse#settings}), or none; a throw or a null is a line in {@code problems}.
     */
    private Optional<Calls.Address> address(EndpointConfig endpoint, Direction direction, List<String> problems) {
        try {
            Component component = components.get(endpoint.scheme());
            Map<String, Object> settings = EndpointUse.settings(component.forms(), direction, endpoint);
            Optional<String> answer = Objects.requireNonNull(component.internalAddress(direction, settings), "internalAddress answered null");
            return answer.map(value -> new Calls.Address(endpoint.scheme(), value));
        } catch (RuntimeException thrown) {
            problems.add("endpoint '" + endpoint.name() + "' (scheme '" + endpoint.scheme() + "'): its component cannot say which node-local address it serves "
                    + "or calls: " + reason(thrown));
            return Optional.empty();
        }
    }

    /**
     * The flows a check of {@code name} meets on the node: every running flow of another package, as its own check answered, by its
     * qualified id — a FAILED flow serves and calls nothing, nor does a FAILED package (it lists no flows), nor the version of
     * {@code name} the deploy replaces — but for a package an off-node validate holds, the flows of the held version instead
     * ({@link #heldNodes}).
     */
    private List<Calls.Node> others(String name, List<Held> held) throws IOException {
        Set<String> standIns = new HashSet<>();
        held.forEach(h -> standIns.add(h.name()));
        List<Calls.Node> others = new ArrayList<>();
        for (Deployed d : deployed.values()) {
            if (d.pkg().name().equals(name) || standIns.contains(d.pkg().name())) continue;
            d.flows().stream().filter(Flow::runs).map(Deployments::node).forEach(others::add);
        }
        for (Held h : held) {
            if (!h.name().equals(name)) others.addAll(heldNodes(h.name(), h.dir()));
        }
        return others;
    }

    /**
     * The flows of the package {@code pkgName} in the held folder {@code dir}, by their qualified ids, with the node-local addresses a
     * deploy of it would ask their components for ({@link #links}): of its endpoints whose config the schema and the component take,
     * this node's environment laid over it and every reference resolved, and of its flows that read. What does not check is left out
     * silently, and so is a component that cannot answer: those are problems of that package, not of the one validated.
     */
    private List<Calls.Node> heldNodes(String pkgName, Path dir) throws IOException {
        Package pkg = Package.load(dir);
        List<String> dropped = new ArrayList<>();
        Map<String, Optional<SecretStore.Held>> rows = new HashMap<>();   // each reference's row, read once for the package
        Map<String, EndpointConfig> ins = new HashMap<>();
        Map<String, EndpointConfig> outs = new HashMap<>();
        pkg.endpoints().forEach((id, endpoint) -> {
            if (!Schemas.ENDPOINT.validate(endpoint).valid()) return;
            String scheme = endpoint.getString("scheme");
            Component component = components.get(scheme);
            JsonObject cfg = overlaid(endpoint);
            if (component == null || !refusedBy(component, cfg, endpoint.getString("direction")).isEmpty()) return;
            JsonObject values = resolved(id, component, cfg, rows, dropped);
            if (values != null) ("in".equals(endpoint.getString("direction")) ? ins : outs).put(id, endpoint(id, scheme, values));
        });
        Map<String, FlowDefinition> flows = new HashMap<>();
        Map<String, EndpointConfig> asked = new HashMap<>();
        pkg.flows().forEach((id, flow) -> {
            if (!Schemas.FLOW.validate(flow).valid()) return;
            FlowDefinition def;
            try {
                def = FlowDefinition.from(map(flow.put("id", pkgName + "/" + id)));
            } catch (RuntimeException unread) {   // its line is its own package's
                return;
            }
            flows.put(id, def);
            if (ins.containsKey(def.fromEndpoint())) asked.put(id, ins.get(def.fromEndpoint()));
        });
        List<Calls.Node> nodes = new ArrayList<>();
        links(flows, asked, outs, dropped).forEach((id, links) -> nodes.add(new Calls.Node(pkgName + "/" + id, flows.get(id).fromEndpoint(), links)));
        return nodes;
    }

    /** A flow on the node as the call checks see it: its qualified id, its in endpoint, the addresses its check answered. */
    private static Calls.Node node(Flow f) {
        return new Calls.Node(f.id(), f.from().name(), f.recipe().calls());
    }

    /**
     * A WARNING for each call of a running flow, in package and flow order, that {@code which} picks and that no running flow on the
     * node serves: {@code flow '<qualified id>' calls <scheme> <address>, which no flow on this node serves}. Never a refusal.
     */
    private void warnUnserved(BiPredicate<Flow, Calls.Address> which) {
        List<Flow> running = deployed.values().stream().flatMap(d -> d.flows().stream()).filter(Flow::runs).toList();
        Set<Calls.Address> unserved = Calls.unserved(running.stream().map(Deployments::node).toList());
        for (Flow f : running) {
            for (Calls.Address a : f.recipe().calls().calls()) {
                if (unserved.contains(a) && which.test(f, a)) log(System.Logger.Level.WARNING, "flow '" + f.id() + "' calls " + a + ", which no flow on this node serves");
            }
        }
    }

    /**
     * The options of each step whose type a step factory on the node builds — {@link StepConfig#config()} without {@code recording},
     * i.e. the step without {@code type}, {@code name}, {@code retryable} and {@code recording} — judged by that factory's
     * {@code configSchema()}: a line per problem, {@code flow '<flow>' step <n> '<name>' (type '<type>') option at '<path>':
     * <message>}, n and name the step's number and name in the run (a step of a local process under {@code <call>/<step>}), and
     * one line for the step when the schema cannot be used (not JSON, no object, not a schema).
     * A type no factory builds is not judged: a built-in one is typed by the flow schema, an unknown one does not build.
     */
    private List<String> optionProblems(String flowId, List<StepConfig> defs) {
        List<String> problems = new ArrayList<>();
        for (StepConfig step : defs) {
            Optional<StepFactory> factory = steps.stream().filter(f -> f.type().equals(step.type())).findFirst();
            if (factory.isEmpty()) continue;
            JsonObject options = (JsonObject) json(step.config());
            options.remove("recording");   // the platform's key (the recorder reads it), never the factory's option
            String at = "flow '" + flowId + "' step " + step.index() + " '" + step.name() + "' (type '" + step.type() + "')";
            try {
                for (Schemas.Problem p : Schemas.check(factory.get().configSchema(), options).problems()) {
                    problems.add(at + " option at '" + p.path() + "': " + p.message());
                }
            } catch (RuntimeException unusable) {
                problems.add(at + ": the configSchema() of its step factory is not a usable JSON Schema: " + reason(unusable));
            }
        }
        return problems;
    }

    /** The endpoint's {@code config} with {@code environments.<env>.config} laid over it: a key the environment names is replaced whole, never merged. */
    private JsonObject overlaid(JsonObject endpoint) {
        JsonObject cfg = endpoint.getJsonObject("config");
        JsonObject environment = endpoint.getJsonObject("environments", new JsonObject()).getJsonObject(config.env(), new JsonObject());
        environment.getJsonObject("config", new JsonObject()).forEach(key -> cfg.put(key.getKey(), key.getValue()));
        return cfg;
    }

    /**
     * A copy of {@code cfg}, the options of endpoint {@code id} served by {@code component}, with every string value that starts
     * with {@code secret://}, at any depth of its objects and arrays, replaced by the node's plain value of that reference; a
     * string that merely contains one is kept as written. Each value is the secret store's ({@link Secrets#resolve}); while this
     * thread holds {@link #deploying} it joins {@link #candidates}. In an option the component's settings declare a secret field,
     * a reference the store holds as a typed secret the field takes is kept instead, and so is every reference off the node
     * ({@link #secretField}): the flow's build makes it a live handle. Null, with a line added to {@code problems} per reference,
     * when one is malformed ({@code endpoint '<id>': } and the refusal naming it) or cannot be read as a kind its place takes
     * ({@code endpoint '<id>': }, for a secret field its option, and {@link Secrets#problem}; for a typed secret in an option that
     * is no secret field, that the option takes a plain value only): no line carries a value.
     */
    private JsonObject resolved(String id, Component component, JsonObject cfg, Map<String, Optional<SecretStore.Held>> rows, List<String> problems) {
        int before = problems.size();
        Set<String> fields = secretFields(component);
        JsonObject values = new JsonObject();
        cfg.forEach(e -> values.put(e.getKey(), fields.contains(e.getKey())
                ? secretField(id, e.getKey(), fieldKinds(component, e.getKey()), e.getValue(), rows, problems)
                : resolved(id, e.getKey(), e.getValue(), rows, problems)));
        return problems.size() == before ? values : null;
    }

    /**
     * The value of the secret field {@code option} of endpoint {@code id}, which takes {@code kinds}: a reference the store holds
     * as a plain value is resolved as in any option; one it holds as a typed secret the field takes is kept, never its value, and
     * so is every reference off the node, which the build tries with the placeholder of each kind. Null, with a line added to
     * {@code problems}, when it cannot be read as one of {@code kinds}.
     */
    private Object secretField(String id, String option, Set<Secret.Kind> kinds, Object value, Map<String, Optional<SecretStore.Held>> rows,
                               List<String> problems) {
        if (!(value instanceof String reference) || !reference.startsWith(Secrets.SCHEME)) return value;
        try {
            Optional<SecretStore.Held> row = row(reference, rows);
            Optional<String> problem = config.secrets().problem(reference, kinds, row);
            if (problem.isPresent()) {
                problems.add("endpoint '" + id + "': the option '" + option + "': " + problem.get());
                return null;
            }
            return row.isPresent() && row.get().kind() == Secret.Kind.VALUE ? plain(reference, row) : reference;
        } catch (IllegalArgumentException malformed) {
            problems.add("endpoint '" + id + "': " + malformed.getMessage());
            return null;
        }
    }

    private Object resolved(String id, String option, Object value, Map<String, Optional<SecretStore.Held>> rows, List<String> problems) {
        if (value instanceof JsonObject object) {
            JsonObject copy = new JsonObject();
            object.forEach(e -> copy.put(e.getKey(), resolved(id, option, e.getValue(), rows, problems)));
            return copy;
        }
        if (value instanceof JsonArray array) {
            JsonArray copy = new JsonArray();
            array.forEach(item -> copy.add(resolved(id, option, item, rows, problems)));
            return copy;
        }
        if (!(value instanceof String reference) || !reference.startsWith(Secrets.SCHEME)) return value;
        try {
            Optional<SecretStore.Held> row = row(reference, rows);
            Optional<String> problem = config.secrets().problem(reference, PLAIN, row);
            if (problem.isPresent()) {
                problems.add("endpoint '" + id + "': " + (row.isPresent() && row.get().kind() != Secret.Kind.VALUE
                        ? "secret '" + reference + "' is a secret of kind " + row.get().kind().id() + " in the secret store: the option '" + option
                        + "' is not a secret field, so it takes a plain value only"
                        : problem.get()));
                return null;
            }
            return plain(reference, row);
        } catch (IllegalArgumentException malformed) {
            problems.add("endpoint '" + id + "': " + malformed.getMessage());
            return null;
        }
    }

    /**
     * The row of {@code reference} for the build that shares {@code rows}: read from the store at its first occurrence
     * ({@link Secrets#held}), the same row at every later one, so each endpoint of one build takes one value of it.
     */
    private Optional<SecretStore.Held> row(String reference, Map<String, Optional<SecretStore.Held>> rows) {
        Optional<SecretStore.Held> row = rows.get(reference);
        if (row == null) {
            row = config.secrets().held(reference);
            rows.put(reference, row);
        }
        return row;
    }

    /**
     * The plain value of {@code reference}, whose row {@link #row} read is {@code row} and which takes a plain value: the row's
     * value, the placeholder's off the node. It joins {@link #candidates} while this thread holds {@link #deploying}.
     */
    private String plain(String reference, Optional<SecretStore.Held> row) {
        String secret = row.isPresent() ? (String) row.get().value() : config.secrets().resolve(reference).orElseThrow();
        if (deploying.isHeldByCurrentThread()) candidates.computeIfAbsent(reference, r -> new CopyOnWriteArrayList<>()).add(secret);
        return secret;
    }

    /**
     * The options {@code component}'s connection form declares secret fields; none for a component that is not on this node.
     */
    private static Set<String> secretFields(Component component) {
        if (component == null) return Set.of();
        return Set.copyOf(component.forms().connection().secrets());
    }

    /** The kinds the secret field {@code option} of {@code component}'s connection form takes, in the order it names them. */
    private static Set<Secret.Kind> fieldKinds(Component component, String option) {
        return component.forms().connection().kinds(option);
    }

    /**
     * Every flow built — delivery, worker, effective hash; no consumer yet — over one builder that carries the package's versions,
     * each added to {@code flows} as soon as it is built; returns every failure as one problem line, the flows that built in
     * {@code flows} all the same.
     */
    private List<String> build(String name, Optional<String> commit, String version, String hex, Package pkg, Path dir, Checked checked,
                               List<Flow> flows, @Nullable Opening opening) throws IOException {
        Map<String, EndpointConfig> endpoints = new LinkedHashMap<>();   // as the build takes them: references resolved, a secret field's kept
        Map<String, EndpointConfig> written = new LinkedHashMap<>();     // as the package writes them: what the hash covers
        checked.configs().forEach((id, cfg) -> {
            endpoints.put(id, endpoint(id, checked.schemes().get(id), checked.resolved().get(id)));
            written.put(id, endpoint(id, checked.schemes().get(id), cfg));
        });
        FlowBuilder builder = builder(name, version, commit, endpoints);
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, FlowDefinition> each : checked.flows().entrySet()) {
            String id = each.getKey();
            try {
                flows.add(flow(builder, name, version, commit, hex,
                        new Recipe(each.getValue(), pkg.flowTitle(id), pkg.flowFile(id), Map.copyOf(endpoints), Map.copyOf(written),
                                Optional.ofNullable(checked.listening().get(id)), Optional.ofNullable(checked.paths().get(id)), checked.calls().get(id),
                                checked.dependencies().visible()), dir, opening));
            } catch (RuntimeException refused) {
                problems.add("flow '" + id + "' does not build: " + fromRoot(reason(refused), dir, checked.dependencies().visible()));
            }
        }
        return problems;
    }

    /** The step labels documents of {@code flows}, each under the commit it was built from, the empty one for a deploy with no origin. */
    private static List<StepLabels> labels(List<Flow> flows) {
        return flows.stream().filter(f -> f.recipe() != null).map(f -> StepLabels.of(f.recipe().def(), f.flow().commit().orElse(""))).toList();
    }

    /**
     * A builder over {@code endpoints} that stamps every message with {@code package=<name>@<version>} and, when given, {@code commit};
     * it marks the steps with StepEvents only when the node samples CPU time, and its {@code to}
     * steps send under the node's {@link Targets}; its at-least-once workers retry under the node's default schedule
     * ({@code RAIL8_RETRIES_*}) when a flow names no {@code delivery.retries}. The steps of one type share the node's cache with
     * that type's steps in the package's other flows and versions; each flow's build sets its secrets ({@link #flow}).
     */
    private FlowBuilder builder(String name, String version, Optional<String> commit, Map<String, EndpointConfig> endpoints) {
        Map<String, String> versions = new HashMap<>();
        versions.put("package", name + "@" + version);
        commit.ifPresent(c -> versions.put("commit", c));
        return new FlowBuilder(runtime, steps, languages, endpoints).recording(messages, meter).dlq(dlq).queue(queue).intake(intake).versions(versions)
                .stepEvents(config.cpuSampling().isPresent()).targets(targets).fence(fence).workers(workers).signals(signals).retries(config.retries())
                .runs(runs).caches(stepType -> caches.scope(MessageContext.DEFAULT_TENANT, name, stepType)).connections(sends)
                .retryConditions(this::retryConditions);
    }

    /**
     * One flow built from {@code recipe}, its package in {@code dir} (whose name is {@code hex}): its delivery, its worker
     * (at-least-once), its effective hash ({@link FlowHash}: the
     * files those builds read, its endpoints as its consumer and its producers get them); its consumer comes later
     * ({@link #consumers}). A flow that fails after
     * its delivery was built stops and closes what it built of itself before the failure leaves, unchecked ones included —
     * its worker has run nothing yet, so its close runs at once; a worker that does not build has closed its own producers.
     * Its steps' secrets are the node's live handles ({@link Secrets#handle}); the plain values its endpoints were built with
     * ({@link Recipe#endpoints}) join its scrubber, and the flow keeps the names it uses: each reference of its endpoints'
     * options, of any option, is a use of kind {@code value}. Its worker claims and sends under the node's fence, or, built by an
     * install ({@code opening} given), under the fence of its flow's gate there: closed until the install opens the flow.
     *
     * @throws IOException a file the build read cannot be hashed: the node's failure
     */
    private Flow flow(FlowBuilder builder, String name, String version, Optional<String> commit, String hex, Recipe recipe, Path dir,
                      @Nullable Opening opening) throws IOException {
        FlowDefinition def = recipe.def();
        builder.fence(opening == null ? fence : opening.fence(def.id(), fence));   // an install's worker claims nothing until its flow opens
        Map<String, EndpointConfig> endpoints = recipe.endpoints();
        Set<Path> reads = ConcurrentHashMap.newKeySet();   // the stages keep the sink: thread-safe, each path once
        Map<String, Set<Secret.Kind>> uses = new ConcurrentHashMap<>();
        Map<String, String> held = new HashMap<>();   // the plain values its endpoints were built with, which its scrubber replaces too
        Map<String, List<Object>> values = endpointValues(recipe, endpointsOf(def));
        values.forEach((reference, each) -> held.put(reference, (String) each.getFirst()));
        for (String endpoint : endpointsOf(def)) {
            EndpointConfig written = recipe.written().get(endpoint);
            if (written == null) continue;
            Component component = components.get(written.uri().getScheme());
            Set<String> fields = secretFields(component);
            written.options().forEach((option, value) -> references(value, reference ->
                    use(uses, Secrets.name(reference), fields.contains(option) ? fieldKinds(component, option) : PLAIN)));
        }
        FlowSecrets inbound = new FlowSecrets(source(null), Map.of());   // its consumer's handles: their uses are added here
        builder.reads(reads::add).dependencies(recipe.dependencies().dirs()).heldSecrets(held).secrets(source(uses)).consumerSecrets(inbound);
        Path baseDir = dir;   // a step's file reference is a path from the package root, wherever the flow file lies
        EndpointConfig consumed = consumed(endpoints.get(def.fromEndpoint()), def);
        Delivery delivery = builder.delivery(def, baseDir);
        FlowWorker worker = null;
        boolean built = false;
        try {
            worker = AT_LEAST_ONCE.equals(def.deliveryMode()) ? builder.worker(def, baseDir, config.nodeId()) : null;
            Map<String, EndpointConfig> written = recipe.written();   // the hash covers the references, never a value
            String hash = FlowHash.of(dir, recipe.dependencies().dirs(), recipe.flowFile(), reads, consumed(written.get(def.fromEndpoint()), def),
                    def.referencedEndpoints().stream().map(written::get).toList());
            built = true;
            Map<String, Set<Secret.Kind>> taken = new TreeMap<>();
            uses.forEach((secret, kinds) -> taken.put(secret, Set.copyOf(kinds)));
            return new Flow(new DeployedFlow(def.id(), recipe.title(), name, version, commit, def.version(), def.deliveryMode(), hash, DeployedFlow.State.RUNNING),
                    hex, recipe, delivery, worker, consumed, null, Collections.unmodifiableMap(taken), inbound, null);
        } finally {
            if (!built) {
                delivery.stop(Duration.ZERO);   // nothing was delivered yet: the stop completes at once, and the close after it
                delivery.close();
                if (worker != null) {
                    worker.stop();
                    worker.close();
                }
            }
        }
    }

    /**
     * The node's live handles ({@link Secrets#handle}; an endpoint's, which the deploy checked, {@link Secrets#live}), each
     * reference named and its use added to {@code uses}, null for none; off the node, its placeholders.
     */
    private SecretSource source(Map<String, Set<Secret.Kind>> uses) {
        return new SecretSource() {
            @Override
            public Secret handle(String reference, Set<Secret.Kind> kinds) {
                named.add(reference);
                Secret handle = config.secrets().handle(reference, kinds);
                if (uses != null) use(uses, Secrets.name(reference), kinds);
                return handle;
            }

            @Override
            public Secret endpoint(String reference, Set<Secret.Kind> kinds) {   // checked as the deploy read the endpoint
                named.add(reference);
                Secret handle = config.secrets().live(reference, kinds);
                if (uses != null) use(uses, Secrets.name(reference), kinds);
                return handle;
            }

            @Override
            public boolean placeholders() {
                return config.secrets().placeholders();
            }
        };
    }

    /** The secrets {@code flows} use, by each flow's local id. */
    private static Map<String, Map<String, Set<Secret.Kind>>> uses(List<Flow> flows) {
        Map<String, Map<String, Set<Secret.Kind>>> uses = new TreeMap<>();
        flows.forEach(f -> uses.put(local(f.flow()), f.uses()));
        return uses;
    }

    /** The kinds a reference takes in an option that is no secret field: a plain value. */
    private static final Set<Secret.Kind> PLAIN = EnumSet.of(Secret.Kind.VALUE);

    /** The ids of the endpoints {@code def} names: its in endpoint, then those it sends to. */
    private static List<String> endpointsOf(FlowDefinition def) {
        List<String> ids = new ArrayList<>();
        ids.add(def.fromEndpoint());
        ids.addAll(def.referencedEndpoints());
        return ids;
    }

    /** {@code name}'s use added to {@code uses}: the kinds every use of it takes, the kinds of an earlier one narrowed to these. */
    private static void use(Map<String, Set<Secret.Kind>> uses, String name, Set<Secret.Kind> kinds) {
        uses.merge(name, EnumSet.copyOf(kinds), (before, now) -> {
            EnumSet<Secret.Kind> both = EnumSet.copyOf(before);
            both.retainAll(now);
            return both;
        });
    }

    /** Hands {@code found} every string of {@code value}, at any depth of its maps and lists, that starts with {@code secret://}. */
    private static void references(Object value, java.util.function.Consumer<String> found) {
        if (value instanceof JsonObject object) {
            object.forEach(e -> references(e.getValue(), found));
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(v -> references(v, found));
        } else if (value instanceof JsonArray array) {
            array.forEach(v -> references(v, found));
        } else if (value instanceof List<?> list) {
            list.forEach(v -> references(v, found));
        } else if (value instanceof String reference && reference.startsWith(Secrets.SCHEME)) {
            found.accept(reference);
        }
    }

    /**
     * The in endpoint {@code from} with the flow's qualified id and its maxBodyBytes, as the flow's hash covers it and as
     * consumers of the release before got it.
     */
    private static EndpointConfig consumed(EndpointConfig from, FlowDefinition def) {
        Map<String, Object> options = new HashMap<>(from.options());
        options.put("flow", def.id());
        options.put("maxBodyBytes", def.maxBodyBytes());
        return new EndpointConfig(from.name(), from.uri(), options);
    }

    /**
     * Builds the consumer of each of {@code flows} (the added and changed ones) and returns their copies with it, in order; one the
     * component refuses, or whose {@code polledPlace} throws, an {@link Error} included, is one line added to {@code problems}. Each consumer runs in its
     * {@link RestartingConsumer}, which builds every later one from the same endpoint and handler, its start and its wait for the
     * stop of the one before bounded by the node's stop deadline. An endpoint that receives on one node at a time — its component
     * names a place it polls ({@code Component.polledPlace}, an adapter's for a side that connects or polls) — runs each generation
     * as a {@link HeldConsumer} on the node's holding of its place: the sender's connection key and that place for an adapter,
     * the component's polled place for a legacy one; its revision is the flow's hash. An input in rounds runs each generation as a
     * {@link RoundsConsumer}, which holds its place for one round at a time. Its consumer takes a message only while
     * its gate is open: an adapter's input asks the gate itself ({@code InputGate}), a legacy component's handler asks it before
     * the flow, and an at-least-once save asks it once more as its last check ({@link Delivery#holding}). Nothing is started: a
     * consumer never started is never stopped.
     *
     * <p>Built by an install ({@code opening} given), each consumer is shut until the install opens its flow: an adapter's input
     * refuses {@code busy} ({@link AdapterComponent#consumer(Inbound, Function, BooleanSupplier)}), a legacy component's entry
     * does ({@link Opening#entry}), and an exclusive input's start barrier answers barred, so no generation of it is granted its
     * place; a legacy listener built only on the default bridge is started at the opening instead ({@link #start}). With
     * {@code eager} the first consumer of a legacy component is built here, its refusal a problem line; without it, as for a
     * way in opened again, the first attempt builds it.
     */
    private List<Flow> consumers(List<Flow> flows, List<String> problems, @Nullable Opening opening, boolean eager) {
        List<Flow> with = new ArrayList<>(flows.size());
        for (Flow f : flows) {
            EndpointConfig from = f.from();
            FlowDefinition def = f.recipe().def();
            Component component = components.get(from.scheme());
            Optional<AdapterUse> sender = def.sender().filter(use -> use.connection().isPresent());
            try {
                Supplier<Inbound> inbound;
                Optional<String> place;
                Consumer checked = null;
                if (sender.isPresent()) {   // each build reads the environment as it is then: a start fails while its connection cannot serve
                    Optional<String> polled = NamedChecks.polled(component, def, sender.get());
                    String key = sender.get().connection().orElseThrow();
                    place = polled.map(p -> component instanceof AdapterComponent ? key + " " + p : p);
                    inbound = () -> inbound(def, sender.get(), component);
                } else {
                    Inbound in = EndpointUse.inbound(component.forms(), from, def.id(), def.maxBodyBytes(), f.secrets().endpoints());
                    place = Objects.requireNonNull(component.polledPlace(in), "polledPlace answered null");
                    inbound = () -> in;
                    if (eager) checked = consumerOf(component, def.id(), f.delivery(), opening).apply(in);   // a refusal is this deploy's problem line
                }
                Consumer first;
                Supplier<Consumer> fresh;
                if (place.isPresent()) {
                    String held = place.get();
                    String revision = f.flow().hash();
                    // its generations are granted the place only once the flow is open: their inputs are born open
                    Function<BooleanSupplier, Consumer> build = open -> consumerOf(component, def.id(), gated(component, f.delivery(), open), null).apply(inbound.get());
                    Inputs.Placed row = placed(f, held);
                    fresh = () -> {
                        BarrierWait wait = new BarrierWait(f.id(), held, revision, clock, config.stopDeadline());
                        Supplier<Future<Optional<Duration>>> asked = () -> opening != null && !opening.isOpen(f.id())
                                ? Future.succeededFuture(Optional.empty())   // barred until the install opens the flow
                                : wait.answered(barrier(row, "sha256:" + f.dir()));
                        return row.mode() == Mode.ROUNDS
                                ? new RoundsConsumer(f.id(), config.nodeId(), held, revision, row.schedule(), places, asked, build,
                                        fence, config.stopDeadline(), HOLDING_TICK, timer, t -> scrubber().failure(t))
                                : new HeldConsumer(f.id(), config.nodeId(), held, revision, places, asked, build,
                                        fence, config.stopDeadline(), HOLDING_TICK, timer, t -> scrubber().failure(t));
                    };
                    first = eager ? fresh.get() : null;
                } else {
                    fresh = () -> consumerOf(component, def.id(), f.delivery(), opening).apply(inbound.get());
                    first = checked;
                }
                with.add(f.with(new RestartingConsumer(f.id(), first, fresh, config.stopDeadline(), timer, clock, t -> scrubber().failure(t)), place.orElse(null)));
            } catch (RuntimeException | Error refused) {   // an Error too: a way in opened again that does not build is listed, never left running unlisted
                problems.add("flow '" + local(f.flow()) + "' does not build: " + reason(refused));
            }
        }
        return with;
    }

    /**
     * The consumers {@code component} builds for the flow {@code flow}: an adapter's takes each message itself, a legacy one's enters
     * through an entry. With {@code opening} given, each is shut until the opening opens the flow: an adapter's input refuses
     * {@code busy}, and so does a legacy component's entry, unless the component is built only on the default bridge, whose start
     * waits for the opening instead ({@link #bridged}).
     */
    private static Function<Inbound, Consumer> consumerOf(Component component, String flow, Function<Envelope, Future<Ack>> handler,
                                                          @Nullable Opening opening) {
        if (component instanceof AdapterComponent adapter) {
            return opening == null ? in -> adapter.consumer(in, handler) : in -> adapter.consumer(in, handler, () -> opening.isOpen(flow));
        }
        return entering(component, opening == null || bridged(component) ? Entries.admitting(flow, handler) : opening.entry(flow, handler));
    }

    /**
     * Whether {@code component} is a legacy one built only on {@link Component#consumer(Inbound, Function)}: its consumer stores a
     * body before it enters ({@link Component#consumer(Inbound, Entry)}'s default), so a shut entry would come too late.
     */
    private static boolean bridged(Component component) {
        if (component instanceof AdapterComponent) return false;
        try {
            return component.getClass().getMethod("consumer", Inbound.class, Entry.class).getDeclaringClass() == Component.class;
        } catch (NoSuchMethodException absent) {
            return false;
        }
    }

    /**
     * The handler of one generation of an input that receives on one node at a time, whose gate is {@code open}: {@code delivery},
     * whose at-least-once save checks the gate as its last check; a legacy component's checks it first too, refusing {@code BUSY}
     * while it is closed. An adapter's input checks it itself, at the arrival and before the flow.
     */
    private static Function<Envelope, Future<Ack>> gated(Component component, Delivery delivery, BooleanSupplier open) {
        Function<Envelope, Future<Ack>> held = delivery.holding(open);
        if (component instanceof AdapterComponent) return held;
        return e -> open.getAsBoolean() ? held.apply(e) : Future.failedFuture(Intake.notHeld());
    }

    /**
     * The start barrier of the generation of a flow whose exclusive input is {@code input} ({@link Inputs#barrier}); while it is
     * barred, the row of its place is made when it has none and the package's record has the {@code content} the generation was
     * built from ({@link DeploymentStore#ensureInput}): an input deployed before deploys wrote them.
     */
    private Future<Optional<Duration>> barrier(Inputs.Placed input, String content) {
        return inputs.barrier(input.flow(), input.revision(), input.place()).compose(answer -> {
            if (answer.isPresent()) return Future.succeededFuture(answer);
            String name = input.flow().substring(0, input.flow().indexOf('/'));
            return records.ensureInput(name, content, input).map(answer);
        });
    }

    /**
     * Why the flow {@code id}, whose from endpoint {@code component} serves, cannot run its delivery mode over the exchange of
     * that adapter's receive side: one way takes no sync flow, and request and reply only a sync one. Empty when it can, and
     * for a legacy component or no component, whose exchange is unknown.
     */
    static Optional<String> exchangeProblem(String id, FlowDefinition def, @Nullable Component component) {
        if (!(component instanceof AdapterComponent adapter)) return Optional.empty();
        Optional<Exchange> exchange = adapter.description().receive().map(ReceiveSide::exchange);
        if (exchange.isEmpty() || exchange.get() == Exchange.BOTH) return Optional.empty();
        boolean sync = "sync".equals(def.deliveryMode());
        if (exchange.get() == Exchange.ONE_WAY && sync) {
            return Optional.of("flow '" + id + "' is sync, but adapter '" + adapter.scheme() + "' receives one way: it has no answer to give its caller");
        }
        if (exchange.get() == Exchange.REQUEST_REPLY && !sync) {
            return Optional.of("flow '" + id + "' is " + def.deliveryMode() + ", but adapter '" + adapter.scheme()
                    + "' receives a request and answers it: only a sync flow gives the answer");
        }
        return Optional.empty();
    }

    /**
     * Why the flow {@code id} of {@code schemaVersion: 1}, whose from endpoint {@code component} serves, cannot run: its adapter
     * receives in rounds, whose schedule only a flow of {@code schemaVersion: 2} gives ({@code from.schedule}). Empty for a flow of
     * {@code schemaVersion: 2}, whose sender's checks cover it, and for any other component.
     */
    static Optional<String> roundsProblem(String id, FlowDefinition def, @Nullable Component component) {
        if (def.sender().isPresent() || !(component instanceof AdapterComponent adapter) || adapter.receiveMode().orElse(null) != Mode.ROUNDS) {
            return Optional.empty();
        }
        return Optional.of("flow '" + id + "' consumes from endpoint '" + def.fromEndpoint() + "' of the adapter '" + adapter.scheme()
                + "', which receives in rounds: name that adapter in a flow of schemaVersion 2, with its from.schedule");
    }

    /** The consumers {@code component} builds, each entering through {@code entry}. */
    private static Function<Inbound, Consumer> entering(Component component, Entry entry) {
        return in -> component.consumer(in, entry);
    }

    /**
     * What the sender {@code sender} of the flow {@code def}, through {@code component}, gets from the connection it names as the
     * environment holds it now: the connection's values, each secret field a live handle, and the sender's settings with the
     * flow form's defaults.
     *
     * @throws CannotServe the connection cannot serve the sender: its message names the connection and why, never a value
     */
    private Inbound inbound(FlowDefinition def, AdapterUse sender, Component component) {
        String key = sender.connection().orElseThrow();
        Environment.Snapshot snapshot = environment.current();
        Optional<Reason> problem = Serving.problem(snapshot, key, sender.adapter(), Direction.IN, components, config.secrets(), true);
        if (problem.isPresent()) throw new CannotServe("connection '" + key + "' cannot serve the sender: " + problem.get().text());
        ConnectionState.Values values = (ConnectionState.Values) snapshot.connection(key).orElseThrow();
        Connection connection = Serving.connection(key, sender.adapter(), component.forms(), Direction.IN, values.values(), config.secrets(), named::add);
        Map<String, Object> settings = new LinkedHashMap<>(component.forms().flow().defaults(Direction.IN));
        settings.putAll(sender.settings());
        return new Inbound(def.id(), Optional.of(connection), settings, def.maxBodyBytes());
    }

    /** A sender's connection cannot serve it: its start fails, and is tried again by the restart's rule, at a deploy too. */
    private static final class CannotServe extends IllegalStateException {
        CannotServe(String message) {
            super(message);
        }
    }

    /**
     * What a deploy reads, under the pool's lock, of the pool's committed records and of the environment: the connections every
     * deployed and retiring flow reaches, and the snapshot this node holds. Under the pool's lock they are read on the lock's own
     * connection, never one of the work pool; a check, which holds no lock, reads the store.
     *
     * @throws DeployRefusedException {@link Kind#BUSY} when the store does not answer within the stop deadline
     */
    private NamedChecks.Pooled pooled() throws DeployRefusedException {
        PoolLock held = poolLock;
        Future<List<DeploymentStore.ConnectionUse>> uses = bounded(held != null ? held.connectionUses() : records.connectionUses(),
                "the read of the pool's connection uses");
        uses.otherwiseEmpty().await();
        if (uses.failed()) throw refused(Kind.BUSY, RefusalCode.POOL_BUSY, "the pool's connection uses could not be read: " + reason(uses.cause()), Map.of());
        return new NamedChecks.Pooled(environment.name(), environment.current(), uses.result());
    }

    /**
     * An activation: the consumer of each running flow whose sender names a connection that {@code snapshot} holds otherwise than
     * the snapshot before (set or not, its version, stopped or not) starts again at once ({@link RestartingConsumer#restart}); so
     * does that of a flow an install started and has not listed yet, or of a way in a refused install opened again ({@link #pending}).
     * The consumers of an install are registered before they start, under the same lock, so none keeps a connection's state an
     * activation has passed.
     */
    private void activated(Environment.Snapshot snapshot) {
        synchronized (activations) {
            Environment.Snapshot before = seen;
            seen = snapshot;
            Set<RestartingConsumer> restarted = Collections.newSetFromMap(new IdentityHashMap<>());
            Stream.concat(deployed.values().stream().flatMap(d -> d.flows().stream()), pending.stream()).forEach(f -> {
                Optional<String> key = f.recipe() == null ? Optional.empty() : f.recipe().def().sender().flatMap(AdapterUse::connection);
                if (key.isEmpty() || f.consumer() == null || !f.runs()) return;
                if (!state(before, key.get()).equals(state(snapshot, key.get())) && restarted.add(f.consumer())) f.consumer().restart();
            });
        }
    }

    /** What of the connection {@code key} in {@code snapshot} a sender's restart follows: its version and its stop; empty when absent. */
    private static Optional<DeploymentStore.Reached> state(Environment.Snapshot snapshot, String key) {
        return snapshot.connection(key).map(c -> new DeploymentStore.Reached(c.version(), c.stopped().isPresent()));
    }

    /**
     * The stop of an undeploy, and of drains that ended: every flow of {@code retiring} at once — stopped with the node's stop deadline, then closed
     * ({@link #stopAndClose}); a stop that fails, throws or does not complete in time is logged ({@code why} it stopped) and counts as settled, and keeps
     * no other flow from its stop. Returns once every one has settled. Never throws.
     */
    private void retire(List<Flow> retiring, String why) {
        List<Future<Void>> settled = new ArrayList<>(retiring.size());
        for (Flow f : retiring) {
            Future<Void> retired = stopAndClose(f, config.stopDeadline());
            settled.add(retired.onFailure(failed -> log(System.Logger.Level.WARNING, "flow '" + f.id() + "' did not stop cleanly as " + why + ": "
                    + failed, failed)).otherwiseEmpty());
        }
        Future.join(settled).await();   // never fails: each settled one is otherwiseEmpty
    }

    /**
     * The close of an install: the consumer of each of {@code flows}, the flows it replaces or removes, stops — which frees its
     * listener, its path, its address or its place — bounded by the node's stop deadline, while their workers and deliveries go
     * on with what they hold. Returns once every stop settled; one that fails or passes the deadline is a WARNING. Never throws.
     */
    private void closeWaysIn(List<Flow> flows) {
        List<Future<Void>> settled = new ArrayList<>(flows.size());
        for (Flow f : flows) {
            settled.add(Future.<Void>future(done -> bounded(stopConsumer(f), "flow '" + f.id() + "': its consumer's stop").onComplete(done))
                    .onFailure(failed -> log(System.Logger.Level.WARNING, "flow '" + f.id() + "': its way in did not close cleanly as a deploy replaced it: "
                            + failed, failed)).otherwiseEmpty());
        }
        Future.join(settled).await();   // never fails: each settled one is otherwiseEmpty
    }

    /**
     * The retire of an install, once what it brings is open: as {@link #retire}, but the install waits for it only within the node's
     * stop deadline, and no consumer is stopped again: the close stopped each of them and reported a stop that did not settle. What has not settled by then is a WARNING and is kept for the node's {@link #close}, which waits for it. Never throws.
     */
    private void retireWithin(List<Flow> flows, String why) {
        List<Future<Void>> settled = new ArrayList<>(flows.size());
        for (Flow f : flows) {
            settled.add(stopAndClose(f, config.stopDeadline(), false).onFailure(failed -> log(System.Logger.Level.WARNING, "flow '" + f.id() + "' did not stop "
                    + "cleanly as " + why + ": " + failed, failed)).otherwiseEmpty());
        }
        Future<Void> all = Future.join(settled).mapEmpty();
        try {
            bounded(all, "the retire of what a deploy replaced").otherwiseEmpty().await();
        } catch (RuntimeException failed) {   // its bound could not be armed: not waited for
            log(System.Logger.Level.WARNING, "what a deploy replaced retires without waiting for it: " + failed, failed);
        }
        if (all.isComplete()) return;
        late.add(all);
        log(System.Logger.Level.WARNING, "what a deploy replaced has not closed within the stop deadline; the node's shutdown waits for it");
    }

    /** {@code flows}, started and not yet listed, are reached by an activation ({@link #activated}) until {@link #settled}. */
    private void pending(List<Flow> flows) {
        synchronized (activations) {
            pending.addAll(flows);
        }
    }

    /** How many flows an activation reaches outside the listing: those an install started and has not listed or discarded yet. */
    int pendingFlows() {
        synchronized (activations) {
            return pending.size();
        }
    }

    /** {@code flows} are listed now, or discarded: an activation reaches them through the listing only. */
    private void settled(List<Flow> flows) {
        synchronized (activations) {
            flows.forEach(pending::remove);
        }
    }

    /**
     * The drain of {@code f}, a running at-least-once flow that an install's version runs no longer at-least-once, built from what
     * its mark copies and started shut under {@code opening}: for a deploy from git, the pool's record of the package as the pool's
     * lock read it, which its record's write copies into the mark; for a restore or a follow, the pool's mark of the flow, or none
     * when the pool holds no mark of it (its rows are gone, or the tick builds the drain of a later mark). A package with no record
     * of the pool to copy, deployed with no origin, drains through the flow built again from the directory it was built from, its
     * endpoints' references resolved anew.
     *
     * @throws DeployRefusedException the drain does not build or start: the install is refused
     */
    private @Nullable Flow drainFor(Flow f, boolean restoring, Opening opening) throws DeployRefusedException, IOException {
        PoolLock held = poolLock;
        DeploymentRecord copy = restoring ? restoringMarks.get(f.id())
                : held == null ? null : held.snapshot().records().stream().filter(r -> r.name().equals(f.flow().pkg())).findFirst().orElse(null);
        if (copy != null) return drainOf(f.id(), copy, opening);
        if (restoring) return null;
        List<String> problems = new ArrayList<>();
        Recipe fresh = resolvedAnew(f.recipe(), problems);
        Flow drain = fresh == null ? null : rebuild(f, fresh, config.dataDir().resolve("packages").resolve(f.flow().pkg()), problems, opening);
        if (drain == null) throw invalid(f.flow().pkg(), problems);
        try {
            drain.worker().start();
        } catch (RuntimeException failed) {
            dropBuilt(drain).await();
            throw refused(Kind.FAILED, RefusalCode.FLOW_DID_NOT_START, "the drain of flow '" + f.id() + "' did not start: " + reason(failed), Map.of("flow", f.id()));
        }
        return drain;
    }

    /**
     * The start of an install: starts {@code flows} at once — each consumer, its start bounded by the node's stop deadline on the node's timer
     * ({@link RestartingConsumer#start}), then, once it started, its worker (as worker {@code nodeId}) — and returns once every
     * start settled, each flow with its outcome, in order: a consumer start that failed, threw or had not completed at the deadline
     * is a failure, and so is a worker start that threw (it runs inside the flow's start future, never in a listener). With
     * {@code retry} a consumer start that failed is no failure of the flow: its consumer is tried again
     * ({@link RestartingConsumer#retry}; the flow is listed RESTARTING meanwhile) and its worker starts all the same. A consumer
     * whose start had not completed at the deadline is stopped once that start completes: no stop meets a consumer still starting.
     * Once every start settled, the producer of each connection a flow that started sends through is built in the background
     * ({@link EnvironmentSends#prebuild}), never waited for. A flow an install brings ({@code opening} given) starts shut: its
     * consumer and its worker take nothing until the install opens it, and a legacy listener built only on the default bridge is
     * not started here but at the opening ({@link #opened}).
     */
    private List<Start> start(List<Flow> flows, boolean retry, @Nullable Opening opening) {
        List<Future<Void>> calls = new ArrayList<>(flows.size());
        List<Future<Void>> started = new ArrayList<>(flows.size());
        for (Flow f : flows) {
            Future<Void> call = startsAtOpening(f, opening) || f.place() == null && !unbarred(f, true) ? Future.succeededFuture()   // started later
                    : Future.future(done -> f.consumer().start().onComplete(done));
            calls.add(call);
            // the worker starts inside the flow's start future: a throw fails it, the flow's failed start, where a
            // listener's throw would be lost
            started.add(call.transform(consumer -> {
                boolean again = retry || consumer.failed() && (consumer.cause() instanceof CannotServe || consumer.cause() instanceof HeldConsumer.StillHeld);
                if (consumer.failed() && !again) return Future.failedFuture(consumer.cause());
                if (consumer.failed()) f.consumer().retry(consumer.cause());
                if (f.worker() != null) f.worker().start();
                return Future.succeededFuture();
            }));
        }
        Future.join(started).otherwiseEmpty().await();
        List<Start> outcome = new ArrayList<>(flows.size());
        for (int i = 0; i < flows.size(); i++) {
            Future<Void> call = calls.get(i);
            boolean again = retry || call.cause() instanceof CannotServe || call.cause() instanceof HeldConsumer.StillHeld;
            outcome.add(new Start(flows.get(i), started.get(i).cause(), again && call.failed() ? call.cause() : null));
        }
        for (Start s : outcome) {
            if (s.failure() != null || s.flow().recipe() == null) continue;
            for (AdapterUse use : s.flow().recipe().def().sends()) use.connection().ifPresent(key -> sends.prebuild(key, use.adapter()));
        }
        return outcome;
    }

    /** Whether the consumer of {@code f}, which an install brings through {@code opening}, starts at the opening rather than shut. */
    private boolean startsAtOpening(Flow f, @Nullable Opening opening) {
        return opening != null && f.consumer() != null && f.place() == null && bridged(components.get(f.from().scheme()));
    }

    /**
     * Opens {@code f}, a flow or a drain the install that holds {@code opening} brought, once its record is written: its gate
     * opens — its worker's fence, its entry, its input — its workers are woken to claim what waits, the generation of its
     * exclusive input asks its start barrier again at once rather than a period later ({@link Claimer#opened}), and a consumer that starts at
     * the opening ({@link #startsAtOpening}) starts, once its start barrier is clear, tried again while it fails. Returns that
     * start, which fails as the start does, or a completed future when nothing starts now. Never throws: a wake that throws is a
     * WARNING, and the worker's next tick claims.
     */
    private Future<Void> opened(Flow f, Opening opening) {
        opening.open(f.id());
        if (f.place() != null) places.of(f.place()).ifPresent(Claimer::opened);
        if (f.worker() != null) {
            try {
                workers.wake(f.id());
            } catch (RuntimeException | Error failed) {
                log(System.Logger.Level.WARNING, "flow '" + f.id() + "' opened, but its worker could not be woken; its next tick claims: " + failed, failed);
            }
        }
        if (!startsAtOpening(f, opening)) return Future.succeededFuture();
        try {
            if (!unbarred(f, false)) return Future.succeededFuture();   // it starts once its barrier clears
            return Future.<Void>future(done -> f.consumer().start().onComplete(done)).onFailure(failed -> f.consumer().retry(failed));
        } catch (RuntimeException failed) {
            f.consumer().retry(failed);
            return Future.succeededFuture();
        }
    }

    /** The exclusive input of each flow of {@code flows} that runs one, a place once: the rows a deploy's record writes. */
    private static List<Inputs.Placed> exclusive(List<Flow> flows) {
        Map<String, Inputs.Placed> byPlace = new LinkedHashMap<>();
        for (Flow f : flows) {
            if (f.place() != null && f.runs()) byPlace.putIfAbsent(f.place(), placed(f, f.place()));
        }
        return List.copyOf(byPlace.values());
    }

    /**
     * The row of the flow {@code f}'s exclusive input at {@code place}: in rounds when its sender gives a schedule, which a flow
     * gives exactly for an adapter that receives in rounds; else one lasting connection.
     */
    private static Inputs.Placed placed(Flow f, String place) {
        Schedule schedule = f.recipe().def().sender().flatMap(AdapterUse::schedule).orElse(null);
        return new Inputs.Placed(place, f.id(), f.flow().hash(), schedule == null ? Mode.CONNECTION : Mode.ROUNDS, schedule);
    }

    /**
     * Whether the consumer of {@code f}, whose input is not exclusive, may start now: its start barrier is clear with no wait
     * ({@link Inputs#barrier}). Otherwise its start comes on a virtual thread of its own once the barrier cleared and its wait
     * passed, asked every {@link #HOLDING_TICK}: an older generation of the flow still holds its exclusive input on some node, or
     * the deploy that makes this generation has not committed yet. A start that fails then is tried again
     * ({@link RestartingConsumer#retry}); one after the flow's stop does nothing. A barrier that cannot be read bars it, and so
     * does one whose reading has not answered within the node's stop deadline: an install never waits longer for it. With
     * {@code onLock}, before an install's record is sent, the first reading is made on the pool lock's connection while the
     * deploy holds it; otherwise on the node's inputs.
     */
    private boolean unbarred(Flow f, boolean onLock) {
        PoolLock held = onLock ? poolLock : null;   // a deploy reads it on the lock's own connection, never waiting for the work pool
        BarrierWait barred = new BarrierWait(f.id(), null, f.flow().hash(), clock, config.stopDeadline());
        String reading = "the reading of the start barrier of flow '" + f.id() + "'";
        Future<Optional<Duration>> answer = Future.future(p -> barred.answered(bounded(held != null ? held.barrier(f.id(), f.flow().hash(), null)
                : inputs.barrier(f.id(), f.flow().hash(), null), reading)).onComplete(p));
        answer.otherwiseEmpty().await();
        if (answer.succeeded() && answer.result().filter(Duration::isZero).isPresent()) return true;
        Thread.ofVirtual().name("rail8-barrier-" + f.id()).start(() -> {
            Optional<Duration> wait = answer.succeeded() ? answer.result() : Optional.empty();
            while (wait.isEmpty()) {
                if (f.consumer().stopped()) return;
                Promise<Void> later = Promise.promise();
                timer.schedule(HOLDING_TICK, () -> later.tryComplete());
                later.future().await();
                Future<Optional<Duration>> again = Future.future(p -> barred.answered(bounded(inputs.barrier(f.id(), f.flow().hash(), null), reading))
                        .onComplete(p));
                again.otherwiseEmpty().await();
                wait = again.succeeded() ? again.result() : Optional.empty();
            }
            if (wait.get().isPositive()) {
                Promise<Void> passed = Promise.promise();
                timer.schedule(wait.get(), () -> passed.tryComplete());
                passed.future().await();
            }
            Future<Void> call = Future.future(done -> f.consumer().start().onComplete(done));
            call.otherwiseEmpty().await();
            if (call.failed()) f.consumer().retry(call.cause());
        });
        return false;
    }

    /**
     * Stops the flow {@code f}: its worker first (no round starts while its consumer stops), then its consumer, if one was built,
     * and its delivery with {@code deadline} together — the consumer's stop bounded by the node's stop deadline from the moment the
     * delivery stopped ({@link #bounded}: the answers it waits for end by then). Completes when all three have settled, failed with
     * the first failure; a worker stop that throws is one, and does not keep the consumer and the delivery from stopping.
     */
    private Future<Void> stop(Flow f, Duration deadline) {
        return stop(f, deadline, true);
    }

    private Future<Void> stop(Flow f, Duration deadline, boolean withConsumer) {
        Future<Void> worker = f.worker() == null ? Future.succeededFuture() : Future.future(stopped -> {
            f.worker().stop();
            stopped.complete();
        });
        Future<Void> consumer = withConsumer ? stopConsumer(f) : Future.succeededFuture();
        Future<Void> delivery = f.delivery().stop(deadline);
        return Future.join(worker, delivery, delivery.transform(stopped -> bounded(consumer, "flow '" + f.id() + "': its consumer's stop"))).mapEmpty();
    }

    /** Stops the consumer of {@code f}, if one was built; one that throws fails the future. */
    private static Future<Void> stopConsumer(Flow f) {
        return f.consumer() == null ? Future.succeededFuture() : Future.future(done -> f.consumer().stop().onComplete(done));
    }

    /** Stops {@code flows} at once ({@link #stop(Flow, Duration)}); completes when every one has settled, failed with the first failure in flow order. */
    private Future<Void> stop(List<Flow> flows, Duration deadline) {
        return Future.join(flows.stream().map(f -> stop(f, deadline)).toList()).mapEmpty();
    }

    /**
     * Closes the producers of {@code flows}: each delivery's once it stopped, awaited; each worker's asked, not awaited
     * ({@link Flow#close}; the node's shutdown waits for it in {@link #drain}). Never fails, a failed producer close is logged.
     */
    private static Future<Void> close(List<Flow> flows) {
        return Future.all(flows.stream().map(Flow::close).toList()).mapEmpty();
    }

    /**
     * The node's shutdown wait for the workers of {@code flows}: once {@code stopped} settled, each worker's close —
     * complete once its items settled in the work queue and its producers closed ({@link FlowWorker#close}) — bounded by the
     * node's stop deadline from now ({@link #bounded}), every flow on a bound of its own. Completes once every one closed or
     * passed its bound: one WARNING per flow whose worker had not closed by then, naming its count of unsettled items — their
     * work rows stay claimed, never settled or deleted here, and run again once their lease ran out. Never fails: a worker's
     * close never fails, and never throws once its {@link FlowWorker#stop} ran — {@link #stop(Flow, Duration)} calls it before
     * this, and it sets its flag before anything that could throw — so a bound fails only with its deadline.
     */
    private Future<Void> drain(List<Flow> flows, Future<Void> stopped) {
        return Future.join(flows.stream().filter(f -> f.worker() != null).map(f -> drain(f, stopped)).toList()).mapEmpty();
    }

    private Future<Void> drain(Flow f, Future<Void> stopped) {
        return bounded(stopped.transform(s -> f.worker().close()), "flow '" + f.id() + "': its worker's items in flight")
                .onFailure(late -> log(System.Logger.Level.WARNING, "flow '" + f.id() + "' closes with " + f.worker().unsettled() + " unsettled item(s) as "
                        + "the node shuts down: their work rows stay claimed and run again once their lease ran out: " + late, late))
                .otherwiseEmpty();
    }

    /**
     * Stops flows built and not to run on — {@code started} ones within the node's stop deadline, {@code others} at once (a zero
     * deadline, cancelling what is in flight) — and closes each once it stopped ({@link #stopAndClose}); every flow is stopped
     * whatever another's stop does, and one that does not stop cleanly is a WARNING naming it. Returns once every one has settled:
     * the first failure, in that order, or null — a refusal adds it as suppressed. Never throws.
     */
    private Throwable discard(List<Flow> started, List<Flow> others) {
        List<Future<Void>> settled = new ArrayList<>(started.size() + others.size());
        for (Flow f : started) settled.add(discard(f, config.stopDeadline()));
        for (Flow f : others) settled.add(discard(f, Duration.ZERO));
        Future<?> all = Future.join(settled);
        all.otherwiseEmpty().await();
        return all.cause();
    }

    private Future<Void> discard(Flow f, Duration deadline) {
        return stopAndClose(f, deadline)
                .onFailure(failed -> log(System.Logger.Level.WARNING, "flow '" + f.id() + "', built and not to run on, did not stop cleanly: " + failed, failed));
    }

    /**
     * Stops {@code f} ({@link #stop(Flow, Duration)}) and closes it once that stop settled ({@link Flow#close}); never throws: a
     * stop that throws (its delivery's stop may) fails the future instead, and nothing is closed then.
     */
    private Future<Void> stopAndClose(Flow f, Duration deadline) {
        return stopAndClose(f, deadline, true);
    }

    /** As {@link #stopAndClose(Flow, Duration)}; when {@code withConsumer} is false the consumer is left alone: its stop was made and reported already. */
    private Future<Void> stopAndClose(Flow f, Duration deadline, boolean withConsumer) {
        return Future.future(done -> stop(f, deadline, withConsumer).eventually(f::close).onComplete(done));
    }

    /**
     * {@code call} bounded by the node's stop deadline on the node's timer: completes as {@code call} does, or fails with a
     * {@link TimeoutException} ("{@code what} did not complete within the stop deadline ...") when the deadline comes first.
     */
    private <T> Future<T> bounded(Future<T> call, String what) {
        Promise<T> bounded = Promise.promise();
        Duration deadline = config.stopDeadline();
        Timer.Cancellable bound = timer.schedule(deadline, () -> bounded.tryFail(new TimeoutException(what + " did not complete within the stop deadline " + deadline)));
        call.onComplete(done -> {
            bound.cancel();
            if (done.succeeded()) bounded.tryComplete(done.result());
            else bounded.tryFail(done.cause());
        });
        return bounded.future();
    }

    /** The node's own wait for a call passed before the call answered. */
    private static final class WaitPassed extends TimeoutException {
        WaitPassed(String message) {
            super(message);
        }
    }

    /**
     * {@code call} made once its bound, {@code deadline} on the node's timer, is armed: completes as the call does, or fails with
     * a {@link TimeoutException} ("{@code timedOut} &lt;deadline&gt;") when the deadline comes first. A timer that refuses the
     * bound fails it at once, and the call is never made.
     */
    private <T> Future<T> armedFirst(Supplier<Future<T>> call, Duration deadline, String timedOut) {
        Promise<T> bounded = Promise.promise();
        Timer.Cancellable bound;
        try {
            bound = timer.schedule(deadline, () -> bounded.tryFail(new WaitPassed(timedOut + " " + deadline)));
        } catch (RuntimeException refused) {
            return Future.failedFuture(refused);
        }
        Future.<T>future(done -> call.get().onComplete(done)).onComplete(done -> {
            bound.cancel();
            if (done.succeeded()) bounded.tryComplete(done.result());
            else bounded.tryFail(done.cause());
        });
        return bounded.future();
    }

    /**
     * How long a deploy waits for its record's write and an undeploy for its delete: twice the stop deadline, the store's own
     * bound, so a write the store answers as known at its bound is known here too. It is counted in whole milliseconds, at least
     * one, as the node's timer counts a delay: even a stop deadline of zero or under a millisecond leaves it a tick later than
     * the store's bound.
     */
    private Duration recordWait() {
        return Duration.ofMillis(2 * Math.max(1L, config.stopDeadline().toMillis()));
    }

    /**
     * Whether a record's write or delete that failed with {@code cause} may have landed: the store said so
     * ({@link DeploymentStore.RecordUnknown}), or the node's wait ({@link #recordWait}) passed before the store answered.
     */
    private static boolean unknown(Throwable cause) {
        return cause instanceof DeploymentStore.RecordUnknown || cause instanceof WaitPassed;
    }

    /**
     * Runs the cleanup step {@code step} of a refused deploy; whatever it throws, an {@link Error} included, is added to
     * {@code failure} as suppressed: the refusal stays what is thrown, and the steps after it run all the same.
     */
    private static void cleanUp(Throwable failure, Cleanup step) {
        try {
            step.run();
        } catch (Throwable failed) {
            failure.addSuppressed(failed);
        }
    }

    /**
     * Deletes every directory of {@code packageDir} ({@code packages/<name>/}) not named in {@code kept}; each one that cannot be
     * deleted, or a list that fails, is a WARNING and the deploy stands.
     */
    private static void prune(String name, Path packageDir, Set<String> kept) {
        quietly("package '" + name + "': its directories could not be listed for pruning", () -> {
            List<Path> children;
            try (Stream<Path> list = Files.list(packageDir)) {
                children = list.toList();
            }
            for (Path child : children) {
                if (kept.contains(child.getFileName().toString())) continue;
                quietly("package '" + name + "': the directory " + child.getFileName() + " (neither current, previous, in use nor pinned) could not be deleted",
                        () -> deleteTree(child));
            }
        });
    }

    /** Runs {@code step}; its failure is a WARNING beginning with {@code what}. */
    private static void quietly(String what, Cleanup step) {
        try {
            step.run();
        } catch (IOException | RuntimeException failed) {
            LOG.log(System.Logger.Level.WARNING, what + ": " + failed, failed);
        }
    }

    // --- helpers

    private static DeployRefusedException refused(Kind kind, RefusalCode code, String error, Map<String, Object> values) {
        return new DeployRefusedException(kind, code, error, values, List.of());
    }

    private static DeployRefusedException badName(String name) {
        return refused(Kind.BAD_REQUEST, RefusalCode.BAD_REQUEST,
                "the package name '" + name + "' must be a lower-case letter, then at most 63 lower-case letters, digits and dashes", Map.of());
    }

    private static DeployRefusedException stopping() {
        return refused(Kind.STOPPING, RefusalCode.NODE_CLOSING, "the node is closing: it takes no deploy or undeploy", Map.of());
    }

    /** The refusal of a deploy or undeploy that finds the node's lock held: {@link #stopping} while closing, else {@link Kind#CONFLICT}. */
    private DeployRefusedException busy() {
        return closing ? stopping() : refused(Kind.CONFLICT, RefusalCode.DEPLOY_RUNNING, "another deploy or undeploy is running: try again once it is done", Map.of());
    }

    private static DeployRefusedException invalid(String name, List<String> problems) {
        return new DeployRefusedException(Kind.INVALID, RefusalCode.PACKAGE_INVALID, "package '" + name + "' is invalid: " + problems.size() + " problem(s)",
                Map.of("package", name, "count", problems.size()), problems);
    }

    /** The flow's id within its package: the qualified id without {@code <package>/}, as the package's problem lines name it. */
    private static String local(DeployedFlow flow) {
        return flow.id().substring(flow.pkg().length() + 1);
    }

    /** A problem line of a start that failed: {@code flow '<id>' <what>: <reason>}. */
    private static String problem(Start s, String what) {
        return "flow '" + s.flow().id() + "' " + what + ": " + reason(s.failure());
    }

    /** Logs {@code text} with every secret value replaced by its reference ({@link #scrubber}). */
    private void log(System.Logger.Level level, String text) {
        LOG.log(level, scrubber().text(text));
    }

    /** Logs {@code text} and {@code failure} with every secret value replaced by its reference ({@link #scrubber}). */
    private void log(System.Logger.Level level, String text, Throwable failure) {
        Scrubber scrubber = scrubber();
        LOG.log(level, scrubber.text(text), scrubber.failure(failure));
    }

    /**
     * The scrubber of the texts this node writes about its flows: a refusal and its problems, an audit row's error, a
     * {@code FAILED} package's problems, a restarting consumer's cause and every log line. It replaces the value each reference
     * handed to a step has now ({@link #named}, {@link Secrets#scrubbed}), each value the endpoints of a flow that runs or
     * drains here were built with ({@link Recipe#endpoints}), each value its consumer's handles read, earlier ones too, and each
     * value the deploy or restore at hand resolved for its candidates ({@link #candidates}).
     */
    private Scrubber scrubber() {
        Map<String, List<Object>> values = new LinkedHashMap<>();
        config.secrets().scrubbed(named).forEach((reference, each) -> values.put(reference, new ArrayList<>(each)));
        Stream.concat(deployed.values().stream().flatMap(d -> d.flows().stream()), draining.values().stream()).forEach(f -> {
            endpointValues(f.recipe(), f.recipe().written().keySet()).forEach((reference, each) -> values.computeIfAbsent(reference, r -> new ArrayList<>()).addAll(each));
            if (f.secrets() != null) f.secrets().seen().forEach((reference, each) -> values.computeIfAbsent(reference, r -> new ArrayList<>()).addAll(each));
        });
        candidates.forEach((reference, each) -> values.computeIfAbsent(reference, r -> new ArrayList<>()).addAll(each));
        return Scrubber.of(values);
    }

    /** The plain values the endpoints of {@code recipe} were built with, those {@code ids} names, by the reference each replaced. */
    private static Map<String, List<Object>> endpointValues(Recipe recipe, Collection<String> ids) {
        Map<String, List<Object>> values = new TreeMap<>();
        for (String id : ids) {
            EndpointConfig written = recipe.written().get(id);
            EndpointConfig built = recipe.endpoints().get(id);
            if (written != null && built != null) held(written.options(), built.options(), values);
        }
        return values;
    }

    /** The plain values the endpoints of {@code recipe}'s flow were built with: a redeploy keeps a running flow only when they are equal. */
    private static Map<String, List<Object>> endpointValues(Recipe recipe) {
        return endpointValues(recipe, endpointsOf(recipe.def()));
    }

    /** Each value of {@code built} at a place where {@code written} holds a {@code secret://} reference, added under that reference. */
    private static void held(Object written, Object built, Map<String, List<Object>> values) {
        if (written instanceof Map<?, ?> w && built instanceof Map<?, ?> b) {
            w.forEach((key, value) -> held(value, b.get(key), values));
        } else if (written instanceof JsonObject w && built instanceof JsonObject b) {
            w.forEach(e -> held(e.getValue(), b.getValue(e.getKey()), values));
        } else if (written instanceof List<?> w && built instanceof List<?> b && w.size() == b.size()) {
            for (int i = 0; i < w.size(); i++) held(w.get(i), b.get(i), values);
        } else if (written instanceof JsonArray w && built instanceof JsonArray b && w.size() == b.size()) {
            for (int i = 0; i < w.size(); i++) held(w.getValue(i), b.getValue(i), values);
        } else if (written instanceof String reference && reference.startsWith(Secrets.SCHEME) && built instanceof String value && !value.equals(reference)) {
            values.computeIfAbsent(reference, r -> new ArrayList<>()).add(value);
        }
    }

    /** {@code refused} with its error and problems scrubbed ({@link #scrubber}); itself when they hold no value. */
    private DeployRefusedException scrubbed(DeployRefusedException refused) {
        Scrubber scrubber = scrubber();
        String error = scrubber.text(refused.error());
        List<String> problems = scrubber.texts(refused.problems());
        Map<String, Object> values = new LinkedHashMap<>();
        refused.values().forEach((key, value) -> values.put(key, value instanceof String text ? scrubber.text(text) : value));
        if (error.equals(refused.error()) && problems.equals(refused.problems()) && values.equals(refused.values())) return refused;
        return new DeployRefusedException(refused.kind(), refused.code(), error, values, problems, refused.replaces()).with(refused.detail());
    }

    /**
     * The {@code cause} of a refusal {@code failure} caused, when it holds a phrase: scrubbed ({@link #scrubber}), its quotes
     * dropped, and the {@code names} of its references, each flow and package by its title, those of {@code deploying} and
     * {@code pkg} included ({@link ObjectNames}); empty otherwise. The objects of the configuration are left to the answer to name.
     */
    private JsonObject cause(Throwable failure, List<Flow> deploying, DeployedPackage pkg) {
        Phrase phrase;
        try {
            phrase = failure instanceof Phrased phrased ? phrased.phrase() : null;
        } catch (RuntimeException unread) {   // a component's own phrase() that throws leaves the refusal as it is
            return new JsonObject();
        }
        if (phrase == null) return new JsonObject();
        Scrubber scrubber = scrubber();
        Function<String, Forms> forms = forms()::get;
        JsonObject cause = PhraseWire.phrase(phrase.scrubbed(scrubber::text), Stamps.scheme(failure), null, null, forms, false);
        if (cause.isEmpty()) return new JsonObject();   // malformed once scrubbed
        JsonObject detail = new JsonObject().put("cause", cause);
        JsonObject names = PhraseWire.names(detail, forms);
        if (names.isEmpty()) return detail;
        ObjectNames.fill(names, null, new ObjectNames.Titles(() -> {
            Map<String, String> titles = new HashMap<>();
            flows().forEach(f -> titles.put(f.id(), f.title()));
            deploying.forEach(f -> titles.put(f.id(), f.listed().title()));
            return titles;
        }, () -> {
            Map<String, Optional<String>> titles = new HashMap<>();
            packages().forEach(p -> titles.put(p.name(), p.title()));
            titles.put(pkg.name(), pkg.title());
            return titles;
        }));
        return detail.put("names", names);
    }

    private static String reason(Throwable failure) {
        return Objects.toString(failure.getMessage(), failure.toString());
    }

    /**
     * {@code message} with every path below the package directory {@code dir} named from the package root, and {@code dir} itself
     * as {@code .}: a step's failure may name a package file, or the directory a reference leaves, by its absolute
     * path — absolute and normalised, as StepResources prints it, whatever form the data directory was given in; no problem line does.
     * A path below a dependency's directory is named {@code <dep>:<path>}, the directory itself {@code <dep>@<version>}.
     */
    private static String fromRoot(String message, Path dir, Visible dependencies) {
        String root = dir.toAbsolutePath().normalize().toString();
        String shown = message.replace(root + File.separator, "").replace(root, ".");
        for (Map.Entry<String, Path> d : dependencies.dirs().entrySet()) {
            String at = d.getValue().toAbsolutePath().normalize().toString();
            shown = shown.replace(at + File.separator, d.getKey() + ":").replace(at, d.getKey() + "@" + dependencies.versions().get(d.getKey()));
        }
        return shown;
    }

    /** An endpoint as a component gets it: {@code <scheme>://<id>}, its options as plain maps and lists; a null option is an absent one. */
    private static EndpointConfig endpoint(String id, String scheme, JsonObject cfg) {
        Map<String, Object> options = map(cfg);
        options.values().removeIf(Objects::isNull);
        return new EndpointConfig(id, URI.create(scheme + "://" + id), options);
    }

    /** A document as core and the components read it: nested objects as maps, arrays as lists (FlowDefinition reads no JsonObject). */
    private static Map<String, Object> map(JsonObject document) {
        Map<String, Object> map = new LinkedHashMap<>();
        document.forEach(e -> map.put(e.getKey(), plain(e.getValue())));
        return map;
    }

    private static Object plain(Object value) {
        if (value instanceof JsonObject o) return map(o);
        if (value instanceof JsonArray a) return a.stream().map(Deployments::plain).toList();
        return value;
    }

    /** {@code value} with its maps and lists as JSON objects and arrays, at any depth: the inverse of {@link #plain}. */
    private static Object json(Object value) {
        if (value instanceof Map<?, ?> m) {
            JsonObject o = new JsonObject();
            m.forEach((k, v) -> o.put(String.valueOf(k), json(v)));
            return o;
        }
        if (value instanceof List<?> l) {
            JsonArray a = new JsonArray();
            l.forEach(v -> a.add(json(v)));
            return a;
        }
        return value;
    }

    /** Every regular file below {@code dir}, by its {@code /}-separated path from it, with its SHA-256. */
    private static List<DeployedPackage.PackageFile> files(Path dir) throws IOException {
        List<DeployedPackage.PackageFile> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                files.add(new DeployedPackage.PackageFile(dir.relativize(p).toString().replace(File.separatorChar, '/'), FlowHash.sha256(p)));
            }
        }
        return files;
    }

    /**
     * Whether {@code dir} holds exactly {@code unpacked} ({@link #files}: path and SHA-256 alike); no directory (a kept one deleted
     * from under the node), or a file in it the node cannot read, is a mismatch.
     */
    private static boolean holds(Path dir, List<DeployedPackage.PackageFile> unpacked) {
        try {
            return Files.isDirectory(dir) && unpacked.equals(files(dir));
        } catch (IOException unreadable) {
            return false;
        }
    }

    /** Whether {@code dir} holds the content {@code content} ({@link Package#content}); no directory, or one unread, does not. */
    private static boolean holds(Path dir, String content) {
        try {
            return Files.isDirectory(dir) && Package.content(dir).equals(content);
        } catch (IOException | UncheckedIOException unreadable) {
            return false;
        }
    }

    /** The hex of a content digest, {@code sha256:<hex>}: the name of the directory its package is written into. */
    static String hex(String content) {
        return content.substring(content.indexOf(':') + 1);
    }

    /** Deletes {@code packages/<name>/<hex>/} with everything below it, then {@code packages/<name>/} when nothing is left in it. */
    private static void deleteWritten(Path dir) throws IOException {
        deleteTree(dir);
        deleteIfEmpty(dir.getParent());
    }

    /** Deletes the directory {@code dir} when nothing is in it; nothing when it does not exist. */
    private static void deleteIfEmpty(Path dir) throws IOException {
        if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        boolean empty;
        try (Stream<Path> left = Files.list(dir)) {
            empty = left.findAny().isEmpty();
        }
        if (empty) Files.delete(dir);
    }

    /** Deletes {@code root} with everything below it; nothing when it does not exist. */
    private static void deleteTree(Path root) throws IOException {
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }
}
