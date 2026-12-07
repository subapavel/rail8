package dev.rail8.runtime.config;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * The configuration of an environment: per object of a kind and a key, one version in force, one draft with the secret
 * administrator's consent to it, a connection's stop, and a history. In Postgres ({@link ConfigObjects#postgres}), or in
 * memory in the tests; one contract suite for both. Every method blocks: it runs on a virtual thread, never on an event loop.
 *
 * <p>Every refusal is a {@link ConfigRefusal}. Every write runs in one transaction, which takes its locks in one order: the
 * names' locks of the secrets an activation names, the secret store's row for share (an activation, a consent, binding again),
 * {@code config_store} for update (an activation, a stop, a start, the switch of mocks, binding again, a save that creates a
 * row), then the object's row for update.
 *
 * @since 0.4
 */
public interface ConfigStore {

    /** The most objects a page of a list or a history holds. */
    int MAX_PAGE = 500;

    /**
     * The object as the screen shows it.
     *
     * @throws ConfigRefusal 404 {@code not-found}, answering the object as it is (a key no row holds, with its {@code etag}),
     *                       when no row holds the key and no recorded use names it (the connection, or one of the system's connections)
     */
    ObjectView read(Ref ref);

    /** A page of the objects of a kind, by key. */
    Page<ObjectView> list(Query query);

    /**
     * The labels of the objects {@code refs} that a row holds, removed ones included, with the label of each system's partner,
     * all read in one statement: what an answer that names many objects shows of them. A key no row holds has no label.
     */
    Map<Ref, Label> labels(Set<Ref> refs);

    /**
     * What a person reads of an object: its name and its description, a system's partner's label, and whether its removal is in
     * force, since a removed object keeps its last name.
     */
    record Label(Ref ref, String name, Optional<String> description, Optional<Label> partner, boolean removed) {
        public Label {
            Objects.requireNonNull(ref, "ref");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(partner, "partner");
        }
    }

    /** One write of the object {@code ref}; answers the object as it is after it. */
    ObjectView write(Actor actor, Ref ref, Change change);

    /**
     * Creates an object under a key the store picks from its name, a key no row holds or held: a partner with version 1 of its
     * body {@code {}} in force, a system or a connection with its first draft. Answers the object as a read shows it.
     *
     * @throws ConfigRefusal 409 {@code name-taken}; 409 {@code config-full}; 422 {@code invalid} naming the field, as a save does,
     *                       and {@code partner} or {@code system} when that object is not there or is removed
     */
    ObjectView create(Actor actor, Create create);

    /** What a create states: the object's name, its description, and the values its kind has. */
    sealed interface Create {

        /** The name of the object, 1 to 100 characters. */
        String name();

        /** The description of the object, when it has one. */
        Optional<String> description();

        /** A partner. */
        record Partner(String name, Optional<String> description) implements Create { }

        /** A system, under the partner of key {@code partner} or none, with its first instance name. */
        record System(String name, Optional<String> description, Optional<String> partner, String instanceName) implements Create { }

        /** A connection of the system of key {@code system}, with its first values, as a save states them. */
        record Connection(String system, String name, Optional<String> description, String adapter, Map<String, Object> values,
                          Optional<Change.Mock> mock) implements Create {
            public Connection {
                values = values == null ? null : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(values));
            }
        }
    }

    /** The switch of mocks, which has no key. */
    void writeMocks(Actor actor, Change.Mocks change);

    /** What a node that holds {@code held} lacks: the objects in force it does not hold as they are, and those gone. */
    State state(Held held);

    /**
     * Records what node {@code node} in its epoch {@code epoch} holds: the generation and stamp it read, and what it left out,
     * into its row of {@code nodes}, only while that row carries {@code epoch}; the time of the read is the database's.
     */
    void holds(String node, long epoch, long generation, long stamp, Refused refused);

    /** The environment: the store's generation, stamp and switch of mocks, and what each live node reported it holds. */
    Overview overview();

    /** A page of the object's history, newest first: the rows before {@code after}, with the secret store's acts merged in. */
    Page<HistoryRow> history(Ref ref, OptionalLong after, int limit);

    /** The most files an import takes in one call. */
    int MAX_IMPORT_FILES = 1_000;

    /**
     * Every version in force in {@code scope} whose binding verifies, one file per object, sorted by kind and key: no draft, no
     * state, no history, no consent and no secret's value; a partner whose removal is not in force goes out with or without a
     * version in force, since a partner is never activated. An object whose binding fails is left out and named.
     */
    Export export(Scope scope);

    /**
     * The dry run of an import of {@code files} over {@code scope} by a caller who may write the objects of the kinds
     * {@code writes}: the import carried out under the write's locks in a transaction that is always rolled back, so it leaves
     * no row, history row or audit row. Answers its document, {@code {expect, objects: [{kind, key, change, fields, inForce,
     * before, draft}], blockers, notes, unnamed, problems}}: what each file changes, a fingerprint of each object's {@code etag}
     * before the import ({@code before}, which no write accepts), the draft the import leaves without its id, time and author
     * ({@code draft}, absent when there are problems), the blockers of a later activation, the notes, the objects of the scope
     * no file names, the problems, and the {@code expect} its write states, a digest of the scope, the files and the rest of the
     * document. It issues no {@code etag}.
     *
     * @throws ConfigRefusal 422 {@code problems}, or {@code format} when a file is of a kind or a format this node does not read,
     *                       answering the document; 413 {@code too-large} beyond {@value #MAX_IMPORT_FILES} files; 503
     *                       {@code busy} when the write's locks are not had in time
     */
    Plan importCheck(Set<Ref.Kind> writes, Scope scope, List<File> files);

    /**
     * The write of an import: under the locks of the objects its files name, the document again, computed as the dry run computes
     * it, then a draft of each object a file creates or changes, all in one transaction, with a history row {@code import} each
     * and one audit row {@code config.import}. It never deletes, discards, activates or replaces a draft that differs from its
     * file. Answers {@code blockers}, {@code notes}, {@code unnamed} and each object its file names as {@code {kind, key, change,
     * inForce, etag, draft}}: its {@code etag} and whole {@code draft} after the writes, from one evaluation.
     *
     * @throws ConfigRefusal in this order: 412 {@code changed} when the document differs from {@code expect}, answering the new
     *                       document; 422 as {@link #importCheck}; 409 {@code config-full}; 422 {@code invalid} for a note
     *                       over 200 characters
     */
    Plan importWrite(Actor actor, Set<Ref.Kind> writes, Scope scope, List<File> files, String expect, Optional<String> note);

    /**
     * What an export or an import covers: the objects of {@code kind}, or of every kind, whose key starts with {@code prefix},
     * or every object.
     */
    record Scope(Optional<Ref.Kind> kind, Optional<String> prefix) {
        public Scope {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(prefix, "prefix");
        }

        /** Every object. */
        public static Scope everything() {
            return new Scope(Optional.empty(), Optional.empty());
        }

        /** Whether the scope covers {@code ref}. */
        public boolean covers(Ref ref) {
            return kind.map(k -> k == ref.kind()).orElse(true) && prefix.map(p -> ref.key().startsWith(p)).orElse(true);
        }

        /** The scope as a request states it: {@code {kind?, prefix?}}. */
        public JsonObject json() {
            JsonObject json = new JsonObject();
            kind.ifPresent(k -> json.put("kind", k.id()));
            prefix.ifPresent(p -> json.put("prefix", p));
            return json;
        }
    }

    /** A file of an export or an import: its path in the folder, such as {@code connection/acme/erp/rest.yaml}, and its text. */
    record File(String path, String text) {
        public File {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(text, "text");
        }
    }

    /** An export: its files, and the objects in force left out because their binding fails. */
    record Export(List<File> files, List<Ref> refused) {
        public Export {
            files = List.copyOf(files);
            refused = List.copyOf(refused);
        }
    }

    /** A dry run or a write of an import, as JSON; immutable. */
    record Plan(JsonObject json) {
        public Plan {
            json = json.copy();
        }

        @Override
        public JsonObject json() {
            return json.copy();
        }

        /** The {@code expect} the write states. */
        public String expect() {
            return json.getString("expect");
        }
    }

    /**
     * An object as the screen shows it, as JSON; immutable. Its {@code etag} is computed here and nowhere else: base64url without
     * padding of the SHA-256 of the RFC 8785 JSON of {@code ["rail8 etag v3", answer]}, where the answer leaves out its top
     * members {@code etag}, {@code run}, {@code stopped}, {@code nodes} and {@code form}, and in each entry of {@code secrets}
     * the secret store's state of it ({@code set}, {@code kind}, {@code changedAt}, {@code changedBy}, {@code unreadable}). A
     * member of the same name deeper in the answer is covered. An {@code etag} in the JSON given is replaced.
     */
    record ObjectView(JsonObject json) {
        private static final List<String> UNCOVERED = List.of("etag", "run", "stopped", "nodes", "form");
        private static final List<String> SECRET_STATE = List.of("set", "kind", "changedAt", "changedBy", "unreadable");

        public ObjectView {
            json = json.copy();
            json.put("etag", etag(json));
        }

        private static String etag(JsonObject answer) {
            JsonObject covered = answer.copy();
            UNCOVERED.forEach(covered::remove);
            if (covered.getValue("secrets") instanceof JsonArray secrets) {
                for (Object entry : secrets) {
                    if (entry instanceof JsonObject secret) SECRET_STATE.forEach(secret::remove);
                }
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(Jcs.sha256(List.of("rail8 etag v3", covered)));
        }

        @Override
        public JsonObject json() {
            return json.copy();
        }

        /** The object's {@code etag}, the {@code expect} of its next write. */
        public String etag() {
            return json.getString("etag");
        }

        /** The connection's {@code run} token, the {@code expect} of its next stop or start. */
        public String run() {
            return json.getString("run");
        }
    }

    /** One row of an object's history as the screen shows it, as JSON; immutable. */
    record HistoryRow(JsonObject json) {
        public HistoryRow {
            json = json.copy();
        }

        @Override
        public JsonObject json() {
            return json.copy();
        }
    }

    /** A page: its items, and the cursor of the next page when there is one. */
    record Page<T>(List<T> items, Optional<String> next) {
        public Page {
            items = List.copyOf(items);
            Objects.requireNonNull(next, "next");
        }
    }

    /**
     * A list's question: the objects of {@code kind} whose key starts with {@code prefix}, after the key {@code after}, at most
     * {@code limit} (1 to {@value #MAX_PAGE}); with {@code needs}, only the objects whose draft waits for that.
     */
    record Query(Ref.Kind kind, Optional<String> prefix, Optional<String> after, int limit, Optional<Needs> needs) {
        public Query {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(prefix, "prefix");
            Objects.requireNonNull(after, "after");
            Objects.requireNonNull(needs, "needs");
        }
    }

    /** What a list may narrow to: the drafts that wait for the secret administrator's consent, or every draft that waits for its activation. */
    enum Needs {
        CONSENT, ACTIVATION
    }

    /** What a node holds of one object: the activation in force it holds, and who stopped it and when while it is stopped. */
    record Holding(long activation, Optional<ConnectionState.Stop> stopped) {
        public Holding {
            Objects.requireNonNull(stopped, "stopped");
        }
    }

    /** What a node holds: the generation and stamp it read, and what it holds of each object. */
    record Held(long generation, long stamp, Map<Ref, Holding> objects) {
        public Held {
            objects = Map.copyOf(objects);
        }

        /** What a node that holds nothing holds. */
        public static Held nothing() {
            return new Held(-1, 0, Map.of());
        }
    }

    /** One object in force as a node takes it: its activation, format, body, and who stopped it and when while it is stopped. */
    record InForce(Ref ref, long activation, int format, JsonObject body, Optional<ConnectionState.Stop> stopped) {
        public InForce {
            body = body.copy();
            Objects.requireNonNull(stopped, "stopped");
        }

        @Override
        public JsonObject body() {
            return body.copy();
        }
    }

    /**
     * What a node lacks: the store's generation, stamp and switch of mocks; the objects in force whose binding verifies that
     * it does not hold as they are; the objects it holds that are no longer in force or whose binding no longer verifies; and
     * the objects whose binding fails, at most 100 of them, with their count, and the id of the key each named one is bound
     * under, in hex, or {@code none} when it is unbound.
     */
    record State(long generation, long stamp, boolean mocksAllowed, List<InForce> changed, Set<Ref> gone, Refused refused,
                 Map<Ref, String> refusedKeys) {
        public State {
            changed = List.copyOf(changed);
            gone = Set.copyOf(gone);
            Objects.requireNonNull(refused, "refused");
            refusedKeys = Map.copyOf(refusedKeys);
        }

        /** Whether the node holds the store as it is. */
        public boolean current() {
            return changed.isEmpty() && gone.isEmpty();
        }
    }

    /** The objects a node left out, at most 100, and how many it left out. */
    record Refused(List<Ref> objects, int count) {
        public Refused {
            objects = List.copyOf(objects);
        }

        /** Nothing left out. */
        public static Refused none() {
            return new Refused(List.of(), 0);
        }
    }

    /** The store's generation, stamp and switch of mocks, and the reports of the nodes whose lease holds, by node. */
    record Overview(long generation, long stamp, boolean mocksAllowed, List<NodeReport> nodes) {
        public Overview {
            nodes = List.copyOf(nodes);
        }

        /**
         * Whether {@code report}'s node holds {@code ref} as it is in force: {@code yes} when it read in its epoch the store's
         * generation and stamp and did not leave the object out, {@code unknown} when it left out more objects than it names,
         * and {@code no} otherwise.
         */
        public String holds(NodeReport report, Ref ref) {
            boolean current = report.configEpoch().isPresent() && report.configEpoch().getAsLong() == report.epoch()
                    && report.generation().isPresent() && report.generation().getAsLong() == generation
                    && report.stamp().isPresent() && report.stamp().getAsLong() == stamp;
            if (!current || report.refused().contains(ref)) return "no";
            return report.refusedCount() > report.refused().size() ? "unknown" : "yes";
        }
    }

    /**
     * What a node whose lease holds reported: its epoch, and, once it has read the store, the epoch it read in, the generation
     * and stamp it read, when it last read, and the objects it left out, at most 100 named, with their count.
     */
    record NodeReport(String node, long epoch, OptionalLong configEpoch, OptionalLong generation, OptionalLong stamp, Optional<Instant> readAt,
                      List<Ref> refused, int refusedCount) {
        public NodeReport {
            Objects.requireNonNull(node, "node");
            Objects.requireNonNull(configEpoch, "configEpoch");
            Objects.requireNonNull(generation, "generation");
            Objects.requireNonNull(stamp, "stamp");
            Objects.requireNonNull(readAt, "readAt");
            refused = List.copyOf(refused);
        }
    }
}
