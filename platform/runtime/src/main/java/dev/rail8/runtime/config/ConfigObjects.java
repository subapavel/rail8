package dev.rail8.runtime.config;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import dev.rail8.api.Secret;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.core.flow.AdapterUse;
import dev.rail8.core.key.Names;
import dev.rail8.runtime.refusal.RefusalCode;
import dev.rail8.runtime.secret.SecretRefused;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.runtime.text.StepChains;
import dev.rail8.runtime.text.PhraseWire;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlConnection;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.random.RandomGenerator;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

/**
 * The configuration store: every rule of {@link ConfigStore} over its rows, in Postgres ({@link #postgres}) or in memory.
 *
 * <p>Every body in force, every activation of the history and every consent is bound under the secret store's key: an
 * HMAC-SHA256 tag of the RFC 8785 array {@code ["rail8 config v1", kind, key, incarnation, version, activation, format,
 * body]}, or {@code ["rail8 consent v1", kind, key, incarnation, draft id, activation in force or null, digest]}, each integer
 * a decimal string. A body whose tag does not verify is never used: it is left out of every node's state, consents to
 * nothing, is not copied by going back, and no save, removal or file is equal to it. Only a pair of secret and server that a verified version of a connection sent counts as consented.
 *
 * <p>The rows hand every stored body over as its text, and one reader, {@code stored}, reads it; a member of another type
 * than the body's shape gives is one the body does not have. One function, {@code reading}, says what a stored draft is: no
 * draft, a removal, good, or refused with the refusal a save would give, quoting nothing of it. Every read and every write
 * goes through it, and a refused draft shows only its refusal.
 *
 * <p>Every answer about an object is built by one function, {@code evaluate}, and its {@code etag} is the digest of that
 * answer, as {@link ConfigStore.ObjectView} computes it. A write that states an {@code etag} takes its locks, evaluates its
 * locked row once, compares its {@code expect} with that evaluation's {@code etag}, makes every other check from the same
 * evaluation, writes, and answers one more evaluation of the row as the store holds it after the write. Every write that
 * states an {@code etag} raises the row's revision. {@code run} is the
 * incarnation and the run counter in hex, joined by {@code .}. Ids, incarnations and stamps are drawn from the injected
 * {@link RandomGenerator}, never zero and never one another row holds; times come from the injected clock, to the
 * microsecond, as Postgres keeps them.
 *
 * @since 0.4
 */
public final class ConfigObjects implements ConfigStore {

    /**
     * What the node knows of an adapter: its forms, and the schemes its address fields name, which give an entry of
     * {@code allowedHosts} without a port its ports. An adapter whose address schemes are empty takes no {@code allowedHosts}.
     */
    public record Adapter(Forms forms, Set<String> addressSchemes) {
        public Adapter {
            Objects.requireNonNull(forms, "forms");
            addressSchemes = Set.copyOf(addressSchemes);
        }
    }

    /** The channel every node listens on; the payload is the new generation. */
    public static final String CHANNEL = "rail8_config";

    static final int MAX_CONNECTIONS = 20_000;
    static final int MAX_SYSTEMS = 4_096;
    static final int MAX_PARTNERS = 4_096;
    /** The most keys of the form {@code <slug>-<n>} a create tries before it draws a random suffix. */
    static final int MAX_SUFFIX = 50;
    private static final char[] BASE32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();
    static final long MAX_BODY_BYTES = 64L * 1024;
    static final int MAX_FIELDS = 128;
    static final long MAX_BODIES_BYTES = 64L * 1024 * 1024;
    static final int MAX_HISTORY = 1_000;
    static final int KEPT_ACTIVATIONS = 100;
    static final int MAX_NOTE = 200;
    static final int MAX_REFUSED = 100;
    static final int MAX_ALLOWED_HOSTS = 256;
    static final int MAX_INSTANCE_NAME = 128;
    /** The rows a batch of binding again binds at most. */
    static final int BATCH = 100;
    /** The most characters of a stored body the one reader reads. */
    static final int MAX_STORED_TEXT = 131_072;

    private static final String REFERENCE = "secret://";
    private static final String ALLOWED_HOSTS = "allowedHosts";
    private static final Pattern SECRET_NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,127}");
    private static final Pattern DELAY = Pattern.compile("([0-9]{1,5})(ms|s)");
    private static final Set<String> SHAPE_CODES = Set.of(Settings.Problem.TYPE, Settings.Problem.MIN, Settings.Problem.MAX,
            Settings.Problem.PATTERN, Settings.Problem.CHOICE, Settings.Problem.UNKNOWN);
    private static final HexFormat HEX = HexFormat.of();
    /** The parser of stored bodies: it refuses a member name given twice, and keeps the limits of its depth and lengths. */
    private static final JsonFactory STORED = JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private static final System.Logger LOG = System.getLogger(ConfigObjects.class.getName());

    private final ConfigRows rows;
    private final SecretStore secrets;
    private final Function<String, Optional<Adapter>> adapters;
    private final Clock clock;
    private final RandomGenerator random;
    private final Consumer<String> warn;
    /** The kinds of the files of export and import, and the formats of the bodies this node reads and writes. */
    private final ConfigFiles files;
    private volatile Limits limits = new Limits(MAX_CONNECTIONS, MAX_SYSTEMS, MAX_HISTORY, KEPT_ACTIVATIONS);
    /** Told of each evaluation of an object, with the transaction it ran in; nothing but in a test. */
    private volatile BiConsumer<ConfigRows.Tx, ObjectView> evaluated = (tx, view) -> { };
    /** Run by an activation between its first read of the row and its locks, in its transaction; nothing but in a test. */
    private volatile Consumer<ConfigRows.Tx> beforeLocks = tx -> { };

    /** The limits of the objects' counts and of each object's history, lower in a test than in production. */
    record Limits(int connections, int systems, int history, int keptActivations, int partners) {

        /** The limits with the most parties of production. */
        Limits(int connections, int systems, int history, int keptActivations) {
            this(connections, systems, history, keptActivations, MAX_PARTNERS);
        }

        /** The most objects of {@code kind}, removed ones included. */
        int most(Ref.Kind kind) {
            return switch (kind) {
                case CONNECTION -> connections;
                case SYSTEM -> systems;
                case PARTY -> partners;
            };
        }
    }

    ConfigObjects(ConfigRows rows, SecretStore secrets, Function<String, Optional<Adapter>> adapters, Clock clock, RandomGenerator random,
                  Consumer<String> warn) {
        this(rows, secrets, adapters, clock, random, warn, ConfigFiles.STANDARD);
    }

    /** The store whose bodies and files are of the kinds and formats of {@code files}. */
    ConfigObjects(ConfigRows rows, SecretStore secrets, Function<String, Optional<Adapter>> adapters, Clock clock, RandomGenerator random,
                  Consumer<String> warn, ConfigFiles files) {
        this.files = Objects.requireNonNull(files, "files");
        this.rows = Objects.requireNonNull(rows, "rows");
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.adapters = Objects.requireNonNull(adapters, "adapters");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.random = Objects.requireNonNull(random, "random");
        this.warn = Objects.requireNonNull(warn, "warn");
        secrets.register(bound());
    }

    /**
     * The store over Postgres's {@code pool}, binding under {@code secrets}' key and registered with it, so its tick binds the
     * rows again after a change of the key. {@code adapters} gives what the node knows of each adapter by its scheme.
     */
    public static ConfigObjects postgres(Pool pool, SecretStore secrets, Function<String, Optional<Adapter>> adapters, Clock clock,
                                         RandomGenerator random) {
        return new ConfigObjects(new PgConfigRows(pool, secrets, PgConfigRows.LOCK_WAIT), secrets, adapters, clock, random,
                text -> LOG.log(System.Logger.Level.WARNING, text));
    }

    /** Sets the limits, for a test that reaches them with few objects and few changes. */
    void limits(Limits limits) {
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    /**
     * Tells {@code hook} of each evaluation of an object, once its answer is built, with the transaction it ran in, which the
     * hook may write in; for a test.
     */
    void evaluated(BiConsumer<ConfigRows.Tx, ObjectView> hook) {
        this.evaluated = Objects.requireNonNull(hook, "hook");
    }

    /**
     * Runs {@code hook} in each activation between its first read of the row, with the uses of secrets it writes, and its locks,
     * with the activation's transaction, which the hook may write in; for a test.
     */
    void beforeLocks(Consumer<ConfigRows.Tx> hook) {
        this.beforeLocks = Objects.requireNonNull(hook, "hook");
    }

    // ---------------------------------------------------------------------------------------------------------------- reads

    @Override
    public ObjectView read(Ref ref) {
        Objects.requireNonNull(ref, "ref");
        return rows.read(tx -> {
            Optional<ConfigRows.ObjectRow> row = tx.row(ref, false);
            ObjectView answer = evaluate(tx, ref, row).view();
            if (row.isEmpty() && !answer.json().getBoolean("deployed")) {
                throw new ConfigRefusal(404, RefusalCode.NOT_FOUND, "no configuration of " + ref + " is held", values(ref),
                        new JsonObject(), answer);
            }
            return answer;
        });
    }

    @Override
    public Map<Ref, Label> labels(Set<Ref> refs) {
        Objects.requireNonNull(refs, "refs");
        if (refs.isEmpty()) return Map.of();
        return rows.read(tx -> {
            Map<Ref, ConfigRows.ObjectRow> held = new HashMap<>();
            for (ConfigRows.ObjectRow r : tx.labelled(refs)) held.put(r.ref, r);
            Map<Ref, Label> labels = new HashMap<>();
            for (Ref ref : refs) {
                ConfigRows.ObjectRow r = held.get(ref);
                if (r == null) continue;
                Optional<Label> partner = Optional.ofNullable(r.partner).map(p -> held.get(Ref.partner(p))).map(p -> label(p, Optional.empty()));
                labels.put(ref, label(r, partner));
            }
            return labels;
        });
    }

    /** The label of the row {@code r}, with its party's. */
    private static Label label(ConfigRows.ObjectRow r, Optional<Label> partner) {
        return new Label(r.ref, r.name, Optional.ofNullable(r.description), partner, r.removed());
    }

    @Override
    public Page<ObjectView> list(Query query) {
        Objects.requireNonNull(query, "query");
        if (query.limit() < 1 || query.limit() > MAX_PAGE) throw badRequest("a page holds 1 to " + MAX_PAGE + " objects");
        return rows.read(tx -> {
            List<NodeReport> nodes = tx.nodes();
            List<ObjectView> items = new ArrayList<>();
            String after = query.after().orElse("");
            boolean more = false;
            while (true) {
                List<ConfigRows.ObjectRow> page = tx.rows(query.kind(), query.prefix().orElse(""), after, MAX_PAGE);
                for (ConfigRows.ObjectRow r : page) {
                    after = r.ref.key();
                    Evaluation e = evaluate(tx, r.ref, Optional.of(r), nodes);
                    if (query.needs().isPresent() && !waits(r, e, query.needs().get())) continue;
                    if (items.size() == query.limit()) {
                        more = true;
                        break;
                    }
                    items.add(e.view());
                }
                if (more || page.size() < MAX_PAGE) break;
            }
            return new Page<>(items, more ? Optional.of(items.getLast().json().getString("key")) : Optional.empty());
        });
    }

    @Override
    public State state(Held held) {
        Objects.requireNonNull(held, "held");
        return rows.read(tx -> {
            ConfigRows.Head head = tx.head(false);
            if (held.generation() == head.generation() && held.stamp() == head.stamp()) {
                return new State(head.generation(), head.stamp(), head.mocksAllowed(), List.of(), Set.of(), Refused.none(), Map.of());
            }
            List<InForce> changed = new ArrayList<>();
            Set<Ref> verified = new HashSet<>();
            List<Ref> refused = new ArrayList<>();
            Map<Ref, String> refusedKeys = new HashMap<>();
            int count = 0;
            for (ConfigRows.ObjectRow r : tx.inForce()) {
                if (r.ref.kind() == Ref.Kind.PARTY) continue;   // nothing on a node reads a party
                if (!verifies(r)) {
                    count++;
                    if (refused.size() < MAX_REFUSED) {
                        refused.add(r.ref);
                        refusedKeys.put(r.ref, r.keyId == null ? "none" : HEX.formatHex(r.keyId));
                    }
                    continue;
                }
                verified.add(r.ref);
                Holding holding = held.objects().get(r.ref);
                Optional<ConnectionState.Stop> stopped = r.stoppedAt == null ? Optional.empty()
                        : Optional.of(new ConnectionState.Stop(r.stoppedBy, r.stoppedAt));
                if (holding == null || holding.activation() != r.activation || !holding.stopped().equals(stopped)) {
                    boolean read = r.format == null || r.format <= files.newest(r.ref.kind());   // a newer format is passed on, for the environment to leave out
                    JsonObject body = r.body == null ? null : stored(r.body).map(b -> read ? files.upgrade(r.ref.kind(), r.format, b) : b).orElse(null);
                    changed.add(new InForce(r.ref, r.activation, read ? files.newest(r.ref.kind()) : r.format, body, stopped));
                }
            }
            Set<Ref> gone = new HashSet<>(held.objects().keySet());
            gone.removeAll(verified);
            changed.sort(Comparator.comparing((InForce f) -> f.ref().kind()).thenComparing(f -> f.ref().key()));
            return new State(head.generation(), head.stamp(), head.mocksAllowed(), changed, gone, new Refused(refused, count), refusedKeys);
        });
    }

    @Override
    public void holds(String node, long epoch, long generation, long stamp, Refused refused) {
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(refused, "refused");
        rows.holds(node, epoch, generation, stamp, refused);
    }

    @Override
    public Overview overview() {
        return rows.read(tx -> {
            ConfigRows.Head head = tx.head(false);
            return new Overview(head.generation(), head.stamp(), head.mocksAllowed(), tx.nodes());
        });
    }

    @Override
    public Page<HistoryRow> history(Ref ref, OptionalLong after, int limit) {
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(after, "after");
        if (limit < 1 || limit > MAX_PAGE) throw badRequest("a page holds 1 to " + MAX_PAGE + " rows");
        return rows.read(tx -> {
            List<ConfigRows.History> page = tx.history(ref, after, limit + 1);
            boolean more = page.size() > limit;
            if (more) page = page.subList(0, limit);
            Optional<Instant> until = Optional.empty();
            if (after.isPresent()) {
                List<ConfigRows.History> before = tx.history(ref, OptionalLong.of(after.getAsLong() + 1), 1);
                if (!before.isEmpty() && before.getFirst().id == after.getAsLong()) until = Optional.of(before.getFirst().at);
            }
            Optional<Instant> from = more ? Optional.of(page.getLast().at) : Optional.empty();
            Set<String> names = new TreeSet<>();
            for (ConfigRows.History h : tx.activations(ref)) names.addAll(secretNames(body(h.ref, h.format, h.body)));
            tx.row(ref, false).ifPresent(r -> names.addAll(secretNames(bodyOf(r))));
            List<ConfigRows.SecretAct> acts = names.isEmpty() ? List.of() : tx.secretActs(names, from, until);
            List<HistoryRow> items = new ArrayList<>();
            int a = 0;
            for (ConfigRows.History h : page) {
                while (a < acts.size() && acts.get(a).at().isAfter(h.at)) items.add(act(acts.get(a++)));
                items.add(historyRow(h));
            }
            while (a < acts.size()) items.add(act(acts.get(a++)));
            return new Page<>(items, more ? Optional.of(Long.toString(page.getLast().id)) : Optional.empty());
        });
    }

    // ---------------------------------------------------------------------------------------------------------------- writes

    @Override
    public ObjectView write(Actor actor, Ref ref, Change change) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(change, "change");
        if (ref.kind() == Ref.Kind.PARTY && !(change instanceof Change.Remove || change instanceof Change.Name)) {
            throw badRequest("a party is created, named and removed, and has no other verb");
        }
        return switch (change) {
            case Change.Save s -> {
                connectionOnly(ref, "a save of values");
                yield draft(actor, ref, s.expect(), e -> connectionBody(s.adapter(), s.values(), s.mock()), "save", s.name(), Optional.empty());
            }
            case Change.SaveSystem s -> {
                if (ref.kind() != Ref.Kind.SYSTEM) throw badRequest("an instance name is a system's");
                Optional<Ref> partner = Objects.requireNonNull(s.partner(), "partner").map(ConfigObjects::partnerRef);
                yield draft(actor, ref, s.expect(), e -> systemBody(s.instanceName()), "save", s.name(), partner);
            }
            case Change.Remove r -> ref.kind() == Ref.Kind.PARTY ? removePartner(actor, ref, r.expect())
                    : draft(actor, ref, r.expect(), e -> null, "save", Optional.empty(), Optional.empty());
            case Change.GoBack g -> draft(actor, ref, g.expect(), e -> goneBackTo(ref, e, g.fromVersion()), "save", Optional.empty(), Optional.empty());
            case Change.Name n -> name(actor, ref, n);
            case Change.Discard d -> discard(actor, ref, d.expect());
            case Change.Consent c -> consent(actor, ref, c);
            case Change.Activate a -> activate(actor, ref, a);
            case Change.Stop s -> stopOrStart(actor, ref, s.run(), true);
            case Change.Start s -> stopOrStart(actor, ref, s.run(), false);
            case Change.Mocks m -> throw badRequest("the switch of mocks has no key: it is written by writeMocks");
        };
    }

    /**
     * A draft of {@code ref}: the body {@code checked} gives from the evaluation of the locked row once its {@code etag} is
     * {@code expect}, or a removal when it gives null. A save that creates a row counts the rows under {@code config_store}'s
     * lock and states the row's {@code name}, which no other save states, and a system's {@code party}, when it has one: no
     * move, so a deployed flow that uses the system does not hold it; a save of a body over a removed row checks that its
     * name is free and a system's party is there; a save equal to a version in force that verifies drops the draft; one over
     * a draft keeps its id, and its consent while what it sends is unchanged; one over a refused draft writes its draft with a
     * new id and drops the consent.
     */
    private ObjectView draft(Actor actor, Ref ref, String expect, Function<Evaluation, JsonObject> checked, String change, Optional<String> name,
            Optional<Ref> partner) {
        requireExpect(expect);
        Instant now = now();
        return rows.write(tx -> {
            Optional<ConfigRows.ObjectRow> row = tx.row(ref, false);
            boolean headLocked = false;
            if (row.isEmpty()) {
                tx.head(true);
                headLocked = true;
            }
            row = tx.row(ref, true);
            if (row.isEmpty() && !headLocked) {
                tx.head(true);
                row = tx.row(ref, true);
            }
            Evaluation e = expect(tx, ref, row, expect);
            JsonObject body = checked.apply(e);
            if (body == null && row.isEmpty()) throw notFound(tx, ref);
            if (ref.kind() == Ref.Kind.CONNECTION && body != null) adapterDiffers(e, ref, body.getString("adapter"));
            JsonObject draft = body == null ? new JsonObject().put("removed", true) : body;
            Set<Long> drawn = new HashSet<>();
            ConfigRows.ObjectRow r;
            if (row.isEmpty()) {
                refuseFull(tx, ref.kind());
                r = new ConfigRows.ObjectRow();
                r.ref = ref;
                r.name = checkedName(name.orElseThrow(() -> invalid("name", "a save that creates an object states its name")));
                partner.ifPresent(p -> livePartner(tx, p));
                r.partner = partner.map(Ref::key).orElse(null);
                refuseTaken(tx, r);
                r.incarnation = draw(tx, drawn);
            } else {
                if (name.isPresent()) throw invalid("name", "only a save that creates an object states its name: rename it instead");
                if (partner.isPresent()) throw invalid("party", "only a save that creates a system states its party: move it instead");
                r = row.get().copy();
                if (r.removed() && body != null) comesBack(tx, r);
            }
            Optional<Reading> was = e.reading();
            JsonObject from = was.isPresent() ? side(was.get()) : inForceBody(r);
            if (sameAsInForce(r, e.inForceVerifies(), body)) {
                r.dropDraft();
            } else {
                if (was.isEmpty()) {
                    r.draftId = draw(tx, drawn);
                } else if (!was.get().good()) {
                    r.draftId = draw(tx, drawn);
                    r.dropConsent();
                } else if (!pairs(r.ref, was.get().body()).equals(pairs(r.ref, body))) {
                    r.dropConsent();
                }
                r.draftFormat = files.newest(ref.kind());
                r.draft = Jcs.write(draft);
                r.draftAt = now;
                r.draftBy = actor.who().name();
            }
            r.revision++;
            ConfigRows.ObjectRow stored = tx.put(r);
            history(tx, stored, Author.of(actor), now, change, diff(from, stored.draft != null ? draft : inForceBody(stored)), null, null);
            return evaluate(tx, ref, Optional.of(stored)).view();
        });
    }

    /**
     * The body going back to version {@code version} gives, checked as a save checks it: null for a kept removal. In this order: a
     * version the evaluation does not hold among the kept ones is 404 {@code not-found}; one that more than one kept activation
     * carries, as after a database was set back, names no one of them and is 409 {@code binding-fails}, as is one whose binding
     * does not verify; one in a format this node does not read is the 422 {@code format} of an imported file of that format.
     */
    private JsonObject goneBackTo(Ref ref, Evaluation e, int version) {
        List<ConfigRows.History> carrying = e.kept().stream().filter(h -> h.version != null && h.version == version).toList();
        if (carrying.isEmpty()) {
            throw new ConfigRefusal(404, RefusalCode.NOT_FOUND, "version " + version + " of " + ref + " is not kept in its history",
                    values(ref).put("version", version));
        }
        if (carrying.size() > 1) {
            throw new ConfigRefusal(409, RefusalCode.BINDING_FAILS, carrying.size() + " kept activations of " + ref + " carry version " + version
                    + ", so the version names no one of them and none is copied: save its values instead", values(ref).put("version", version));
        }
        ConfigRows.History kept = carrying.getFirst();
        if (!verifies(kept)) {
            throw new ConfigRefusal(409, RefusalCode.BINDING_FAILS, "version " + version + " of " + ref + " is kept, but its binding does not"
                    + " verify, so it is not copied: save its values instead", values(ref).put("version", version));
        }
        if (kept.body == null) return null;
        JsonObject read = body(ref, kept.format, kept.body);
        if (read == null) throw files.newerFormat();
        return checked(ref, read);
    }

    private ObjectView discard(Actor actor, Ref ref, String expect) {
        requireExpect(expect);
        Instant now = now();
        return rows.write(tx -> {
            Optional<ConfigRows.ObjectRow> row = tx.row(ref, true);
            Evaluation e = expect(tx, ref, row, expect);
            if (row.isEmpty() || row.get().draft == null) throw noDraft(ref);
            ConfigRows.ObjectRow r = row.get().copy();
            JsonObject from = side(e.reading().orElseThrow());
            r.dropDraft();
            r.revision++;
            ConfigRows.ObjectRow stored = tx.put(r);
            history(tx, stored, Author.of(actor), now, "discard", diff(from, inForceBody(stored)), null, null);
            return evaluate(tx, ref, Optional.of(stored)).view();
        });
    }

    /**
     * The secret administrator's consent to the pairs the draft needs, bound to the row, the draft and the version in force; or
     * its withdrawal. A digest that is not the draft's as it is now is 412 {@code changed}; a consent to a refused draft answers
     * the draft's refusal, and its withdrawal goes through.
     */
    private ObjectView consent(Actor actor, Ref ref, Change.Consent c) {
        requireExpect(c.expect());
        Objects.requireNonNull(c.digest(), "digest");
        Instant now = now();
        return rows.write(tx -> {
            SecretStore.Binder binder = binder(tx);
            Optional<ConfigRows.ObjectRow> row = tx.row(ref, true);
            Evaluation e = expect(tx, ref, row, c.expect());
            if (row.isEmpty() || row.get().draft == null) throw nothingToConsent(ref, "has no draft");
            Reading reading = e.reading().orElseThrow();
            if (c.digest().isPresent() && !reading.good()) throw reading.refused();
            ConfigRows.ObjectRow r = row.get().copy();
            JsonObject detail = new JsonObject().put("kind", ref.kind().id()).put("key", ref.key());
            if (c.digest().isEmpty()) {
                if (r.consent == null) throw nothingToConsent(ref, "holds no consent to withdraw");
                r.dropConsent();
                r.consentAt = now;
                r.consentBy = actor.who().name();
                detail.put("withdrawn", true);
            } else {
                Optional<Needed> needed = e.needed();
                if (needed.isEmpty()) throw nothingToConsent(ref, "sends nothing that needs consent");
                if (!needed.get().hex().equals(c.digest().get())) {
                    throw changed(ref, e.view(), "the digest is not that of the draft of " + ref + " as it is now");
                }
                r.consent = needed.get().digest();
                byte[] bytes = Jcs.bytes(consentArray(r, needed.get().hex()));
                SecretStore.Binding binding = bind(binder, bytes);
                r.consentKeyId = binding.keyId();
                r.consentTag = binding.tag();
                r.consentAt = now;
                r.consentBy = actor.who().name();
                detail.put("digest", needed.get().hex()).put("sends", sends(needed.get().pairs()));
            }
            r.revision++;
            ConfigRows.ObjectRow stored = tx.put(r);
            tx.audit(actor.who(), now, "config.consent", ref.subject(), withRemote(actor, detail));
            return evaluate(tx, ref, Optional.of(stored)).view();
        });
    }

    /** Puts the draft of {@code ref} in force in one transaction, through {@link #putInForce}. */
    private ObjectView activate(Actor actor, Ref ref, Change.Activate a) {
        requireExpect(a.expect());
        Objects.requireNonNull(a.confirm(), "confirm");
        Objects.requireNonNull(a.note(), "note");
        Instant now = now();
        return rows.write(tx -> putInForce(tx, actor, ref, a, now));
    }

    /**
     * Puts the draft in force in {@code tx}, the one code that raises the version, draws an activation and writes a body in force.
     * In order: (a) before the locks, it reads the row and writes the uses of secrets of a good draft, or takes a removed
     * connection's uses away; (b) the locks; (c) {@code expect} against the evaluation of the locked row, 412 {@code changed};
     * (d) a draft is there, 409 {@code no-draft}; (e) the row read in (a) is the locked one, with the same incarnation, draft
     * id, draft format and stored draft text, else 412 {@code changed}; (f) the reading of the locked draft answers a refused
     * draft's refusal; (g) the adapter every recorded use names, a retiring flow's included; (h) the length of the note, then the switch of mocks,
     * completeness, consent, the one confirmation of the uses it would leave unserved, an instance name in use, the bytes in
     * force, and the key every live node holds; (i) it binds the locked draft's stored text and format, or for a removal a body
     * and a format of SQL NULL, and writes the next version under a new activation, the history row with the same body and
     * binding, the audit row and a new generation. A refusal rolls the transaction back, the uses of (a) with it.
     */
    private ObjectView putInForce(ConfigRows.Tx tx, Actor actor, Ref ref, Change.Activate a, Instant now) {
        Optional<ConfigRows.ObjectRow> peeked = tx.row(ref, false);
        Optional<Reading> peekedDraft = peeked.flatMap(this::reading).filter(Reading::good);
        List<String> problems = List.of();
        if (ref.kind() == Ref.Kind.CONNECTION && peekedDraft.isPresent()) {
            problems = tx.replaceUses(ref, peekedDraft.get().removal() ? Map.of() : secretUses(peekedDraft.get().body()));
        }
        beforeLocks.accept(tx);
        SecretStore.Binder binder = binder(tx);
        ConfigRows.Head head = tx.head(true);
        Optional<ConfigRows.ObjectRow> row = tx.row(ref, true);
        Evaluation e = expect(tx, ref, row, a.expect());
        if (row.isEmpty() || row.get().draft == null) throw noDraft(ref);
        ConfigRows.ObjectRow r = row.get().copy();
        if (peeked.isEmpty() || !Objects.equals(r.incarnation, peeked.get().incarnation) || !Objects.equals(r.draftId, peeked.get().draftId)
                || !Objects.equals(r.draftFormat, peeked.get().draftFormat) || !Objects.equals(r.draft, peeked.get().draft)) {
            throw changed(ref, e.view(), "the draft of " + ref + " changed while it was activated");
        }
        Reading reading = e.reading().orElseThrow();
        if (!reading.good()) throw reading.refused();
        boolean removal = reading.removal();
        if (ref.kind() == Ref.Kind.CONNECTION && !removal) adapterDiffers(e, ref, Body.of(reading.body()).adapter());
        refuseNote(a.note(), values(ref));
        JsonObject detail = new JsonObject().put("kind", ref.kind().id()).put("key", ref.key());
        if (ref.kind() == Ref.Kind.CONNECTION) {
            checkConnection(e, r, removal, head, problems, actor, a.confirm(), detail);
        } else if (removal && ref.kind() == Ref.Kind.PARTY) {
            refusePartnerInUse(tx, ref);
        } else if (removal) {
            List<ConfigRows.Use> used = e.uses();
            if (!used.isEmpty()) {
                List<String> flows = used.stream().map(ConfigRows.Use::flow).distinct().sorted().toList();
                throw new ConfigRefusal(409, RefusalCode.NAME_IN_USE, "the instance name of " + ref + " is used by the flows " + flows
                        + ": change it instead of removing it", values(ref), new JsonObject().put("flows", new JsonArray(flows)), null);
            }
        }
        if (!removal && r.removed()) comesBack(tx, r);
        JsonObject from = inForceBody(r);
        JsonObject body = removal ? null : reading.body();
        Integer format = removal ? null : r.draftFormat;
        if (body != null) {
            long bytes = Jcs.bytes(body).length;
            if (tx.bodyBytes(ref) + bytes > MAX_BODIES_BYTES) {
                throw new ConfigRefusal(409, RefusalCode.CONFIG_FULL, "the bodies in force would take more than " + MAX_BODIES_BYTES
                        + " bytes, the most they take", values(ref).put("most", MAX_BODIES_BYTES));
            }
        }
        return putVersion(tx, binder, head, r, from, body, removal ? null : r.draft, format, actor, now, a.confirm(), a.note(), detail);
    }

    /**
     * Writes the next version of {@code r} in force in {@code tx}, under the locks its caller holds: {@code body}, stored as
     * {@code text} in {@code format}, or a removal when it is null, bound under a new activation; then the history row
     * {@code activate} with the same body and binding, the audit row {@code config.activate} with {@code detail}, a new
     * generation and its notice. Answers the object as it is after it.
     */
    private ObjectView putVersion(ConfigRows.Tx tx, SecretStore.Binder binder, ConfigRows.Head head, ConfigRows.ObjectRow r, JsonObject from,
                                  JsonObject body, String text, Integer format, Actor actor, Instant now, Optional<String> confirm,
                                  Optional<String> note, JsonObject detail) {
        Ref ref = r.ref;
        boolean removal = body == null;
        Set<Long> drawn = new HashSet<>();
        r.version++;
        r.activation = draw(tx, drawn);
        r.format = format;
        r.body = removal ? null : text;
        SecretStore.Binding binding = bind(binder, Jcs.bytes(bodyArray(r.ref, r.incarnation, r.version, r.activation, r.format, body)));
        r.keyId = binding.keyId();
        r.tag = binding.tag();
        r.activatedAt = now;
        r.activatedBy = actor.who().name();
        r.dropDraft();
        if (removal) {
            r.stoppedAt = null;
            r.stoppedBy = null;
            r.run++;
        }
        r.revision++;
        ConfigRows.ObjectRow stored = tx.put(r);
        long generation = raise(tx, head, head.mocksAllowed(), drawn);
        JsonArray diff = diff(from, inForceBody(stored));
        history(tx, stored, Author.of(actor), now, "activate", diff, note.orElse(null), generation);
        List<String> fields = new ArrayList<>();
        for (Object d : diff) fields.add(((JsonObject) d).getString("field"));
        detail.put("version", stored.version).put("generation", generation).put("changed", new JsonArray(fields));
        confirm.ifPresent(c -> detail.put("confirm", c));
        note.ifPresent(n -> detail.put("note", n));
        tx.audit(actor.who(), now, "config.activate", ref.subject(), withRemote(actor, detail));
        tx.notifyGeneration(generation);
        return evaluate(tx, ref, Optional.of(stored)).view();
    }

    /**
     * The checks of a connection's activation after the adapter, in order, from the evaluation {@code e} of the locked row;
     * {@code detail} gains the pairs consented by the same act.
     */
    private void checkConnection(Evaluation e, ConfigRows.ObjectRow r, boolean removal, ConfigRows.Head head, List<String> problems, Actor actor,
                                 Optional<String> confirm, JsonObject detail) {
        Ref ref = r.ref;
        List<ConfigRows.Use> used = e.uses();
        if (removal) {
            confirm(ref, used.stream().map(u -> new Unserved(u, List.of(new JsonObject().put("lacks", "removed")))).toList(), confirm);
            return;
        }
        Body body = Body.of(e.reading().orElseThrow().body());
        Adapter adapter = adapter(body.adapter());
        if (body.mock() != null) {
            if (!head.mocksAllowed()) {
                throw new ConfigRefusal(409, RefusalCode.MOCKS_REFUSED, "the environment does not allow mocks, so the mocked " + ref
                        + " is not activated", values(ref));
            }
            throw new ConfigRefusal(422, RefusalCode.INVALID, "the platform's built-in mock is not available yet, so the mocked " + ref
                    + " is not activated", values(ref).put("field", "mock"));
        }
        Map<Direction, List<JsonObject>> lines = e.lines();
        boolean complete = problems.isEmpty() && lines.values().stream().anyMatch(List::isEmpty);
        if (!complete) {
            JsonArray all = new JsonArray();
            lines.values().forEach(l -> l.forEach(all::add));
            for (String p : problems) if (all.isEmpty()) all.add(new JsonObject().put("field", "").put("code", "secret").put("direction", "").put("text", p));
            throw new ConfigRefusal(422, RefusalCode.INCOMPLETE, "the values of " + ref + " are not complete for any direction its adapter"
                    + " connects", values(ref), named(new JsonObject().put("lines", all)), null);
        }
        sendsOf(adapter, body, "draft");   // for its refusal alone: the draft's servers that cannot be read are 422 invalid
        Optional<Needed> needed = e.needed();
        if (needed.isPresent()) {
            boolean given = e.consentGiven();
            if (!given && !actor.consents()) {
                throw new ConfigRefusal(409, RefusalCode.CONSENT_NEEDED, "the draft of " + ref + " sends " + needed.get().pairs().size()
                        + " pairs of secret and server that need the secret administrator's consent", values(ref),
                        new JsonObject().put("digest", needed.get().hex()).put("sends", sends(needed.get().pairs())), null);
            }
            detail.put("sends", sends(needed.get().pairs()));
            if (!given) detail.put("consentedByThisAct", true);
        }
        List<Unserved> unserved = new ArrayList<>();
        List<?> hosts = body.allowedHosts();
        for (ConfigRows.Use u : used) {
            List<JsonObject> lacks = new ArrayList<>();
            Direction d = u.direction().equals("in") ? Direction.IN : Direction.OUT;
            if (!adapter.forms().connects(d)) lacks.add(new JsonObject().put("lacks", "direction"));
            else for (JsonObject line : lines.get(d)) lacks.add(line.copy().put("lacks", "incomplete"));
            if (u.address() && hosts.isEmpty()) lacks.add(new JsonObject().put("lacks", "allowedHosts"));
            if (!lacks.isEmpty()) unserved.add(new Unserved(u, lacks));
        }
        confirm(ref, unserved, confirm);
    }

    /** A use the change would leave unserved, and what it would lack. */
    private record Unserved(ConfigRows.Use use, List<JsonObject> lacks) { }

    /**
     * Refuses with 409 {@code in-use} when some use would be unserved and {@code confirm} is not the digest {@code confirmDigest}
     * gives for the object and those uses; the refusal answers the uses in the order of {@code USE_ORDER} and that digest.
     */
    private static void confirm(Ref ref, List<Unserved> unserved, Optional<String> confirm) {
        if (unserved.isEmpty()) return;
        List<Unserved> sorted = sorted(unserved);
        String digest = confirmDigest(ref.subject(), sorted);
        if (confirm.isPresent() && confirm.get().equals(digest)) return;
        JsonArray uses = new JsonArray();
        for (Unserved u : sorted) {
            uses.add(step(new JsonObject().put("flow", u.use().flow()), u.use()).put("direction", u.use().direction())
                    .put("address", u.use().address()).put("lacks", new JsonArray(new ArrayList<>(u.lacks()))));
        }
        throw new ConfigRefusal(409, RefusalCode.IN_USE, "the change would leave " + unserved.size() + " uses of " + ref
                + " unserved: confirm with the digest of the uses", values(ref), new JsonObject().put("uses", uses).put("digest", digest), null);
    }

    /** The order of uses in an answer and in their digest: by flow, step, direction, then connection, then address (false first). */
    private static final Comparator<ConfigRows.Use> USE_ORDER = Comparator.comparing(ConfigRows.Use::flow).thenComparing(ConfigRows.Use::step)
            .thenComparing(ConfigRows.Use::direction).thenComparing(ConfigRows.Use::connection).thenComparing(ConfigRows.Use::address);

    /** {@code unserved} in the order of {@code USE_ORDER}; uses that tie keep their order. */
    private static List<Unserved> sorted(List<Unserved> unserved) {
        return unserved.stream().sorted(Comparator.comparing(Unserved::use, USE_ORDER)).toList();
    }

    /**
     * The digest a confirmation states: the hex SHA-256 of the RFC 8785 array {@code ["rail8 confirm v1", subject, uses]}, where
     * {@code subject} is the audit's subject of the change ({@code config/connection/<key>}, {@code config/mocks}) and each use is
     * {@code {connection, flow, step, direction, address, lacks}}, {@code lacks} what the refusal says it would lack, in the order
     * given; a caller gives them in the order of {@code USE_ORDER}.
     */
    private static String confirmDigest(String subject, List<Unserved> unserved) {
        List<Map<String, Object>> uses = new ArrayList<>();
        for (Unserved u : unserved) {
            uses.add(Map.of("connection", u.use().connection(), "flow", u.use().flow(), "step", u.use().step(), "direction", u.use().direction(),
                    "address", u.use().address(), "lacks", List.copyOf(u.lacks())));
        }
        return HEX.formatHex(Jcs.sha256(List.of("rail8 confirm v1", subject, uses)));
    }

    /**
     * The hex SHA-256 of the RFC 8785 array of the uses {@code {flow, step, direction, address}}, in the order given; a caller
     * gives them in the order of {@code USE_ORDER}.
     */
    static String usesDigest(List<ConfigRows.Use> uses) {
        List<Map<String, Object>> projected = new ArrayList<>();
        uses.forEach(u -> projected.add(Map.of("flow", u.flow(), "step", u.step(), "direction", u.direction(), "address", u.address())));
        return HEX.formatHex(Jcs.sha256(projected));
    }

    /** A stop or a start of a connection in force, stating its {@code run}. */
    private ObjectView stopOrStart(Actor actor, Ref ref, String run, boolean stop) {
        connectionOnly(ref, "a stop and a start");
        if (run == null) throw badRequest("a stop and a start state the run they saw");
        Instant now = now();
        return rows.write(tx -> {
            ConfigRows.Head head = tx.head(true);
            Optional<ConfigRows.ObjectRow> row = tx.row(ref, true);
            if (row.isPresent() && !run(row.get()).equals(run)) {
                throw changed(tx, ref, row, ref + " was stopped or started since it was read");
            }
            if (row.isEmpty() || row.get().body == null) {
                throw new ConfigRefusal(409, RefusalCode.NOT_SET, ref + " has nothing in force to " + (stop ? "stop" : "start"), values(ref));
            }
            ConfigRows.ObjectRow r = row.get().copy();
            r.run++;
            r.stoppedAt = stop ? now : null;
            r.stoppedBy = stop ? actor.who().name() : null;
            ConfigRows.ObjectRow stored = tx.put(r);
            long generation = raise(tx, head, head.mocksAllowed(), new HashSet<>());
            history(tx, stored, Author.of(actor), now, stop ? "stop" : "start", new JsonArray(), null, generation);
            String action = stop ? "config.stop" : "config.start";
            tx.audit(actor.who(), now, action, ref.subject(), withRemote(actor, new JsonObject().put("kind", ref.kind().id())
                    .put("key", ref.key()).put("generation", generation)));
            tx.notifyGeneration(generation);
            return evaluate(tx, ref, Optional.of(stored)).view();
        });
    }

    /**
     * The removal of the party {@code ref}, activated at once as an activation is, under {@code config_store}'s lock and the
     * party's row lock. It is 404 {@code not-found} for a party no row holds or one already removed, and 409
     * {@code party-in-use} while a system that is not removed names it. A party never activated is removed too: it becomes
     * version 1, a removal.
     */
    private ObjectView removePartner(Actor actor, Ref ref, String expect) {
        requireExpect(expect);
        Instant now = now();
        return rows.write(tx -> {
            SecretStore.Binder binder = binder(tx);
            ConfigRows.Head head = tx.head(true);
            Optional<ConfigRows.ObjectRow> row = tx.row(ref, true);
            expect(tx, ref, row, expect);
            if (row.isEmpty() || row.get().removed()) throw notFound(tx, ref);
            refusePartnerInUse(tx, ref);
            ConfigRows.ObjectRow r = row.get().copy();
            r.dropDraft();
            JsonObject detail = values(ref);
            return putVersion(tx, binder, head, r, inForceBody(r), null, null, null, actor, now, Optional.empty(), Optional.empty(), detail);
        });
    }

    /** 409 {@code party-in-use}, naming the systems, while a system that is not removed names the party {@code ref}. */
    private static void refusePartnerInUse(ConfigRows.Tx tx, Ref ref) {
        List<ConfigRows.ObjectRow> systems = tx.systemsOf(ref.key());
        if (systems.isEmpty()) return;
        JsonArray names = new JsonArray();
        systems.stream().map(s -> s.name).sorted(Comparator.comparing(Names::fold)).forEach(names::add);
        throw new ConfigRefusal(409, RefusalCode.PARTNER_IN_USE, systems.size() + " systems name the party " + ref.key()
                + ": move or remove them first", values(ref), new JsonObject().put("systems", names), null);
    }

    /**
     * A change of the object's name, description, or a system's party, written at once: no draft, no activation, no new
     * generation. A move, which changes a system's party, takes {@code config_store}'s lock first, so it is decided as a
     * deploy is: it is 409 {@code system-in-use}, naming the flows, while a deployed flow uses a connection of the system, and
     * 422 {@code invalid} {@code party} when the new party is not there or is removed. A name another object holds where it
     * is unique is 409 {@code name-taken}. It writes one history row, {@code move} or {@code name}, and one audit row
     * {@code config.name}; a change that changes nothing writes none.
     */
    private ObjectView name(Actor actor, Ref ref, Change.Name n) {
        requireExpect(n.expect());
        Objects.requireNonNull(n.name(), "name");
        Objects.requireNonNull(n.description(), "description");
        Objects.requireNonNull(n.partner(), "partner");
        if (n.partner().isPresent() && ref.kind() != Ref.Kind.SYSTEM) throw badRequest("only a system has a party");
        Optional<String> name = n.name().map(ConfigObjects::checkedName);
        Optional<String> description = n.description().map(d -> d.flatMap(ConfigObjects::checkedDescription).orElse(""));
        Optional<Optional<Ref>> partner = n.partner().map(p -> p.map(ConfigObjects::partnerRef));
        Instant now = now();
        return rows.write(tx -> {
            if (partner.isPresent()) tx.head(true);
            Optional<ConfigRows.ObjectRow> row = tx.row(ref, true);
            Evaluation e = expect(tx, ref, row, n.expect());
            if (row.isEmpty()) throw notFound(tx, ref);
            ConfigRows.ObjectRow r = row.get().copy();
            JsonArray diff = new JsonArray();
            if (name.isPresent() && !name.get().equals(r.name)) {
                diff.add(new JsonObject().put("field", "name").put("from", r.name).put("to", name.get()));
                r.name = name.get();
            }
            String newDescription = description.isEmpty() ? r.description : description.get().isEmpty() ? null : description.get();
            if (!Objects.equals(newDescription, r.description)) {
                diff.add(new JsonObject().put("field", "description").put("from", r.description).put("to", newDescription));
                r.description = newDescription;
            }
            String newPartner = partner.isEmpty() ? r.partner : partner.get().map(Ref::key).orElse(null);
            boolean moves = !Objects.equals(newPartner, r.partner);
            if (moves) {
                if (newPartner != null) livePartner(tx, Ref.partner(newPartner));
                List<ConfigRows.Use> used = e.uses();
                if (!used.isEmpty()) {
                    List<String> flows = used.stream().map(ConfigRows.Use::flow).distinct().sorted().toList();
                    throw new ConfigRefusal(409, RefusalCode.SYSTEM_IN_USE, "the flows " + flows + " use connections of " + ref
                            + ", so its party does not change while they are deployed", values(ref),
                            new JsonObject().put("flows", new JsonArray(flows)), null);
                }
                diff.add(new JsonObject().put("field", "party").put("from", partnerName(tx, r.partner)).put("to", partnerName(tx, newPartner)));
                r.partner = newPartner;
            }
            if (diff.isEmpty()) return e.view();
            if (!r.removed()) refuseTaken(tx, r);
            r.revision++;
            ConfigRows.ObjectRow stored = tx.put(r);
            history(tx, stored, Author.of(actor), now, moves ? "move" : "name", diff, null, null);
            JsonArray fields = new JsonArray();
            diff.forEach(d -> fields.add(((JsonObject) d).getString("field")));
            tx.audit(actor.who(), now, "config.name", ref.subject(), withRemote(actor, values(ref).put("changed", fields).put("name", stored.name)));
            return evaluate(tx, ref, Optional.of(stored)).view();
        });
    }

    @Override
    public ObjectView create(Actor actor, Create create) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(create, "create");
        String name = checkedName(create.name());
        String description = Objects.requireNonNull(create.description(), "description").flatMap(ConfigObjects::checkedDescription).orElse(null);
        Instant now = now();
        return rows.write(tx -> {
            SecretStore.Binder binder = create instanceof Create.Partner ? binder(tx) : null;
            ConfigRows.Head head = tx.head(true);
            ConfigRows.ObjectRow r = new ConfigRows.ObjectRow();
            r.name = name;
            r.description = description;
            JsonObject body;
            switch (create) {
                case Create.Partner p -> {
                    body = new JsonObject();
                    r.ref = mint(tx, Ref.Kind.PARTY, "", Names.slug(name, true));
                }
                case Create.System s -> {
                    Optional<Ref> partner = Objects.requireNonNull(s.partner(), "partner").map(ConfigObjects::partnerRef);
                    partner.ifPresent(p -> livePartner(tx, p));
                    body = systemBody(s.instanceName());
                    r.partner = partner.map(Ref::key).orElse(null);
                    r.ref = mint(tx, Ref.Kind.SYSTEM, "", Names.slug(name, true));
                }
                case Create.Connection c -> {
                    Ref system = systemRef(c.system());
                    if (tx.share(system).filter(row -> !row.removed()).isEmpty()) {
                        throw invalid("system", "the system " + system.key() + " is not there or is removed");
                    }
                    body = connectionBody(c.adapter(), c.values(), c.mock());
                    r.ref = mint(tx, Ref.Kind.CONNECTION, system.key() + "/", Names.slug(name, false));
                    adapterDiffers(evaluate(tx, r.ref, Optional.empty()), r.ref, body.getString("adapter"));
                }
            }
            refuseFull(tx, r.ref.kind());
            refuseTaken(tx, r);
            Set<Long> drawn = new HashSet<>();
            r.incarnation = draw(tx, drawn);
            if (create instanceof Create.Partner) {
                return putVersion(tx, binder, head, r, new JsonObject(), body, Jcs.write(body), files.newest(Ref.Kind.PARTY), actor, now,
                        Optional.empty(), Optional.empty(), values(r.ref));
            }
            r.draftId = draw(tx, drawn);
            r.draftFormat = files.newest(r.ref.kind());
            r.draft = Jcs.write(body);
            r.draftAt = now;
            r.draftBy = actor.who().name();
            r.revision++;
            ConfigRows.ObjectRow stored = tx.put(r);
            history(tx, stored, Author.of(actor), now, "save", diff(new JsonObject(), body), null, null);
            return evaluate(tx, r.ref, Optional.of(stored)).view();
        });
    }

    /**
     * The key a create gives: {@code prefix} and {@code slug}, else the first of {@code <slug>-2} to
     * {@code <slug>-}{@value #MAX_SUFFIX}, else {@code <slug>-} and eight base32 characters drawn from the injected randomness,
     * each the first that no row of {@code kind} holds or held.
     */
    private Ref mint(ConfigRows.Tx tx, Ref.Kind kind, String prefix, String slug) {
        for (int n = 1; n <= MAX_SUFFIX; n++) {
            Ref ref = new Ref(kind, prefix + slug + (n == 1 ? "" : "-" + n));
            if (tx.row(ref, false).isEmpty()) return ref;
        }
        while (true) {
            long bits = random.nextLong();
            StringBuilder suffix = new StringBuilder(8);
            for (int i = 0; i < 8; i++) suffix.append(BASE32[(int) (bits >>> (5 * i)) & 31]);
            Ref ref = new Ref(kind, prefix + slug + "-" + suffix);
            if (tx.row(ref, false).isEmpty()) return ref;
        }
    }

    /** 409 {@code config-full} when the configuration holds the most objects of {@code kind}, removed ones included. */
    private void refuseFull(ConfigRows.Tx tx, Ref.Kind kind) {
        int most = limits.most(kind);
        if (tx.count(kind) >= most) {
            throw new ConfigRefusal(409, RefusalCode.CONFIG_FULL, "the configuration holds " + most + " objects of kind " + kind.id()
                    + ", the most it holds", new JsonObject().put("kind", kind.id()).put("most", most));
        }
    }

    /** 409 {@code name-taken} when another object of the kind of {@code r}, not removed, holds its name where it is unique. */
    private static void refuseTaken(ConfigRows.Tx tx, ConfigRows.ObjectRow r) {
        Optional<ConfigRows.ObjectRow> holder = tx.named(r.ref.kind(), r.scope(), Names.fold(r.name), r.ref);
        if (holder.isPresent()) throw nameTaken(r.ref.kind(), holder.get().name);
    }

    /** 409 {@code name-taken}: another object of {@code kind} holds {@code name}, which the refusal names, never that object's key. */
    static ConfigRefusal nameTaken(Ref.Kind kind, String name) {
        return new ConfigRefusal(409, RefusalCode.NAME_TAKEN, "another " + kind.id() + " is named " + name + " there",
                new JsonObject().put("kind", kind.id()).put("name", name));
    }

    /**
     * The checks of the removed row {@code r} coming back with a body: its name is free where it is unique, and a system's
     * party, its row taken {@code for share}, is there and not removed.
     */
    private static void comesBack(ConfigRows.Tx tx, ConfigRows.ObjectRow r) {
        if (r.partner != null) livePartner(tx, Ref.partner(r.partner));
        refuseTaken(tx, r);
    }

    /** Takes the party's row {@code for share}; 422 {@code invalid} {@code party} when it is not there or is removed. */
    private static void livePartner(ConfigRows.Tx tx, Ref partner) {
        if (tx.share(partner).filter(p -> !p.removed()).isEmpty()) {
            throw invalid("party", "the party " + partner.key() + " is not there or is removed");
        }
    }

    /** The name of the party {@code key}; null for none. */
    private static String partnerName(ConfigRows.Tx tx, String key) {
        return key == null ? null : tx.row(Ref.partner(key), false).map(p -> p.name).orElse(null);
    }

    private static String checkedName(String name) {
        if (name == null) throw invalid("name", "an object has a name");
        try {
            return Names.name(name);
        } catch (IllegalArgumentException refused) {
            throw invalid("name", refused.getMessage());
        }
    }

    private static Optional<String> checkedDescription(String description) {
        try {
            return Names.description(description);
        } catch (IllegalArgumentException refused) {
            throw invalid("description", refused.getMessage());
        }
    }

    private static Ref partnerRef(String key) {
        if (key == null) throw invalid("party", "a party's key is one segment");
        try {
            return Ref.partner(key);
        } catch (IllegalArgumentException refused) {
            throw invalid("party", "a party's key is one segment");
        }
    }

    private static Ref systemRef(String key) {
        if (key == null) throw invalid("system", "a system's key is one or two segments");
        try {
            return Ref.system(key);
        } catch (IllegalArgumentException refused) {
            throw invalid("system", "a system's key is one or two segments");
        }
    }

    @Override
    public void writeMocks(Actor actor, Change.Mocks change) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(change, "change");
        Objects.requireNonNull(change.confirm(), "confirm");
        Instant now = now();
        rows.write(tx -> {
            ConfigRows.Head head = tx.head(true);
            if (head.mocksAllowed() != change.expect()) {
                throw new ConfigRefusal(412, RefusalCode.CHANGED, "mocks were " + (head.mocksAllowed() ? "allowed" : "not allowed")
                        + " when the switch was written", new JsonObject().put("mocksAllowed", head.mocksAllowed()));
            }
            if (head.mocksAllowed() && !change.allowed()) {
                List<Unserved> unserved = new ArrayList<>();
                for (ConfigRows.ObjectRow r : tx.inForce()) {
                    if (r.ref.kind() != Ref.Kind.CONNECTION || !verifies(r) || member(bodyOf(r), "mock", JsonObject.class) == null) continue;
                    for (ConfigRows.Use u : tx.uses(r.ref.key())) unserved.add(new Unserved(u, List.of(new JsonObject().put("lacks", "mocked"))));
                }
                if (!unserved.isEmpty()) {
                    List<Unserved> sorted = sorted(unserved);
                    String digest = confirmDigest("config/mocks", sorted);
                    if (change.confirm().isEmpty() || !change.confirm().get().equals(digest)) {
                        JsonArray uses = new JsonArray();
                        for (Unserved u : sorted) {
                            uses.add(step(new JsonObject().put("connection", u.use().connection()).put("flow", u.use().flow()), u.use())
                                    .put("direction", u.use().direction()).put("lacks", new JsonArray(new ArrayList<>(u.lacks()))));
                        }
                        throw new ConfigRefusal(409, RefusalCode.IN_USE, "turning mocks off would leave " + unserved.size()
                                + " uses of mocked connections unserved: confirm with the digest of the uses", new JsonObject(),
                                new JsonObject().put("uses", uses).put("digest", digest), null);
                    }
                }
            }
            long generation = raise(tx, head, change.allowed(), new HashSet<>());
            JsonObject detail = new JsonObject().put("allowed", change.allowed()).put("generation", generation);
            change.confirm().ifPresent(c -> detail.put("confirm", c));
            tx.audit(actor.who(), now, "config.mocks", "config/mocks", withRemote(actor, detail));
            tx.notifyGeneration(generation);
            return null;
        });
    }

    // ---------------------------------------------------------------------------------------------------------------- export and import

    @Override
    public Export export(Scope scope) {
        Objects.requireNonNull(scope, "scope");
        Map<String, JsonObject> listed = listedSecrets();
        return rows.read(tx -> {
            List<File> files = new ArrayList<>();
            List<Ref> refused = new ArrayList<>();
            for (ConfigRows.ObjectRow r : inScope(tx, scope)) {
                boolean partner = r.ref.kind() == Ref.Kind.PARTY;
                if (partner ? r.removed() : r.version == 0 || r.body == null) continue;
                JsonObject body = partner && r.version == 0 ? new JsonObject() : verifies(r) ? bodyOf(r) : null;
                if (body == null) {
                    refused.add(r.ref);
                    continue;
                }
                Optional<Settings> form = form(r.ref, body);
                JsonObject labels = new JsonObject().put("name", r.name).put("description", r.description).put("party", r.partner);
                files.add(new File(ConfigFiles.path(r.ref), this.files.text(r.ref, body, form, secretsBlock(form, body, listed), labels)));
            }
            return new Export(files, refused);
        });
    }

    @Override
    public Plan importCheck(Set<Ref.Kind> writes, Scope scope, List<File> files) {
        importAsked(writes, scope, files);
        Map<String, JsonObject> listed = listedSecrets();
        Instant now = now();
        return rows.rolledBack(tx -> {
            Imported imported = imported(tx, Author.DRY_RUN, writes, scope, files, listed, now);
            refuseProblems(imported.document());
            return new Plan(imported.document());
        });
    }

    @Override
    public Plan importWrite(Actor actor, Set<Ref.Kind> writes, Scope scope, List<File> files, String expect, Optional<String> note) {
        Objects.requireNonNull(actor, "actor");
        importAsked(writes, scope, files);
        requireExpect(expect);
        Objects.requireNonNull(note, "note");
        Map<String, JsonObject> listed = listedSecrets();
        Instant now = now();
        return rows.write(tx -> {
            Imported imported = imported(tx, Author.of(actor), writes, scope, files, listed, now);
            JsonObject document = imported.document();
            if (!document.getString("expect").equals(expect)) {
                throw new ConfigRefusal(412, RefusalCode.CHANGED, "the files or the objects they name changed since the dry run that gave"
                        + " expect: this is the dry run as it is now", new JsonObject(), document, null);
            }
            refuseProblems(document);
            for (Ref.Kind kind : Ref.Kind.values()) {
                boolean creates = imported.named().stream().anyMatch(n -> n.ref.kind() == kind && n.creates);
                long most = limits.most(kind);
                if (creates && tx.count(kind) > most) {
                    throw new ConfigRefusal(409, RefusalCode.CONFIG_FULL, "the import would make the configuration hold more than " + most
                            + " objects of kind " + kind.id() + ", the most it holds", new JsonObject().put("kind", kind.id()).put("most", most));
                }
            }
            refuseNote(note, new JsonObject());
            note.ifPresent(text -> imported.staged().forEach(id -> tx.note(id, text)));
            JsonArray answered = new JsonArray();
            JsonArray audited = new JsonArray();
            for (Named n : imported.named()) {
                answered.add(values(n.ref).put("change", n.change).put("inForce", n.inForce).put("etag", n.after.etag())
                        .put("draft", n.after.json().getValue("draft")));
                audited.add(values(n.ref).put("change", n.change).put("fields", n.fields.copy()));
            }
            JsonObject detail = new JsonObject().put("scope", scope.json()).put("objects", audited).put("blockers", document.getJsonArray("blockers"));
            note.ifPresent(text -> detail.put("note", text));
            tx.audit(actor.who(), now, "config.import", "config/import", withRemote(actor, detail));
            return new Plan(new JsonObject().put("objects", answered).put("blockers", document.getJsonArray("blockers"))
                    .put("notes", document.getJsonArray("notes")).put("unnamed", document.getJsonArray("unnamed")));
        });
    }

    /**
     * Who a history row and a draft name: the actor's name, user id (null for none), the path it came by and its credential
     * (null for none).
     */
    private record Author(String name, Long userId, String via, String credential) {

        /** The store's own author, whom the rows a dry run writes, and rolls back, name. */
        static final Author DRY_RUN = new Author("rail8-dry-run", null, "local", null);

        static Author of(Actor actor) {
            return new Author(actor.who().name(), actor.who().userOrNull(), actor.who().via(), actor.who().credential().orElse(null));
        }
    }

    /**
     * One object an import's files name and checks: the first file that names it, its row, what the file does to it, and its
     * answer before the import and after its writes.
     */
    private static final class Named {
        final Ref ref;
        final String path;
        /** The file's body in the newest format, unchecked; null when the file could not be read whole. */
        final JsonObject file;
        Optional<ConfigRows.ObjectRow> row = Optional.empty();
        /** The body the file gives, checked as a save checks it; null when it is refused. */
        JsonObject body;
        String change;
        boolean inForce;
        JsonArray fields = new JsonArray();
        /** Whether the import creates the object's row. */
        boolean creates;
        /** The object's answer before the import. */
        ObjectView before;
        /** The object's answer as the import's writes left it; null when the import has problems. */
        ObjectView after;

        /** The members of the file that name the object: {@code name}, {@code description} and {@code party}, each when it holds it. */
        JsonObject labels = new JsonObject();
        /** The name, description and party the import leaves the object with. */
        String name;
        String description;
        String partner;
        /** Whether the import changes the object's body, so writes a draft. */
        boolean drafts;
        /** Whether the import changes the object's name, description or party, and the changes, each {@code {field, from, to}}. */
        JsonArray relabels = new JsonArray();

        Named(Ref ref, String path, JsonObject file) {
            this.ref = ref;
            this.path = path;
            this.file = file;
        }
    }

    /** The plan of an import: the named objects whose files were checked, by kind and key, and the lists of its document. */
    private record Planned(List<Named> named, List<Map<String, Object>> digests, JsonArray blockers, JsonArray notes, JsonArray unnamed,
                           JsonArray problems) { }

    /**
     * An import carried out in a transaction: its document, the objects it names with their answers, and the ids of the history
     * rows it staged, which hold no note.
     */
    private record Imported(JsonObject document, List<Named> named, List<Long> staged) { }

    /** The order of an import's objects: parties first, so a party is listed before the systems that name it, then by kind and key. */
    private static final Comparator<Ref> BY_KIND_AND_KEY = Comparator.comparing((Ref r) -> r.kind() != Ref.Kind.PARTY)
            .thenComparing(Ref::kind).thenComparing(Ref::key);

    private static void importAsked(Set<Ref.Kind> writes, Scope scope, List<File> files) {
        Objects.requireNonNull(writes, "writes");
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(files, "files");
        if (files.size() > MAX_IMPORT_FILES) {
            throw new ConfigRefusal(413, RefusalCode.TOO_LARGE, "an import holds at most " + MAX_IMPORT_FILES + " files: import the folder by"
                    + " kind or by prefix, each call all or none", new JsonObject().put("max", MAX_IMPORT_FILES));
        }
    }

    /**
     * The import of {@code files} over {@code scope} by {@code author} in the write transaction {@code tx}, as the dry run and the
     * write both compute it: the plan under the write's locks, with one evaluation of each named object for {@code before}; when
     * it has no problem, a draft of each object a file creates or changes, each with its history row and no note, and the trim;
     * then one evaluation of each named object as the writes left it. Its document is
     * {@code {expect, objects: [{kind, key, change, fields, inForce, before, draft}], blockers, notes, unnamed, problems}}.
     */
    private Imported imported(ConfigRows.Tx tx, Author author, Set<Ref.Kind> writes, Scope scope, List<File> files,
                              Map<String, JsonObject> listed, Instant now) {
        Planned planned = plan(tx, writes, scope, files, listed);
        List<Long> staged = new ArrayList<>();
        boolean writing = planned.problems().isEmpty();
        if (writing) {
            Set<Long> drawn = new HashSet<>();
            for (Named n : planned.named()) {
                ConfigRows.ObjectRow r = n.row.map(ConfigRows.ObjectRow::copy).orElse(null);
                if (r == null) {
                    r = new ConfigRows.ObjectRow();
                    r.ref = n.ref;
                    r.incarnation = draw(tx, drawn);
                    n.creates = true;
                }
                r.name = n.name;
                r.description = n.description;
                r.partner = n.partner;
                if (n.drafts) {
                    JsonObject from = inForceBody(r);
                    r.draftId = draw(tx, drawn);
                    r.draftFormat = this.files.newest(n.ref.kind());
                    r.draft = Jcs.write(n.body);
                    r.draftAt = now;
                    r.draftBy = author.name();
                    r.revision++;
                    r = tx.put(r);
                    JsonArray diff = diff(from, n.body);
                    n.relabels.forEach(diff::add);
                    staged.add(history(tx, r, author, now, "import", diff, null, null).id);
                } else if (!n.relabels.isEmpty()) {
                    r.revision++;
                    r = tx.put(r);
                    boolean moves = n.relabels.stream().anyMatch(d -> ((JsonObject) d).getString("field").equals("party"));
                    staged.add(history(tx, r, author, now, moves ? "move" : "name", n.relabels.copy(), null, null).id);
                } else {
                    r = n.row.orElseThrow();
                }
                n.row = Optional.of(r);
            }
            for (Named n : planned.named()) n.after = evaluate(tx, n.ref, n.row).view();
        }
        JsonArray objects = new JsonArray();
        for (Named n : planned.named()) {
            JsonObject object = values(n.ref).put("change", n.change).put("fields", n.fields.copy()).put("inForce", n.inForce)
                    .put("before", HEX.formatHex(Jcs.sha256(List.of("rail8 import before v1", n.before.etag()))));
            if (writing) object.put("draft", uncommitted(n.after.json().getValue("draft")));
            objects.add(object);
        }
        JsonObject document = new JsonObject().put("objects", objects).put("blockers", planned.blockers()).put("notes", planned.notes())
                .put("unnamed", planned.unnamed()).put("problems", planned.problems());
        String expect = HEX.formatHex(Jcs.sha256(List.of("rail8 import v2", scope.json(), planned.digests(), document)));
        return new Imported(new JsonObject().put("expect", expect).mergeIn(document), planned.named(), staged);
    }

    /** A draft as an import's document shows it: without its id, when it was saved and by whom, which only a commit fixes. */
    private static Object uncommitted(Object draft) {
        if (!(draft instanceof JsonObject d)) return null;
        JsonObject copy = d.copy();
        copy.remove("id");
        copy.remove("savedAt");
        copy.remove("savedBy");
        return copy;
    }

    /**
     * The plan of {@code files} over {@code scope} in {@code tx}, under the write's locks: {@code config_store} for update, then
     * the named rows for update, by kind and key. Each named object whose file was checked is evaluated once, for its answer
     * before the import.
     */
    private Planned plan(ConfigRows.Tx tx, Set<Ref.Kind> writes, Scope scope, List<File> files, Map<String, JsonObject> listed) {
        JsonArray problems = new JsonArray();
        List<Map<String, Object>> digests = new ArrayList<>();
        TreeMap<Ref, Named> named = new TreeMap<>(BY_KIND_AND_KEY);
        for (File f : files) {
            digests.add(Map.of("path", f.path(), "sha256", HEX.formatHex(sha256(f.text()))));
            ConfigFiles.Read read = this.files.read(f.path(), f.text());
            read.problems().forEach(problems::add);
            if (read.ref().isEmpty()) continue;
            Ref ref = read.ref().get();
            if (!scope.covers(ref)) {
                problems.add(problem(f.path(), ref, "outside-scope", ref + " is outside the import's scope " + scope.json().encode()));
            }
            if (!writes.contains(ref.kind())) {
                problems.add(problem(f.path(), ref, "not-allowed", "the caller may not write objects of kind " + ref.kind().id())
                        .put("action", ref.kind() == Ref.Kind.PARTY ? "config.parties" : "config.connections"));
            }
            Named first = named.get(ref);
            if (first != null) {
                problems.add(problem(f.path(), ref, "duplicate", "the file " + first.path + " names " + ref + " too"));
                continue;
            }
            Named n = new Named(ref, f.path(), read.body().orElse(null));
            n.labels = read.labels();
            named.put(ref, n);
        }
        ConfigRows.Head head = tx.head(true);
        for (Named n : named.values()) n.row = tx.row(n.ref, true);
        List<Named> checked = new ArrayList<>();
        Map<List<Object>, Named> names = new HashMap<>();
        JsonArray blockers = new JsonArray();
        JsonArray notes = new JsonArray();
        for (Named n : named.values()) {
            ConfigRows.ObjectRow r = n.row.orElse(null);
            if (n.file == null) continue;
            Evaluation e = evaluate(tx, n.ref, n.row);
            try {
                n.body = switch (n.ref.kind()) {
                    case CONNECTION -> importedConnection(n, problems);
                    case SYSTEM -> systemBody(n.file.getString("instanceName"));
                    case PARTY -> new JsonObject();
                };
                if (n.body != null && n.ref.kind() == Ref.Kind.CONNECTION) adapterDiffers(e, n.ref, n.body.getString("adapter"));
                if (n.body != null) labelled(tx, n, e, named, names, problems);
            } catch (ConfigRefusal refused) {
                problems.add(problem(n.path, n.ref, refused.code(), refused.getMessage()).mergeIn(refused.values().copy().put("path", n.path)));
                n.body = null;
            }
            if (n.body == null) continue;
            n.before = e.view();
            JsonObject mine = normal(n.ref, n.body);
            Optional<Reading> reading = e.reading();
            boolean refused = reading.isPresent() && !reading.get().good();
            JsonObject draft = reading.isEmpty() || refused ? null : normal(n.ref, side(reading.get()));
            JsonObject inForce = r == null || r.body == null ? null : normal(n.ref, Objects.requireNonNullElseGet(bodyOf(r), JsonObject::new));
            JsonObject base = draft != null ? draft : inForce;
            n.inForce = e.inForceVerifies() && inForce != null && same(inForce, mine);
            n.drafts = base == null || !(draft != null ? same(draft, mine) : n.inForce);
            n.change = base == null ? "created" : n.drafts || !n.relabels.isEmpty() ? "changed" : "unchanged";
            for (Object d : diff(base == null ? new JsonObject() : base, mine)) n.fields.add(((JsonObject) d).getString("field"));
            for (Object d : n.relabels) n.fields.add(((JsonObject) d).getString("field"));
            if (refused || draft != null && !same(draft, mine)) {
                problems.add(problem(n.path, n.ref, "draft-waits", n.ref + " has a draft saved by " + r.draftBy + " that differs from its file:"
                        + " its author or a connection administrator discards it first").put("savedBy", r.draftBy));
            }
            checked.add(n);
            boolean mocked = n.body.containsKey("mock");
            if (mocked && !head.mocksAllowed()) {
                notes.add(values(n.ref).put("code", "mocks-not-allowed").put("text", n.ref + " is mocked, and the environment does not allow mocks"));
            }
            if (n.ref.kind() == Ref.Kind.CONNECTION && !mocked) blockers(tx, n.ref, n.body, listed).forEach(blockers::add);
        }
        JsonArray unnamed = new JsonArray();
        for (ConfigRows.ObjectRow r : inScope(tx, scope)) {
            if ((r.body != null || r.draft != null) && !named.containsKey(r.ref)) unnamed.add(values(r.ref));
        }
        digests.sort(Comparator.comparing((Map<String, Object> d) -> (String) d.get("path")).thenComparing(d -> (String) d.get("sha256")));
        return new Planned(List.copyOf(checked), digests, blockers, notes, unnamed, problems);
    }

    /**
     * The name, description and party the file of {@code n} leaves its object with, and their changes. A file of a format with
     * names states all three: a member it does not hold is none. A file of a format without names keeps those of the row, and
     * an object it would create is {@code name-missing}. A party is one whose row is there and not removed, or one a file of
     * the same import names whose row is not removed (an import does not bring a removed party back), else
     * {@code party-missing}; a system whose party changes while a deployed flow uses one of its
     * connections is {@code system-in-use}; a name another object holds where it is unique, or another file of the import
     * gives there, is {@code name-taken}. Each is a problem of the import.
     */
    private void labelled(ConfigRows.Tx tx, Named n, Evaluation e, Map<Ref, Named> named, Map<List<Object>, Named> names, JsonArray problems) {
        ConfigRows.ObjectRow row = n.row.orElse(null);
        boolean stated = n.labels.containsKey("name");
        if (!stated && row == null) {
            problems.add(problem(n.path, n.ref, "name-missing", "the file of " + n.ref + " gives it no name: write the file in format "
                    + files.newest(n.ref.kind())));
            n.body = null;
            return;
        }
        n.name = stated ? checkedName(n.labels.getString("name")) : row.name;
        n.description = stated ? checkedDescription(n.labels.getString("description")).orElse(null) : row.description;
        n.partner = n.ref.kind() != Ref.Kind.SYSTEM ? null : stated ? n.labels.getString("party") : row.partner;
        String wasPartner = row == null ? null : row.partner;
        if (n.partner != null && !Objects.equals(n.partner, wasPartner)) {
            Ref partner = partnerRef(n.partner);
            boolean there = named.containsKey(partner) ? named.get(partner).row.filter(ConfigRows.ObjectRow::removed).isEmpty()
                    : tx.share(partner).filter(p -> !p.removed()).isPresent();
            if (!there) {
                problems.add(problem(n.path, n.ref, "party-missing", "the party " + n.partner + " is neither in the environment nor in"
                        + " the import").put("party", n.partner));
            }
        }
        if (row != null && !Objects.equals(n.partner, wasPartner) && !e.uses().isEmpty()) {
            List<String> flows = e.uses().stream().map(ConfigRows.Use::flow).distinct().sorted().toList();
            problems.add(problem(n.path, n.ref, "system-in-use", "the flows " + flows + " use connections of " + n.ref
                    + ", so its party does not change while they are deployed").put("flows", new JsonArray(flows)));
        }
        if (row != null) {
            if (!n.name.equals(row.name)) n.relabels.add(new JsonObject().put("field", "name").put("from", row.name).put("to", n.name));
            if (!Objects.equals(n.description, row.description)) {
                n.relabels.add(new JsonObject().put("field", "description").put("from", row.description).put("to", n.description));
            }
            if (!Objects.equals(n.partner, wasPartner)) {
                n.relabels.add(new JsonObject().put("field", "party").put("from", partnerName(tx, wasPartner)).put("to", n.partner == null ? null
                        : named.containsKey(Ref.partner(n.partner)) ? named.get(Ref.partner(n.partner)).name : partnerName(tx, n.partner)));
            }
        }
        ConfigRows.ObjectRow target = new ConfigRows.ObjectRow();
        target.ref = n.ref;
        target.name = n.name;
        target.partner = n.partner;
        Named first = names.putIfAbsent(List.of(n.ref.kind(), target.scope(), Names.fold(n.name)), n);
        Optional<String> holder = first != null ? Optional.of(first.name)
                : tx.named(n.ref.kind(), target.scope(), Names.fold(n.name), n.ref).filter(h -> !named.containsKey(h.ref)).map(h -> h.name);
        if (holder.isPresent()) {
            problems.add(problem(n.path, n.ref, "name-taken", "another " + n.ref.kind().id() + " is named " + holder.get() + " there")
                    .put("name", holder.get()));
        }
    }

    /**
     * The body of a connection's file, checked as a save checks it; null, with a problem {@code unknown-field} for each, when its
     * values set a field the adapter does not know.
     */
    private JsonObject importedConnection(Named n, JsonArray problems) {
        String adapterName = n.file.getString("adapter");
        JsonObject values = n.file.getJsonObject("values");
        Optional<Adapter> adapter = adapters.apply(adapterName);
        if (adapter.isPresent()) {
            Settings form = adapter.get().forms().connection();
            boolean unknown = false;
            for (String field : new TreeSet<>(values.fieldNames())) {
                if (field.equals(ALLOWED_HOSTS) || form.has(field)) continue;
                problems.add(problem(n.path, n.ref, "unknown-field", "the adapter " + adapterName + " has no field " + field)
                        .put("adapter", adapterName).put("field", field));
                unknown = true;
            }
            if (unknown) return null;
        }
        Optional<Change.Mock> mock = n.file.getValue("mock") instanceof JsonObject m
                ? Optional.of(new Change.Mock(m.getString("reply"), Optional.ofNullable(m.getString("delay")), Optional.ofNullable(m.getString("fail"))))
                : Optional.empty();
        return connectionBody(adapterName, values.getMap(), mock);
    }

    /**
     * What would refuse a later activation of the connection {@code ref} with {@code body} without refusing its draft: each secret
     * its secret fields name that the store does not hold ({@code not-set}), holds of a kind its field does not take
     * ({@code kind}), or holds unreadable on this node ({@code unreadable}).
     */
    private List<JsonObject> blockers(ConfigRows.Tx tx, Ref ref, JsonObject body, Map<String, JsonObject> listed) {
        Settings form = adapter(body.getString("adapter")).forms().connection();
        Map<String, Set<Secret.Kind>> uses = secretUses(body);
        Map<String, Secret.Kind> kinds = tx.kinds(uses.keySet());
        List<JsonObject> blockers = new ArrayList<>();
        JsonObject values = body.getJsonObject("values");
        for (String field : form.secrets()) {
            if (!(values.getValue(field) instanceof String s) || !s.startsWith(REFERENCE)) continue;
            String name = s.substring(REFERENCE.length());
            Secret.Kind kind = kinds.get(name);
            JsonObject entry = listed.get(name);
            String code = kind == null ? "not-set" : !form.kinds(field).contains(kind) ? "kind"
                    : entry != null && entry.getBoolean("unreadable", false) ? "unreadable" : null;
            if (code == null) continue;
            blockers.add(values(ref).put("field", field).put("secret", name).put("code", code).put("text", switch (code) {
                case "not-set" -> "the secret " + name + " is not set in this environment";
                case "kind" -> "the secret " + name + " is of a kind the field " + field + " does not take";
                default -> "the secret " + name + " does not open on this node";
            }));
        }
        return blockers;
    }

    /** Refuses with 422, answering {@code document}, when it has problems: {@code format} when a file is of a kind or a format this node does not read. */
    private static void refuseProblems(JsonObject document) {
        JsonArray problems = document.getJsonArray("problems");
        if (problems.isEmpty()) return;
        boolean format = problems.stream().anyMatch(p -> "format".equals(((JsonObject) p).getString("code")));
        throw new ConfigRefusal(422, format ? RefusalCode.FORMAT : RefusalCode.PROBLEMS, "the import has " + problems.size()
                + " problems, so nothing is written", new JsonObject().put("problems", problems.size()), document, null);
    }

    /** Every row of {@code scope}, by kind and key. */
    private static List<ConfigRows.ObjectRow> inScope(ConfigRows.Tx tx, Scope scope) {
        List<ConfigRows.ObjectRow> all = new ArrayList<>();
        for (Ref.Kind kind : Ref.Kind.values()) {
            if (scope.kind().isPresent() && scope.kind().get() != kind) continue;
            String after = "";
            while (true) {
                List<ConfigRows.ObjectRow> page = tx.rows(kind, scope.prefix().orElse(""), after, MAX_PAGE);
                all.addAll(page);
                if (page.size() < MAX_PAGE) break;
                after = page.getLast().ref.key();
            }
        }
        return all;
    }

    /** The form of the connection {@code ref}'s adapter that {@code body} names, when the node knows it; none for a system. */
    private Optional<Settings> form(Ref ref, JsonObject body) {
        if (ref.kind() != Ref.Kind.CONNECTION) return Optional.empty();
        return Optional.ofNullable(member(body, "adapter", String.class)).flatMap(adapters).map(a -> a.forms().connection());
    }

    /** {@code body} as an import compares it: a connection's values without those at their defaults. */
    private JsonObject normal(Ref ref, JsonObject body) {
        return form(ref, body).map(f -> ConfigFiles.withoutDefaults(body, f)).orElse(body);
    }

    // ---------------------------------------------------------------------------------------------------------------- stored bodies

    /**
     * The one reader of a stored body: the object {@code text} holds, or empty when the text is not read. A text is read when it
     * holds at most {@link #MAX_STORED_TEXT} characters and is one JSON object with nothing after it, within the parser's limits,
     * with no member name twice, every number an integer with no fraction and no exponent within ±2^53, and every string and
     * member name well-formed UTF-16. A number is kept as a long, never through a floating-point type.
     */
    static Optional<JsonObject> stored(String text) {
        if (text == null || text.length() > MAX_STORED_TEXT) return Optional.empty();
        try (JsonParser p = STORED.createParser(text)) {
            if (p.nextToken() != JsonToken.START_OBJECT) return Optional.empty();
            JsonObject body = storedObject(p);
            return p.nextToken() == null ? Optional.of(body) : Optional.empty();
        } catch (IOException | NotRead unread) {
            return Optional.empty();
        }
    }

    /** What the one reader does not read; thrown and caught inside it. */
    private static final class NotRead extends RuntimeException {
        NotRead() {
            super(null, null, false, false);
        }
    }

    private static JsonObject storedObject(JsonParser p) throws IOException {
        JsonObject object = new JsonObject();
        for (JsonToken t = p.nextToken(); t != JsonToken.END_OBJECT; t = p.nextToken()) {
            if (t == null || !Jcs.wellFormed(p.currentName())) throw new NotRead();
            String name = p.currentName();
            object.put(name, storedValue(p, p.nextToken()));
        }
        return object;
    }

    private static Object storedValue(JsonParser p, JsonToken t) throws IOException {
        if (t == null) throw new NotRead();
        return switch (t) {
            case START_OBJECT -> storedObject(p);
            case START_ARRAY -> {
                JsonArray array = new JsonArray();
                for (JsonToken v = p.nextToken(); v != JsonToken.END_ARRAY; v = p.nextToken()) array.add(storedValue(p, v));
                yield array;
            }
            case VALUE_STRING -> {
                String text = p.getText();
                if (!Jcs.wellFormed(text)) throw new NotRead();
                yield text;
            }
            case VALUE_NUMBER_INT -> {
                String digits = p.getText();   // as written: an integer token has no fraction and no exponent
                if (digits.length() > 17) throw new NotRead();
                long n = Long.parseLong(digits);
                if (n > Jcs.MAX_EXACT || n < -Jcs.MAX_EXACT) throw new NotRead();
                yield n;
            }
            case VALUE_TRUE -> Boolean.TRUE;
            case VALUE_FALSE -> Boolean.FALSE;
            case VALUE_NULL -> null;
            default -> throw new NotRead();
        };
    }

    /** The member {@code name} of {@code body} when it is of {@code type}; null when it is absent, of another type, or no body is. */
    private static <T> T member(JsonObject body, String name, Class<T> type) {
        Object value = body == null ? null : body.getValue(name);
        return type.isInstance(value) ? type.cast(value) : null;
    }

    /**
     * A body in force or kept, stored as {@code text} in {@code format}, in the newest format this node reads: read by the one
     * reader, then upgraded by the chain from {@code format}. Null when the text is not read or its format is not one the node
     * reads, 1 to its newest: such a body has no member here. Null for a removal too, whose text is SQL NULL.
     */
    private JsonObject body(Ref ref, Integer format, String text) {
        if (text == null || format == null || format < 1 || format > files.newest(ref.kind())) return null;
        return stored(text).map(b -> files.upgrade(ref.kind(), format, b)).orElse(null);
    }

    /** The body in force of {@code r} in the newest format; null when none is or it has no member here. */
    private JsonObject bodyOf(ConfigRows.ObjectRow r) {
        return body(r.ref, r.format, r.body);
    }

    /**
     * What a stored draft is: a body a save writes again as it is ({@code body}), a removal, or {@code refused}, the refusal
     * a consent and an activation answer for it.
     */
    private record Reading(JsonObject body, boolean removal, ConfigRefusal refused) {

        boolean good() {
            return refused == null;
        }
    }

    /**
     * The reading of the draft of {@code r}, empty when none is stored. A draft whose format is not the one the node writes for
     * the kind, whose text is not read, or which a save would write otherwise is refused, quoting nothing of it; one that is
     * exactly {@code {"removed": true}} is a removal; any other is good. It throws nothing.
     */
    private Optional<Reading> reading(ConfigRows.ObjectRow r) {
        if (r.draft == null) return Optional.empty();
        Optional<JsonObject> d = r.draftFormat != null && r.draftFormat == files.newest(r.ref.kind()) ? stored(r.draft) : Optional.empty();
        if (d.isEmpty()) return Optional.of(refused(r.ref, invalid("draft", "not read"), "draft"));
        if (d.get().size() == 1 && Boolean.TRUE.equals(d.get().getValue("removed"))) return Optional.of(new Reading(null, true, null));
        JsonObject checked;
        try {
            checked = checked(r.ref, d.get());
        } catch (ConfigRefusal refusal) {
            return Optional.of(refused(r.ref, refusal, known(r.ref, d.get(), refusal.values().getString("field"))));
        }
        if (!Jcs.write(checked).equals(Jcs.write(d.get()))) return Optional.of(refused(r.ref, invalid("draft", "not as a save writes it"), "draft"));
        return Optional.of(new Reading(d.get(), false, null));
    }

    /** A refused draft of {@code ref}: the status and code of {@code refusal}, naming {@code field}. */
    private static Reading refused(Ref ref, ConfigRefusal refusal, String field) {
        return new Reading(null, false, refusal.as("The draft of " + ref.key() + " is not one a save would write (" + field
                + "): save its values anew or discard it.", values(ref).put("field", field)));
    }

    /**
     * {@code field} as the refusal of a stored draft {@code d} names it: a member of the kind's body, or a field of the form of the
     * adapter {@code d} names, as this node knows them. Any other name, or none, is {@code draft}.
     */
    private String known(Ref ref, JsonObject d, String field) {
        if (field == null) return "draft";
        boolean known = switch (ref.kind()) {
            case CONNECTION -> Set.of("adapter", "values", "mock", "mock.reply", "mock.delay", "mock.fail", "values." + ALLOWED_HOSTS).contains(field)
                    || field.startsWith("values.") && Optional.ofNullable(member(d, "adapter", String.class)).flatMap(adapters)
                            .map(a -> a.forms().connection().has(field.substring("values.".length()))).orElse(false);
            case SYSTEM -> field.equals("instanceName");
            case PARTY -> false;
        };
        return known ? field : "draft";
    }

    /**
     * The checks of a save of the kind of {@code ref} over {@code d}, a stored body read by its members' types: the body a save of
     * its members writes, or the refusal that save answers.
     */
    private JsonObject checked(Ref ref, JsonObject d) {
        return switch (ref.kind()) {
            case CONNECTION -> {
                JsonObject values = member(d, "values", JsonObject.class);
                JsonObject m = member(d, "mock", JsonObject.class);
                Optional<Change.Mock> mock = m == null ? Optional.empty() : Optional.of(new Change.Mock(member(m, "reply", String.class),
                        Optional.ofNullable(member(m, "delay", String.class)), Optional.ofNullable(member(m, "fail", String.class))));
                yield connectionBody(member(d, "adapter", String.class), values == null ? null : values.getMap(), mock);
            }
            case SYSTEM -> systemBody(member(d, "instanceName", String.class));
            case PARTY -> new JsonObject();
        };
    }

    /** The draft of a reading as a side of a diff: its body, or a removal; null for a refused draft, which is compared with nothing. */
    private static JsonObject side(Reading reading) {
        if (!reading.good()) return null;
        return reading.removal() ? new JsonObject().put("removed", true) : reading.body();
    }

    private static boolean same(JsonObject a, JsonObject b) {
        return Jcs.write(a).equals(Jcs.write(b));
    }

    /**
     * The block {@code secrets} of a file: each secret {@code body}'s secret fields name that the store holds, with its kind and,
     * for a key pair, its algorithm, its leaf's subject and end, and the fingerprint of its public key; never a value.
     */
    private static JsonObject secretsBlock(Optional<Settings> form, JsonObject body, Map<String, JsonObject> listed) {
        JsonObject block = new JsonObject();
        if (form.isEmpty() || !(body.getValue("values") instanceof JsonObject values)) return block;
        TreeMap<String, JsonObject> named = new TreeMap<>();
        for (String field : form.get().secrets()) {
            if (!(values.getValue(field) instanceof String s) || !s.startsWith(REFERENCE)) continue;
            String name = s.substring(REFERENCE.length());
            JsonObject entry = listed.get(name);
            if (entry == null) continue;
            JsonObject facts = new JsonObject().put("kind", entry.getString("kind"));
            if (entry.getValue("keyPair") instanceof JsonObject pair) {
                for (String fact : List.of("algorithm", "subject", "notAfter", "fingerprint")) {
                    if (pair.getValue(fact) instanceof String text) facts.put(fact, text);
                }
            }
            named.put(name, facts);
        }
        named.forEach(block::put);
        return block;
    }

    /** The secret store's list, by name: each secret's kind, whether it opens on this node, and a key pair's public facts. */
    private Map<String, JsonObject> listedSecrets() {
        Map<String, JsonObject> listed = new HashMap<>();
        for (Object o : secrets.list().await().getJsonArray("secrets")) {
            JsonObject entry = (JsonObject) o;
            listed.put(entry.getString("name"), entry);
        }
        return listed;
    }

    private static JsonObject problem(String path, Ref ref, String code, String text) {
        return ConfigFiles.problem(path, code, text).put("kind", ref.kind().id()).put("key", ref.key());
    }

    private static byte[] sha256(String text) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException every) {
            throw new IllegalStateException("every Java platform has SHA-256", every);
        }
    }

    // ---------------------------------------------------------------------------------------------------------------- binding again

    /** What the secret store's tick asks: the rows bound under a key, and binding them again under the current one. */
    SecretStore.BoundRows bound() {
        return new SecretStore.BoundRows() {
            @Override
            public Future<Long> countUnder(SqlConnection tx, byte[] keyId) {
                return rows.within(tx, t -> t.countUnder(keyId));
            }

            @Override
            public Future<Integer> bindAgain(SqlConnection tx, int max) {
                return rows.within(tx, t -> ConfigObjects.this.bindAgain(t, Math.min(max, BATCH)));
            }
        };
    }

    /**
     * Each tag under another key is verified under the key it names: one that verifies is bound under the current key, one that
     * does not is cleared, its key id kept, and stays refused with a WARNING. A tag on a history row that is no activation of an
     * object is cleared the same way, unread. A batch that changed a row raises the generation.
     */
    private int bindAgain(ConfigRows.Tx tx, int batch) {
        SecretStore.Binder binder = binder(tx);
        byte[] current = binder.keyId();
        ConfigRows.Head head = tx.head(true);
        int changed = 0;
        List<ConfigRows.ObjectRow> objects = tx.boundElsewhere(current, batch);
        for (ConfigRows.ObjectRow found : objects) {
            ConfigRows.ObjectRow r = found.copy();
            if (r.tag != null && !Arrays.equals(r.keyId, current)) {
                Optional<byte[]> bytes = boundBytes(r.ref, r.incarnation, r.version, r.activation, r.format, r.body);
                if (bytes.isPresent() && secrets.verify(new SecretStore.Binding(r.keyId, r.tag), bytes.get())) {
                    SecretStore.Binding b = bind(binder, bytes.get());
                    r.keyId = b.keyId();
                    r.tag = b.tag();
                } else {
                    failed(r.ref, "its body in force", r.keyId);
                    r.tag = null;
                }
            }
            if (r.consentTag != null && !Arrays.equals(r.consentKeyId, current)) {
                byte[] bytes = Jcs.bytes(consentArray(r, HEX.formatHex(r.consent)));
                if (secrets.verify(new SecretStore.Binding(r.consentKeyId, r.consentTag), bytes)) {
                    SecretStore.Binding b = bind(binder, bytes);
                    r.consentKeyId = b.keyId();
                    r.consentTag = b.tag();
                } else {
                    failed(r.ref, "the consent to its draft", r.consentKeyId);
                    r.consentTag = null;
                }
            }
            tx.put(r);
            changed++;
        }
        if (objects.size() < batch) {
            for (ConfigRows.History h : tx.historyBoundElsewhere(current, batch - objects.size())) {
                if (h.ref == null || !"activate".equals(h.change)) {
                    cleared(h);
                    tx.bindHistory(h.id, h.keyId, null);
                    changed++;
                    continue;
                }
                Optional<byte[]> bytes = boundBytes(h.ref, h.incarnation, h.version, h.activation, h.format, h.body);
                if (bytes.isPresent() && secrets.verify(new SecretStore.Binding(h.keyId, h.tag), bytes.get())) {
                    SecretStore.Binding b = bind(binder, bytes.get());
                    tx.bindHistory(h.id, b.keyId(), b.tag());
                } else {
                    failed(h.ref, "version " + h.version + " of its history", h.keyId);
                    tx.bindHistory(h.id, h.keyId, null);
                }
                changed++;
            }
        }
        if (changed > 0) tx.notifyGeneration(raise(tx, head, head.mocksAllowed(), new HashSet<>()));
        return changed;
    }

    /** The WARNING of a history row bound that is no activation of an object: its tag is cleared, its key id kept. */
    private void cleared(ConfigRows.History h) {
        String row = h.ref == null ? "row " + h.id + " of the history, which names no object," : "row " + h.id + " of the history of " + h.ref
                + ", a " + h.change + ",";
        warn.accept("the " + row + " holds a binding under the key " + HEX.formatHex(h.keyId) + ", which only an activation of an object holds:"
                + " its tag is cleared");
    }

    private void failed(Ref ref, String what, byte[] keyId) {
        warn.accept("the binding of " + what + " of " + ref + " under the key " + HEX.formatHex(keyId)
                + " does not verify: it stays refused; save and activate it again");
    }

    // ---------------------------------------------------------------------------------------------------------------- the checks

    /** The body of a connection's save, its shape checked: format 1 {@code {adapter, values, mock?}}. */
    private JsonObject connectionBody(String adapterName, Map<String, Object> values, Optional<Change.Mock> mock) {
        if (adapterName == null || values == null || mock == null) throw badRequest("a save states the adapter, the values and the mock");
        if (!Jcs.wellFormed(adapterName)) throw invalid("adapter", "a text holds no unpaired surrogate");
        Adapter adapter = adapter(adapterName);
        Settings form = adapter.forms().connection();
        if (values.size() > MAX_FIELDS) {
            throw new ConfigRefusal(413, RefusalCode.TOO_LARGE, "a connection holds at most " + MAX_FIELDS + " fields",
                    new JsonObject().put("max", MAX_FIELDS));
        }
        Map<String, Object> kept = new LinkedHashMap<>();
        List<String> hosts = List.of();
        for (Map.Entry<String, Object> e : new TreeMap<>(values).entrySet()) {
            String field = e.getKey();
            Object value = e.getValue();
            if (!Jcs.wellFormed(field)) throw invalid("values", "a field's name holds no unpaired surrogate");
            if (value == null) continue;
            if (field.equals(ALLOWED_HOSTS)) {
                hosts = allowedHosts(adapter, value);
                kept.put(field, hosts);
                continue;
            }
            if (!(value instanceof String || value instanceof Boolean || value instanceof Number)) {
                throw invalid("values." + field, "a value is a text, a whole number or a boolean");
            }
            if (value instanceof Number n) value = Jcs.whole(n).orElseThrow(() -> invalid("values." + field, "a number is a whole number within ±2^53"));
            if (value instanceof String s) {
                if (s.indexOf('\0') >= 0) throw invalid("values." + field, "a text holds no U+0000");
                if (!Jcs.wellFormed(s)) throw invalid("values." + field, "a text holds no unpaired surrogate");
                boolean secret = form.secrets().contains(field);
                if (secret) secretReference("values." + field, s);
                else if (s.contains(REFERENCE)) throw invalid("values." + field, "only a secret field holds secret://");
                if (hasUserInfo(s)) throw invalid("values." + field, "a URL holds no user information");
            } else if (form.secrets().contains(field)) {
                throw invalid("values." + field, "a secret field holds a reference secret://<name>");
            }
            kept.put(field, value);
        }
        Map<String, Object> checked = new LinkedHashMap<>(kept);
        checked.remove(ALLOWED_HOSTS);
        boolean connects = false;
        for (Direction d : Direction.values()) {
            if (!adapter.forms().connects(d)) continue;
            connects = true;
            for (Settings.Problem p : form.check(checked, d)) {
                if (SHAPE_CODES.contains(p.code())) throw invalid("values." + field(p.path()), p.message(), PhraseWire.problem(p, adapterName, "connection", this::forms));
            }
        }
        if (!connects) throw invalid("adapter", "the adapter " + adapterName + " reaches no connection");
        try {
            Servers.of(form, checked, hosts, adapter.addressSchemes());
        } catch (Servers.Invalid refused) {
            throw invalid(refused.field().equals(ALLOWED_HOSTS) ? "values." + ALLOWED_HOSTS : "values." + refused.field(), refused.getMessage());
        }
        JsonObject body = new JsonObject().put("adapter", adapterName).put("values", new JsonObject(kept));
        mock.ifPresent(m -> body.put("mock", mock(m)));
        return sized(body);
    }

    /** The body of a system's save: {@code {instanceName}}, 1 to 128 printable characters. */
    private static JsonObject systemBody(String instanceName) {
        if (instanceName == null) throw badRequest("a system's save states its instance name");
        int length = instanceName.codePointCount(0, instanceName.length());
        if (length < 1 || length > MAX_INSTANCE_NAME || !Jcs.wellFormed(instanceName)
                || instanceName.codePoints().anyMatch(c -> Character.isISOControl(c) || !Character.isDefined(c)) || instanceName.isBlank()) {
            throw invalid("instanceName", "an instance name is 1 to " + MAX_INSTANCE_NAME + " printable characters");
        }
        return new JsonObject().put("instanceName", instanceName);
    }

    private static JsonObject mock(Change.Mock m) {
        if (!"echo".equals(m.reply()) && !"empty".equals(m.reply())) throw invalid("mock.reply", "a mock replies echo or empty");
        JsonObject mock = new JsonObject().put("reply", m.reply());
        if (m.delay() == null || m.fail() == null) throw badRequest("a mock states its delay and its failure, each optional");
        if (m.delay().isPresent()) {
            var matched = DELAY.matcher(m.delay().get());
            if (!matched.matches()) throw invalid("mock.delay", "a delay is <n>ms or <n>s");
            long n = Long.parseLong(matched.group(1));
            Duration delay = matched.group(2).equals("ms") ? Duration.ofMillis(n) : Duration.ofSeconds(n);
            if (delay.compareTo(Duration.ofSeconds(60)) > 0) throw invalid("mock.delay", "a delay is at most 60 s");
            mock.put("delay", m.delay().get());
        }
        if (m.fail().isPresent()) {
            if (!m.fail().get().equals("retryable") && !m.fail().get().equals("invalid")) throw invalid("mock.fail", "a mock fails retryable or invalid");
            mock.put("fail", m.fail().get());
        }
        return mock;
    }

    private static JsonObject sized(JsonObject body) {
        if (Jcs.bytes(body).length > MAX_BODY_BYTES) {
            throw new ConfigRefusal(413, RefusalCode.TOO_LARGE, "a body takes at most " + MAX_BODY_BYTES + " bytes as canonical JSON",
                    new JsonObject().put("max", MAX_BODY_BYTES));
        }
        return body;
    }

    private static List<String> allowedHosts(Adapter adapter, Object value) {
        if (adapter.addressSchemes().isEmpty()) throw invalid("values." + ALLOWED_HOSTS, "the adapter has no address field, so it takes no allowed hosts");
        List<?> list = value instanceof JsonArray a ? a.getList() : value instanceof List<?> l ? l : null;
        if (list == null || list.size() > MAX_ALLOWED_HOSTS || !list.stream().allMatch(String.class::isInstance)) {
            throw invalid("values." + ALLOWED_HOSTS, "allowed hosts are a list of at most " + MAX_ALLOWED_HOSTS + " hosts");
        }
        for (Object host : list) {
            if (((String) host).contains(REFERENCE)) throw invalid("values." + ALLOWED_HOSTS, "only a secret field holds secret://");
            if (((String) host).indexOf('\0') >= 0) throw invalid("values." + ALLOWED_HOSTS, "a text holds no U+0000");
            if (!Jcs.wellFormed((String) host)) throw invalid("values." + ALLOWED_HOSTS, "a text holds no unpaired surrogate");
        }
        return list.stream().map(String.class::cast).toList();
    }

    private static void secretReference(String field, String value) {
        if (!value.startsWith(REFERENCE)) throw invalid(field, "a secret field holds a reference secret://<name>");
        String name = value.substring(REFERENCE.length());
        if (!SECRET_NAME.matcher(name).matches()) throw invalid(field, "a secret's name is [a-z0-9][a-z0-9._-]*, at most 128 characters");
        if (name.startsWith(SecretStore.RESERVED)) {
            throw new ConfigRefusal(422, RefusalCode.RESERVED, field + ": names under " + SecretStore.RESERVED + " belong to the platform",
                    new JsonObject().put("field", field).put("name", name));
        }
    }

    private static boolean hasUserInfo(String text) {
        try {
            URI uri = new URI(text);
            return uri.isAbsolute() && uri.getRawAuthority() != null && uri.getRawAuthority().contains("@");
        } catch (URISyntaxException notAUri) {
            return false;
        }
    }

    private static String field(String pointer) {
        return pointer.startsWith("/") ? pointer.substring(1).replace("~1", "/").replace("~0", "~") : pointer;
    }

    private Adapter adapter(String name) {
        return adapters.apply(name).orElseThrow(() -> new ConfigRefusal(422, RefusalCode.INVALID, "the adapter " + name
                + " is not known to the node", new JsonObject().put("field", "adapter").put("adapter", name)));
    }

    /**
     * {@code json} with the step of use {@code u}: its {@code path} ({@code from} for the sender), its {@code labels} (null when
     * no step labels document has an entry for it) and, as {@code step}, the labels' texts joined by {@code /}, else the path.
     */
    private static JsonObject step(JsonObject json, ConfigRows.Use u) {
        return json.put("step", u.labels() == null ? u.step() : StepChains.name(u.labels())).put("path", u.step()).put("labels", u.labels());
    }

    /**
     * Refuses with 409 {@code adapter-differs} when a recorded use of the connection, in {@code e}, names another adapter for it: a
     * deployed flow's, or a retiring flow's until its drain ends.
     */
    private static void adapterDiffers(Evaluation e, Ref ref, String adapter) {
        for (ConfigRows.Use u : e.uses()) {
            if (u.adapter().equals(adapter)) continue;
            // a use the deploy wrote no labels for, as one recorded before them, names its step as it was recorded
            String step = u.step().equals(AdapterUse.SENDER) ? AdapterUse.SENDER
                    : "step '" + (u.labels() == null ? u.step() : StepChains.label(u.labels())) + "'";
            throw new ConfigRefusal(409, RefusalCode.ADAPTER_DIFFERS, ref + " takes the adapter " + adapter + ", but the flow " + u.flow() + " "
                    + step + " uses it with the adapter " + u.adapter(), values(ref).put("adapter", adapter).put("deployed", u.adapter()));
        }
    }

    /**
     * The lines of what the values lack, for each direction the adapter connects: the form's problems, a secret not set and a
     * secret of a kind its field does not take; an empty list for a direction that is complete. Never a value. A direction's
     * lines follow the order the form declares its fields in; the lines of keys no field has and of groups come last.
     */
    private static Map<Direction, List<JsonObject>> lines(Adapter adapter, Body body, Map<String, Secret.Kind> kinds) {
        Settings form = adapter.forms().connection();
        Map<String, Object> checked = new LinkedHashMap<>(body.values());
        checked.remove(ALLOWED_HOSTS);
        Map<String, Set<Direction>> serves = directions(form);
        List<String> declared = List.copyOf(serves.keySet());
        Comparator<JsonObject> byField = Comparator.comparingInt(l -> {
            int at = declared.indexOf(l.getString("field"));
            return at < 0 ? declared.size() : at;
        });
        Map<Direction, List<JsonObject>> lines = new java.util.EnumMap<>(Direction.class);
        for (Direction d : Direction.values()) {
            if (!adapter.forms().connects(d)) continue;
            String direction = d.name().toLowerCase(java.util.Locale.ROOT);
            List<JsonObject> of = new ArrayList<>();
            for (Settings.Problem p : form.check(checked, d)) {
                if (p.code().equals(Settings.Problem.DIRECTION)) continue;
                JsonObject line = PhraseWire.problem(p, body.adapter(), "connection", scheme -> scheme.equals(body.adapter()) ? adapter.forms() : null);
                line.remove("path");
                of.add(line.put("field", field(p.path())).put("direction", direction));
            }
            for (String field : form.secrets()) {
                if (!(checked.get(field) instanceof String s) || !s.startsWith(REFERENCE) || !serves.getOrDefault(field, Set.of()).contains(d)) continue;
                Secret.Kind kind = kinds.get(s.substring(REFERENCE.length()));
                if (kind == null) of.add(new JsonObject().put("field", field).put("code", "not-set").put("direction", direction));
                else if (!form.kinds(field).contains(kind)) of.add(new JsonObject().put("field", field).put("code", "kind").put("direction", direction));
            }
            of.sort(byField);
            lines.put(d, of);
        }
        return lines;
    }

    /** The directions each field of {@code form} serves, as its description gives them, in the order the form declares its fields. */
    private static Map<String, Set<Direction>> directions(Settings form) {
        Map<String, Set<Direction>> serves = new LinkedHashMap<>();
        Object fields = form.toJson().get("fields");
        if (!(fields instanceof List<?> list)) return serves;
        for (Object f : list) {
            Map<?, ?> field = (Map<?, ?>) f;
            Set<Direction> ds = EnumSet.noneOf(Direction.class);
            for (Object d : (List<?>) field.get("directions")) ds.add("in".equals(d) ? Direction.IN : Direction.OUT);
            serves.put((String) field.get("name"), ds);
        }
        return serves;
    }

    /** The names the secret fields of a draft name, with the kinds each takes; none for a mocked connection or a removal (null). */
    private Map<String, Set<Secret.Kind>> secretUses(JsonObject draft) {
        if (member(draft, "mock", JsonObject.class) != null || member(draft, "adapter", String.class) == null) return Map.of();
        Body body = Body.of(draft);
        Optional<Adapter> adapter = adapters.apply(body.adapter());
        if (adapter.isEmpty()) return Map.of();
        Settings form = adapter.get().forms().connection();
        Map<String, Set<Secret.Kind>> uses = new TreeMap<>();
        for (String field : form.secrets()) {
            if (!(body.values().get(field) instanceof String s) || !s.startsWith(REFERENCE)) continue;
            Set<Secret.Kind> takes = EnumSet.copyOf(form.kinds(field));
            uses.merge(s.substring(REFERENCE.length()), takes, (a, b) -> {
                Set<Secret.Kind> both = EnumSet.copyOf(a);
                both.retainAll(b);
                return both.isEmpty() ? a : both;
            });
        }
        return uses;
    }

    // ---------------------------------------------------------------------------------------------------------------- consent

    /** What {@code body} sends, as {@link Servers} computes it: nothing for a mocked or removed connection, or a system. */
    private Sends sendsOf(Adapter adapter, Body body, String what) {
        if (body.mock() != null) return new Sends(new TreeSet<>(), new TreeSet<>());
        try {
            return Servers.of(adapter.forms().connection(), body.values(), body.allowedHosts().stream().map(String.class::cast).toList(),
                    adapter.addressSchemes());
        } catch (Servers.Invalid refused) {
            throw invalid("values." + refused.field(), "the " + what + "'s " + refused.getMessage());
        }
    }

    /** The pairs {@code body} of {@code ref} sends, empty when it sends none, is a removal (null) or cannot be read as a connection's body. */
    private SortedSet<Send> pairs(Ref ref, JsonObject body) {
        if (ref.kind() != Ref.Kind.CONNECTION || member(body, "adapter", String.class) == null) return new TreeSet<>();
        Body b = Body.of(body);
        Optional<Adapter> adapter = adapters.apply(b.adapter());
        if (adapter.isEmpty()) return new TreeSet<>();
        try {
            return new TreeSet<>(sendsOf(adapter.get(), b, "body").pairs());
        } catch (ConfigRefusal unreadable) {
            return new TreeSet<>();
        }
    }

    /**
     * Every pair that a verified version of the connection sent: the version in force when {@code inForceVerifies}, and each
     * kept activation of its history that verifies.
     */
    private Set<Send> consented(ConfigRows.ObjectRow r, boolean inForceVerifies, List<ConfigRows.History> kept) {
        Set<Send> consented = new HashSet<>();
        if (inForceVerifies) consented.addAll(pairs(r.ref, bodyOf(r)));
        for (ConfigRows.History h : kept) if (verifies(h)) consented.addAll(pairs(h.ref, body(h.ref, h.format, h.body)));
        return consented;
    }

    /**
     * Whether the row's draft waits for {@code needs}, as its evaluation {@code e} has it: any draft for its activation, one whose
     * consent is not given for its consent.
     */
    private static boolean waits(ConfigRows.ObjectRow r, Evaluation e, Needs needs) {
        return r.draft != null && (needs == Needs.ACTIVATION || e.needed().isPresent() && !e.consentGiven());
    }

    // ---------------------------------------------------------------------------------------------------------------- binding

    /** The array a body in force is bound over. */
    static List<Object> bodyArray(Ref ref, Long incarnation, Integer version, Long activation, Integer format, JsonObject body) {
        List<Object> array = new ArrayList<>();
        array.add("rail8 config v1");
        array.add(ref.kind().id());
        array.add(ref.key());
        array.add(decimal(incarnation));
        array.add(decimal(version));
        array.add(decimal(activation));
        array.add(decimal(format));
        array.add(body);
        return array;
    }

    /** The array a consent is bound over. */
    private static List<Object> consentArray(ConfigRows.ObjectRow r, String digest) {
        List<Object> array = new ArrayList<>();
        array.add("rail8 consent v1");
        array.add(r.ref.kind().id());
        array.add(r.ref.key());
        array.add(decimal(r.incarnation));
        array.add(decimal(r.draftId));
        array.add(decimal(r.activation));
        array.add(digest);
        return array;
    }

    private static String decimal(Number n) {
        return n == null ? null : n.toString();
    }

    /** Whether the body in force of {@code r} is bound, its text is a removal or read, and its tag verifies. */
    private boolean verifies(ConfigRows.ObjectRow r) {
        if (r.version == 0 || r.keyId == null || r.tag == null) return false;
        Optional<byte[]> bytes = boundBytes(r.ref, r.incarnation, r.version, r.activation, r.format, r.body);
        return bytes.isPresent() && secrets.verify(new SecretStore.Binding(r.keyId, r.tag), bytes.get());
    }

    private boolean verifies(ConfigRows.History h) {
        if (h.keyId == null || h.tag == null || h.incarnation == null || h.activation == null || h.version == null) return false;
        Optional<byte[]> bytes = boundBytes(h.ref, h.incarnation, h.version, h.activation, h.format, h.body);
        return bytes.isPresent() && secrets.verify(new SecretStore.Binding(h.keyId, h.tag), bytes.get());
    }

    /** The bytes the binding of a body stored as {@code text} is over; empty when the text is not read. */
    private static Optional<byte[]> boundBytes(Ref ref, Long incarnation, Integer version, Long activation, Integer format, String text) {
        if (text == null) return Optional.of(Jcs.bytes(bodyArray(ref, incarnation, version, activation, format, null)));
        return stored(text).map(body -> Jcs.bytes(bodyArray(ref, incarnation, version, activation, format, body)));
    }

    private boolean consentVerifies(ConfigRows.ObjectRow r) {
        if (r.consent == null || r.consentKeyId == null || r.consentTag == null) return false;
        return secrets.verify(new SecretStore.Binding(r.consentKeyId, r.consentTag), Jcs.bytes(consentArray(r, HEX.formatHex(r.consent))));
    }

    private SecretStore.Binder binder(ConfigRows.Tx tx) {
        return secrets.binder(tx.connection()).await();
    }

    private static SecretStore.Binding bind(SecretStore.Binder binder, byte[] bytes) {
        try {
            return binder.bind(bytes);
        } catch (SecretRefused refused) {
            throw new ConfigRefusal(refused.status(), RefusalCode.KEYS_DIFFER, refused.getMessage(), refused.values());
        }
    }

    // ---------------------------------------------------------------------------------------------------------------- tokens

    /** The {@code run} token of {@code r}: its incarnation and run counter in hex. */
    static String run(ConfigRows.ObjectRow r) {
        return Long.toHexString(r.incarnation) + "." + Integer.toHexString(r.run);
    }

    /**
     * The one evaluation of the locked {@code row} a write decides from; 412 {@code changed}, answering that evaluation's object,
     * when {@code expect} is not its {@code etag}.
     */
    private Evaluation expect(ConfigRows.Tx tx, Ref ref, Optional<ConfigRows.ObjectRow> row, String expect) {
        Evaluation now = evaluate(tx, ref, row);
        if (!now.view().etag().equals(expect)) throw changed(ref, now.view(), ref + " changed since it was read");
        return now;
    }

    /** A 412 answering the object as {@code row} holds it now. */
    private ConfigRefusal changed(ConfigRows.Tx tx, Ref ref, Optional<ConfigRows.ObjectRow> row, String text) {
        return changed(ref, evaluate(tx, ref, row).view(), text);
    }

    private static ConfigRefusal changed(Ref ref, ObjectView now, String text) {
        return new ConfigRefusal(412, RefusalCode.CHANGED, text, values(ref), new JsonObject(), now);
    }

    // ---------------------------------------------------------------------------------------------------------------- views

    /**
     * One evaluation of an object: its answer, and the values a write decides with, all from one state of the database.
     *
     * @param view            the answer
     * @param deployed        whether a recorded use names the key: the connection, or one of the system's connections
     * @param deployedAdapter the adapter the recorded uses of a connection name, the first in {@code USE_ORDER}; empty when none does
     * @param uses            the recorded uses of the connection, or of every connection of the system, deployed and retiring
     *                        flows' alike, in the order of {@code USE_ORDER}
     * @param kept            the object's activation rows of the history, newest first
     * @param inForceVerifies whether the version in force is bound and its tag verifies
     * @param needed          the pairs a connection's draft needs consent for, with their digest; empty when it needs none
     * @param consentGiven    whether the row holds a consent to exactly those pairs that verifies
     * @param lines           the lines of what a connection's draft lacks, by direction, for the draft's own adapter; empty when
     *                        the draft is a removal, a mock, refused, of an adapter the node does not hold, or no draft waits
     * @param reading         the reading of the draft; empty when no draft is stored
     */
    private record Evaluation(ObjectView view, boolean deployed, Optional<String> deployedAdapter, List<ConfigRows.Use> uses,
                              List<ConfigRows.History> kept, boolean inForceVerifies, Optional<Needed> needed, boolean consentGiven,
                              Map<Direction, List<JsonObject>> lines, Optional<Reading> reading) { }

    private Evaluation evaluate(ConfigRows.Tx tx, Ref ref, Optional<ConfigRows.ObjectRow> row) {
        return evaluate(tx, ref, row, tx.nodes());
    }

    /**
     * The object as the screen shows it: what is in force and the draft, each with its values or instance name; for a draft its
     * changes against the version in force, and for a connection's draft what an activation would refuse ({@code problems}) and
     * the consent it needs; for a refused draft only its refusal, and none of its values; the stop; the secrets the values name;
     * whether each live node of {@code nodes} holds the version in force; the deployed uses with their digest; and the adapter's
     * connection form. Never a secret's value. What it says of a draft is computed for the draft's own adapter; {@code adapter}
     * and {@code form} are those of the version in force, else of a draft that is not refused, else of the recorded uses. Every
     * member is a function of the stored state and the adapters the node holds: besides the row, it reads the head, the recorded
     * uses and the kept versions by one call of {@link ConfigRows.Tx#inputs}, and
     * the kinds of the secrets the draft names from the secret store.
     */
    private Evaluation evaluate(ConfigRows.Tx tx, Ref ref, Optional<ConfigRows.ObjectRow> row, List<NodeReport> nodes) {
        ConfigRows.Inputs in = tx.inputs(ref);
        Overview overview = new Overview(in.head().generation(), in.head().stamp(), in.head().mocksAllowed(), nodes);
        boolean connection = ref.kind() == Ref.Kind.CONNECTION;
        List<ConfigRows.Use> uses = new ArrayList<>(in.uses());
        uses.sort(USE_ORDER);
        boolean deployed = !uses.isEmpty();
        Optional<String> deployedAdapter = connection ? uses.stream().map(ConfigRows.Use::adapter).findFirst() : Optional.empty();
        boolean inForceVerifies = row.map(this::verifies).orElse(false);
        Optional<Needed> needed = Optional.empty();
        boolean consentGiven = false;
        Map<Direction, List<JsonObject>> lines = Map.of();
        Optional<Adapter> draftAdapter = Optional.empty();
        Optional<Reading> reading = row.flatMap(this::reading);
        boolean good = reading.isPresent() && reading.get().good();
        JsonObject draft = good ? reading.get().body() : null;
        if (good) {
            ConfigRows.ObjectRow r = row.get();
            draftAdapter = Optional.ofNullable(member(draft, "adapter", String.class)).flatMap(adapters);
            if (connection) {
                needed = Servers.needs(new Sends(new TreeSet<>(), pairs(ref, draft)), consented(r, inForceVerifies, in.kept()));
                consentGiven = needed.isPresent() && r.consent != null && needed.get().hex().equals(HEX.formatHex(r.consent)) && consentVerifies(r);
                if (draft != null && draftAdapter.isPresent() && Body.of(draft).mock() == null) {
                    lines = lines(draftAdapter.get(), Body.of(draft), tx.kinds(secretUses(draft).keySet()));
                }
            }
        }
        JsonObject json = new JsonObject().put("kind", ref.kind().id()).put("key", ref.key());
        json.put("name", row.map(r -> r.name).orElse(null)).put("description", row.map(r -> r.description).orElse(null));
        if (ref.kind() == Ref.Kind.SYSTEM) {
            String partner = row.map(r -> r.partner).orElse(null);
            json.put("party", partner == null ? null : new JsonObject().put("key", partner).put("name", partnerName(tx, partner)));
        }
        if (connection) {
            json.put("system", ref.key().substring(0, ref.key().lastIndexOf('/')));
            deployedAdapter.ifPresent(a -> json.put("deployedAdapter", a));
        }
        json.put("deployed", deployed);
        Optional<String> adapterName = connection ? row.flatMap(r -> Optional.ofNullable(bodyOf(r)).or(() -> Optional.ofNullable(draft)))
                .flatMap(b -> Optional.ofNullable(member(b, "adapter", String.class))).or(() -> deployedAdapter) : Optional.empty();
        adapterName.ifPresent(a -> json.put("adapter", a));
        Optional<Adapter> adapter = adapterName.flatMap(adapters);
        if (row.isEmpty()) {
            json.putNull("incarnation").put("revision", "0").put("version", 0).putNull("activation").putNull("inForce").putNull("draft");
            if (connection) json.putNull("run").putNull("stopped").put("secrets", new JsonArray());
        } else {
            ConfigRows.ObjectRow r = row.get();
            json.put("incarnation", decimal(r.incarnation)).put("revision", decimal(r.revision)).put("version", r.version)
                    .put("activation", decimal(r.activation));
            json.put("inForce", r.version == 0 ? null : inForceView(r, inForceVerifies, in.kept()));
            json.put("draft", reading.isEmpty() ? null : draftView(r, reading.get(), draftAdapter, lines, needed, consentGiven));
            if (connection) {
                json.put("run", run(r));
                json.put("stopped", r.stoppedAt == null ? null : new JsonObject().put("at", r.stoppedAt.toString()).put("by", r.stoppedBy));
                json.put("secrets", good ? secretsView(draftAdapter, draft) : secretsView(adapter, bodyOf(r)));
            }
        }
        JsonArray nodeViews = new JsonArray();
        for (NodeReport n : overview.nodes()) {
            String holds = overview.holds(n, ref);
            JsonObject node = new JsonObject().put("node", n.node()).put("holds", holds);
            if (!holds.equals("yes")) {
                n.generation().ifPresent(g -> node.put("generation", g));
                n.readAt().ifPresent(at -> node.put("readAt", at.toString()));
            }
            nodeViews.add(node);
        }
        json.put("nodes", nodeViews);
        JsonArray flows = new JsonArray();
        for (ConfigRows.Use u : uses.subList(0, Math.min(uses.size(), MAX_PAGE))) {
            JsonObject use = step(new JsonObject().put("flow", u.flow()), u).put("direction", u.direction());
            if (connection) use.put("address", u.address());
            else use.put("connection", u.connection());
            flows.add(use);
        }
        json.put("usedBy", new JsonObject().put("digest", usesDigest(uses)).put("count", uses.size()).put("flows", flows));
        if (connection) json.put("form", adapter.map(a -> new JsonObject(a.forms().connection().toJson())).orElse(null));
        ObjectView view = new ObjectView(json);
        evaluated.accept(tx, view);
        return new Evaluation(view, deployed, deployedAdapter, List.copyOf(uses), in.kept(), inForceVerifies, needed, consentGiven, lines, reading);
    }


    /**
     * The version in force as the screen shows it: a connection's adapter, values and mock, or a system's instance name, with
     * the generation its activation raised as {@code kept} holds it. A body with no member here shows its binding alone.
     */
    private JsonObject inForceView(ConfigRows.ObjectRow r, boolean verifies, List<ConfigRows.History> kept) {
        JsonObject inForce = new JsonObject().put("version", r.version).put("removed", r.body == null);
        JsonObject body = bodyOf(r);
        if (body != null) bodyView(r.ref, body, inForce);
        Optional<ConfigRows.History> made = kept.stream().filter(h -> h.version != null && h.version == r.version).findFirst();
        inForce.put("activatedAt", r.activatedAt.toString()).put("activatedBy", r.activatedBy)
                .put("generation", made.map(h -> h.generation).map(ConfigObjects::decimal).orElse(null))
                .put("binding", verifies ? "ok" : "fails");
        if (r.keyId != null) inForce.put("keyId", HEX.formatHex(r.keyId));
        return inForce;
    }

    /**
     * The draft as the screen shows it, with its changes, and for a connection the problems an activation would have
     * ({@code lines}), its consent ({@code needed}, {@code given}), and whether it holds a consent a withdrawal would drop
     * ({@code canWithdraw}), whether or not that consent binds. A refused draft shows its id, when and by whom it was saved, its
     * refusal's code and field, and for a connection {@code canWithdraw}: nothing of its values.
     */
    private JsonObject draftView(ConfigRows.ObjectRow r, Reading reading, Optional<Adapter> adapter, Map<Direction, List<JsonObject>> lines,
                                 Optional<Needed> needed, boolean given) {
        boolean removed = reading.removal();
        JsonObject draft = new JsonObject().put("id", decimal(r.draftId)).put("removed", removed);
        if (!reading.good()) {
            draft.put("savedAt", r.draftAt.toString()).put("savedBy", r.draftBy).put("refused", new JsonObject()
                    .put("code", reading.refused().code()).put("field", reading.refused().values().getString("field")));
            if (r.ref.kind() == Ref.Kind.CONNECTION) draft.put("canWithdraw", r.consent != null);
            return draft;
        }
        if (!removed) bodyView(r.ref, reading.body(), draft);
        draft.put("savedAt", r.draftAt.toString()).put("savedBy", r.draftBy).put("refused", null)
                .put("changes", diff(inForceBody(r), side(reading)));
        if (r.ref.kind() != Ref.Kind.CONNECTION) return draft;
        JsonArray problems = new JsonArray();
        if (!removed && member(reading.body(), "mock", JsonObject.class) == null && adapter.isPresent()) lines.values().forEach(l -> l.forEach(problems::add));
        draft.put("problems", problems);
        draft.put("sends", sends(pairs(r.ref, reading.body())));
        draft.put("canWithdraw", r.consent != null);
        draft.put("consent", needed.map(n -> new JsonObject().put("digest", n.hex()).put("sends", sends(n.pairs()))
                .put("given", given ? new JsonObject().put("at", r.consentAt.toString()).put("by", r.consentBy) : null)).orElse(null));
        return draft;
    }

    /** Puts a body's fields into {@code into}: a connection's adapter, values and mock, or a system's instance name; a party's none. */
    private static void bodyView(Ref ref, JsonObject body, JsonObject into) {
        if (ref.kind() == Ref.Kind.PARTY) return;
        if (ref.kind() == Ref.Kind.SYSTEM) {
            into.put("instanceName", member(body, "instanceName", String.class));
            return;
        }
        into.put("adapter", member(body, "adapter", String.class)).put("values", member(body, "values", JsonObject.class))
                .put("mock", member(body, "mock", JsonObject.class));
    }

    /** The secrets {@code body}'s secret fields name, each with its field and the kinds the field takes, in the form's order; never a value. */
    private static JsonArray secretsView(Optional<Adapter> adapter, JsonObject body) {
        JsonArray secrets = new JsonArray();
        if (adapter.isEmpty() || body == null || !(body.getValue("values") instanceof JsonObject values)) return secrets;
        Settings form = adapter.get().forms().connection();
        for (String field : form.secrets()) {
            if (!(values.getValue(field) instanceof String s) || !s.startsWith(REFERENCE)) continue;
            JsonArray kinds = new JsonArray();
            form.kinds(field).forEach(k -> kinds.add(k.id()));
            secrets.add(new JsonObject().put("field", field).put("name", s.substring(REFERENCE.length())).put("kinds", kinds));
        }
        return secrets;
    }

    private static JsonArray sends(Set<Send> pairs) {
        JsonArray array = new JsonArray();
        for (Send p : pairs) array.add(new JsonObject().put("secret", p.secret()).put("server", p.server()));
        return array;
    }

    private static HistoryRow historyRow(ConfigRows.History h) {
        JsonObject json = new JsonObject().put("id", Long.toString(h.id)).put("at", h.at.toString()).put("actor", h.actor).put("via", h.via)
                .put("change", h.change).put("revision", h.revision).put("diff", h.diff.copy());
        if (h.generation != null) json.put("generation", h.generation);
        if (h.version != null) json.put("version", h.version);
        if (h.note != null) json.put("note", h.note);
        return new HistoryRow(json);
    }

    private static HistoryRow act(ConfigRows.SecretAct a) {
        return new HistoryRow(new JsonObject().put("at", a.at().toString()).put("actor", a.actor()).put("change", a.action()).put("secret", a.name()));
    }

    /** The names a body's values name as {@code secret://<name>}. */
    private static Set<String> secretNames(JsonObject body) {
        Set<String> names = new TreeSet<>();
        if (body == null || !(body.getValue("values") instanceof JsonObject values)) return names;
        for (Map.Entry<String, Object> e : values) {
            if (e.getValue() instanceof String s && s.startsWith(REFERENCE)) names.add(s.substring(REFERENCE.length()));
        }
        return names;
    }

    // ---------------------------------------------------------------------------------------------------------------- rows

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** A new random id: non-zero, and held by no row nor drawn before in this write. */
    private long draw(ConfigRows.Tx tx, Set<Long> drawn) {
        while (true) {
            long id = random.nextLong();
            if (id != 0 && !drawn.contains(id) && !tx.used(id)) {
                drawn.add(id);
                return id;
            }
        }
    }

    /** Raises the generation with a new stamp and writes the switch of mocks; answers the new generation. */
    private long raise(ConfigRows.Tx tx, ConfigRows.Head head, boolean mocksAllowed, Set<Long> drawn) {
        long stamp;
        do {
            stamp = random.nextLong();
        } while (stamp == 0 || stamp == head.stamp());
        long generation = head.generation() + 1;
        tx.head(new ConfigRows.Head(generation, stamp, mocksAllowed));
        return generation;
    }

    /** Writes the history row of a change of {@code r} and trims the object's history to its limit. */
    private ConfigRows.History history(ConfigRows.Tx tx, ConfigRows.ObjectRow r, Author author, Instant at, String change, JsonArray diff,
                                              String note, Long generation) {
        ConfigRows.History h = new ConfigRows.History();
        h.ref = r.ref;
        h.at = at;
        h.actor = author.name();
        h.userId = author.userId();
        h.via = author.via();
        h.credential = author.credential();
        h.change = change;
        h.revision = r.revision;
        h.diff = diff;
        h.note = note;
        h.generation = generation;
        if (change.equals("activate")) {
            h.version = r.version;
            h.format = r.format;
            h.body = r.body;
            h.incarnation = r.incarnation;
            h.activation = r.activation;
            h.keyId = r.keyId;
            h.tag = r.tag;
        }
        h.id = tx.add(h);
        tx.trim(r.ref, limits.history(), limits.keptActivations());
        return h;
    }

    /** The version in force as a side of a diff: empty before the first, a removal, or its body; null when its body has no member here. */
    private JsonObject inForceBody(ConfigRows.ObjectRow r) {
        if (r.version == 0 || r.body == null) return r.version == 0 ? new JsonObject() : new JsonObject().put("removed", true);
        return bodyOf(r);
    }

    /**
     * Whether {@code body}, or a removal when it is null, is the version in force of {@code r}: nothing is before the first
     * version, so a removal of a row never activated is a draft of its own, and otherwise only a version in force that
     * {@code verifies} is equal to anything.
     */
    private boolean sameAsInForce(ConfigRows.ObjectRow r, boolean verifies, JsonObject body) {
        if (r.version == 0) return false;
        if (!verifies) return false;
        if (body == null) return r.body == null;
        JsonObject inForce = bodyOf(r);
        return inForce != null && Jcs.write(inForce).equals(Jcs.write(body));
    }

    /**
     * The fields that differ between two bodies, each {@code {field, from, to}}: a connection's values one by one. Empty when a
     * side is null: a refused draft, or a body with no member here, is compared with nothing.
     */
    static JsonArray diff(JsonObject from, JsonObject to) {
        if (from == null || to == null) return new JsonArray();
        Map<String, Object> a = flat(from);
        Map<String, Object> b = flat(to);
        TreeSet<String> fields = new TreeSet<>(a.keySet());
        fields.addAll(b.keySet());
        JsonArray diff = new JsonArray();
        for (String f : fields) {
            Object x = a.get(f);
            Object y = b.get(f);
            if (!Jcs.write(x).equals(Jcs.write(y))) diff.add(new JsonObject().put("field", f).put("from", x).put("to", y));
        }
        return diff;
    }

    private static Map<String, Object> flat(JsonObject body) {
        Map<String, Object> flat = new TreeMap<>();
        if (body == null) return flat;
        for (Map.Entry<String, Object> e : body) {
            if (e.getKey().equals("values") && e.getValue() instanceof JsonObject values) {
                for (Map.Entry<String, Object> v : values) flat.put("values." + v.getKey(), v.getValue());
            } else {
                flat.put(e.getKey(), e.getValue());
            }
        }
        return flat;
    }

    private static JsonObject withRemote(Actor actor, JsonObject detail) {
        return detail.put("remote", actor.who().remote());
    }

    private static JsonObject values(Ref ref) {
        return new JsonObject().put("kind", ref.kind().id()).put("key", ref.key());
    }

    private static void requireExpect(String expect) {
        if (expect == null) throw badRequest("a write states the etag it saw as expect");
    }

    private static void connectionOnly(Ref ref, String what) {
        if (ref.kind() != Ref.Kind.CONNECTION) throw badRequest(what + " is a connection's");
    }

    private static ConfigRefusal badRequest(String text) {
        return new ConfigRefusal(400, RefusalCode.BAD_REQUEST, text, new JsonObject());
    }

    /**
     * Refuses a note of an activation or an import with 422 {@code invalid}, naming the field {@code note} in {@code values}: one
     * over {@value #MAX_NOTE} characters, with the most it holds, or one holding U+0000, which no text column takes.
     */
    private static void refuseNote(Optional<String> note, JsonObject values) {
        if (note.isEmpty()) return;
        if (note.get().length() > MAX_NOTE) {
            throw new ConfigRefusal(422, RefusalCode.INVALID, "a note holds at most " + MAX_NOTE + " characters",
                    values.put("field", "note").put("max", MAX_NOTE));
        }
        if (note.get().indexOf('\0') >= 0) throw new ConfigRefusal(422, RefusalCode.INVALID, "a note holds no U+0000", values.put("field", "note"));
    }

    private static ConfigRefusal invalid(String field, String text) {
        return new ConfigRefusal(422, RefusalCode.INVALID, field + ": " + text, new JsonObject().put("field", field));
    }

    /** A 422 {@code invalid} of {@code field} that one check {@code problem} refused, the problem as the wire carries it. */
    private ConfigRefusal invalid(String field, String text, JsonObject problem) {
        return new ConfigRefusal(422, RefusalCode.INVALID, field + ": " + text, new JsonObject().put("field", field),
                named(new JsonObject().put("problem", problem)), null);
    }

    /** {@code detail} with the {@code names} of the references in it, when it has any. */
    private JsonObject named(JsonObject detail) {
        JsonObject names = PhraseWire.names(detail, this::forms);
        return names.isEmpty() ? detail : detail.put("names", names);
    }

    /** The forms of the adapter {@code scheme}; null for one the node does not know. */
    private @Nullable Forms forms(String scheme) {
        return adapters.apply(scheme).map(Adapter::forms).orElse(null);
    }

    private static ConfigRefusal noDraft(Ref ref) {
        return new ConfigRefusal(409, RefusalCode.NO_DRAFT, ref + " has no draft", values(ref));
    }

    private static ConfigRefusal nothingToConsent(Ref ref, String why) {
        return new ConfigRefusal(409, RefusalCode.NOTHING_TO_CONSENT, ref + " " + why, values(ref));
    }

    private ConfigRefusal notFound(ConfigRows.Tx tx, Ref ref) {
        return new ConfigRefusal(404, RefusalCode.NOT_FOUND, "no configuration of " + ref + " is held", values(ref));
    }

    /** A connection's body of format 1, read as it is stored. */
    private record Body(String adapter, Map<String, Object> values, JsonObject mock) {

        static Body of(JsonObject body) {
            JsonObject values = Objects.requireNonNullElseGet(member(body, "values", JsonObject.class), JsonObject::new);
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : values) {
                Object value = e.getValue() instanceof JsonArray a ? a.getList() : e.getValue();
                map.put(e.getKey(), value);
            }
            return new Body(member(body, "adapter", String.class), map, member(body, "mock", JsonObject.class));
        }

        List<?> allowedHosts() {
            return values.get(ALLOWED_HOSTS) instanceof List<?> l ? l : List.of();
        }
    }

    @Override
    public String toString() {
        return "ConfigObjects[" + rows + "]";
    }
}
