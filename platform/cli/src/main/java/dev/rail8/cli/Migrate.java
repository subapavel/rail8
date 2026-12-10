package dev.rail8.cli;

import dev.rail8.api.Component;
import dev.rail8.api.Connection;
import dev.rail8.api.EndpointConfig;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.core.flow.EndpointUse;
import dev.rail8.core.flow.StepIds;
import dev.rail8.core.key.Keys;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.plugin.Plugins;
import dev.rail8.schemas.Package;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.IntUnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * {@code rail8 migrate <dir> --config <dir> [--systems <file>] [--plugins <dir>]}: moves a package from endpoint files to
 * systems and connections.
 *
 * <p>Inside the package it rewrites each flow of {@code schemaVersion: 1} at {@code schemaVersion: 2}, and the tests of those
 * flows with it, changing only the lines that name an endpoint and the {@code schemaVersion}, so every comment stays. A sender
 * or a send through an endpoint becomes the endpoint's adapter, the connection its endpoint becomes when its direction reaches
 * one, and the settings in the flow; an out endpoint's {@code maxBodyBytes} becomes the step's {@code maxReplyBytes}; a sender
 * whose adapter receives in rounds takes the flow's {@code from.schedule}, else one round each 10 s, the interval such an
 * endpoint was polled at. The endpoint's config is split as the node splits it for a flow of {@code schemaVersion: 1}
 * ({@link EndpointUse}). A test's mocks and expected sends are keyed by the connection's key, a call of another flow by
 * {@code direct:<address>}. A flow whose send step chooses its receiver by a prop, which a flow of {@code schemaVersion: 2}
 * cannot do yet, is kept as it is with its tests, and the output names it; when a flow that moves calls it through {@code direct},
 * or it calls a flow that moves through {@code direct}, a {@code warning: } line names the pair and says to move the kept flow by
 * hand, since {@code rail8 test} fails on the result until both are at {@code schemaVersion: 2}. Endpoint files are kept: the command deletes nothing.
 *
 * <p>Outside the package, into the folder of {@code --config}, which must not exist or be empty, it writes the configuration's
 * import files: in {@code base/} the endpoints' config, and in a folder for each environment that an endpoint's override names,
 * the config with that override laid over it, each folder complete on its own. For each endpoint a flow sends through or polls,
 * a system ({@code system/<key>.yaml}) and its connection ({@code connection/<key>.yaml}): the system's key is the endpoint's id
 * unless the map of {@code --systems} names it, the connection's is the system's and the adapter's type, and each carries a name
 * for people, the endpoint's id unless the map names the system's. The instance name is left to enter. Secrets stay
 * {@code secret://} references. The map is YAML: an endpoint's id, then {@code key} and {@code name}, each optional.
 *
 * <p>A problem is a {@code problem: } line on stdout and nothing is written (exit 1); else each file written and each flow kept
 * is a line, then each warning, then what to do next (exit 0).
 */
final class Migrate {

    /** The folder of the base values beside the environments' folders. */
    static final String BASE = "base";

    /** The longest name of a system or a connection that the configuration's import takes. */
    static final int NAME_MAX = 100;
    /** The round's interval of a sender whose adapter receives in rounds, when the flow gives no schedule. */
    private static final Map<String, Object> EVERY_10S = Map.of("every", "10s");
    private static final Pattern REFERENCE = Pattern.compile("secret://[a-z0-9][a-z0-9._-]*");

    private final Package pkg;
    private final Path dir;
    private final Map<String, Component> components;
    private final Map<String, Mapped> map;
    /** Where the ids of steps that have none are drawn from: a number below the bound it is given. */
    private final IntUnaryOperator source;
    private final List<String> problems = new ArrayList<>();
    /** The endpoints the flows name, by id, each split once. */
    private final Map<String, Use> uses = new TreeMap<>();
    /** The endpoint files' paths from the package root, by id. */
    private final Map<String, String> endpointFiles = new TreeMap<>();

    private Migrate(Package pkg, Path dir, Map<String, Component> components, Map<String, Mapped> map, IntUnaryOperator source) {
        this.pkg = pkg;
        this.dir = dir;
        this.components = components;
        this.map = map;
        this.source = source;
        pkg.artifacts().stream().filter(a -> a.kind().equals("endpoint")).forEach(a -> endpointFiles.put(a.id().orElseThrow(), a.path()));
    }

    /** What the map of systems says of an endpoint: the system's key and its name, each when given. */
    record Mapped(Optional<String> key, Optional<String> name) {}

    /**
     * An endpoint as the flows of {@code schemaVersion: 2} use it: its adapter, its connection's key and name when its direction
     * reaches one, the settings in the flow, the reply's limit, and the connection's values in the base and in each environment.
     */
    record Use(String id, String adapter, Optional<String> system, String systemName, Optional<String> connection,
               Map<String, Object> settings, Optional<Object> maxReply, SortedMap<String, Map<String, Object>> values) {}

    /** The folder of {@code --config}: outside the package, and either new or empty. */
    static Path config(Cli.Options options) throws IOException {
        Path config = Path.of(options.value("--config").orElseThrow(() -> new Cli.Usage("migrate: --config names the folder for the configuration's import files")));
        if (config.toAbsolutePath().normalize().startsWith(options.dir().toAbsolutePath().normalize()))
            throw Cli.Usage.missing("migrate: the folder of --config is inside the package, and the configuration's import files belong outside it: " + config);
        if (Files.exists(config)) {
            if (!Files.isDirectory(config)) throw Cli.Usage.missing("migrate: --config names a file, not a folder: " + config);
            try (Stream<Path> held = Files.list(config)) {
                if (held.findAny().isPresent()) throw Cli.Usage.missing("migrate: the folder of --config holds files already, which it would mix with: " + config);
            }
        }
        options.value("--systems").filter(f -> !Files.isRegularFile(Path.of(f)))
                .ifPresent(f -> { throw Cli.Usage.missing("migrate: --systems names no file: " + f); });
        return config;
    }

    static int run(Cli.Options options, Path config, Plugins plugins, PrintStream out) throws IOException {
        Package pkg;
        try {
            pkg = Package.load(options.dir());
        } catch (IllegalArgumentException unreadable) {
            out.println("problem: " + Cli.oneLine(unreadable.getMessage()));
            return 1;
        }
        List<String> mapProblems = new ArrayList<>();
        Map<String, Mapped> map = options.value("--systems").map(f -> map(Path.of(f), mapProblems)).orElse(Map.of());
        Vertx vertx = Vertx.vertx();
        try {
            FakeRuntime rt = FakeRuntime.create();
            Map<String, Component> components = plugins.components(new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE), false)
                    .stream().collect(Collectors.toMap(Component::scheme, c -> c));
            Migrate migrate = new Migrate(pkg, options.dir(), components, map, new SecureRandom()::nextInt);
            migrate.problems.addAll(mapProblems);
            return migrate.run(config, out);
        } finally {
            Cli.close(vertx, plugins);
        }
    }

    /** The map of systems in {@code file}: an endpoint's id, then its system's {@code key} and {@code name}. */
    private static Map<String, Mapped> map(Path file, List<String> problems) {
        Object doc;
        try {
            doc = new Yaml().load(Files.readString(file));
        } catch (IOException | RuntimeException unreadable) {
            problems.add("the map of systems " + file + " cannot be read: " + Cli.oneLine(unreadable.getMessage()));
            return Map.of();
        }
        Map<String, Mapped> map = new TreeMap<>();
        if (doc == null) return map;
        if (!(doc instanceof Map<?, ?> entries)) {
            problems.add("the map of systems " + file + " is no map of endpoints' ids");
            return map;
        }
        entries.forEach((id, entry) -> {
            if (!(entry instanceof Map<?, ?> m) || !Set.of("key", "name").containsAll(m.keySet())
                    || m.values().stream().anyMatch(v -> !(v instanceof String))) {
                problems.add("the map of systems names the endpoint '" + id + "' with something other than a key and a name, each a text");
                return;
            }
            if (m.get("name") instanceof String name && (name.isBlank() || name.length() > NAME_MAX)) {
                problems.add("the map of systems gives the endpoint '" + id + "' a name that is empty or longer than " + NAME_MAX + " characters");
                return;
            }
            map.put(String.valueOf(id), new Mapped(Optional.ofNullable((String) m.get("key")), Optional.ofNullable((String) m.get("name"))));
        });
        return map;
    }

    private int run(Path config, PrintStream out) throws IOException {
        map.keySet().stream().filter(id -> !pkg.endpointIds().contains(id))
                .forEach(id -> problems.add("the map of systems names the endpoint '" + id + "', which the package has not"));
        Map<String, String> flowTexts = new TreeMap<>();
        Map<String, String> idTexts = new TreeMap<>();
        Map<String, String> kept = new TreeMap<>();
        Map<String, String> calledAt = new TreeMap<>();   // a flow at schemaVersion 1 fed by direct: its path by its address
        Map<String, String> before = new TreeMap<>();     // a flow at schemaVersion 1: its path by its id
        Map<String, String> moved = new TreeMap<>();      // a moved flow's path by its id
        for (String id : pkg.flowIds()) {
            JsonObject flow = pkg.flows().get(id);
            Path file = pkg.flowFile(id);
            String path = dir.relativize(file).toString().replace('\\', '/');
            String text = Files.readString(file);
            if (Package.schemaVersion(flow) == 1) {
                Optional<String> why = computed(flow);
                uses(flow);   // a kept flow's endpoints get their systems too, ready for its move
                before.put(id, path);
                address(flow.getJsonObject("from").getString("endpoint")).ifPresent(a -> calledAt.put(a, path));
                if (why.isPresent()) kept.put(path, why.get());
                else {
                    text = flowText(path, text, flow);
                    moved.put(id, path);
                }
            }
            String given = withIds(text, source);
            if (moved.containsKey(id)) flowTexts.put(path, given);
            else if (!given.equals(text)) idTexts.put(path, given);
        }
        Map<String, String> testTexts = new TreeMap<>();
        for (Package.Artifact a : pkg.artifacts()) {
            if (!a.kind().equals("test")) continue;
            String text = Files.readString(dir.resolve(a.path()));
            JsonObject doc = new JsonObject(new Yaml().<Map<String, Object>>load(text));
            if (Package.schemaVersion(doc) == 1 && moved.containsKey(doc.getString("flow"))) testTexts.put(a.path(), testText(a.path(), text));
        }
        SortedMap<String, SortedMap<String, String>> folders = configFiles();
        if (!problems.isEmpty()) {
            problems.stream().distinct().forEach(p -> out.println("problem: " + Cli.oneLine(p)));
            return 1;
        }
        for (Map.Entry<String, String> e : flowTexts.entrySet()) write(dir.resolve(e.getKey()), e.getValue(), out, e.getKey() + ": schemaVersion 2");
        for (Map.Entry<String, String> e : testTexts.entrySet()) write(dir.resolve(e.getKey()), e.getValue(), out, e.getKey() + ": schemaVersion 2");
        for (Map.Entry<String, String> e : idTexts.entrySet()) write(dir.resolve(e.getKey()), e.getValue(), out, e.getKey() + ": an id for each step");
        kept.forEach((path, why) -> out.println("kept " + path + " at schemaVersion 1: " + why));
        splitPairs(before, calledAt, kept.keySet()).forEach(out::println);
        for (Map.Entry<String, SortedMap<String, String>> folder : folders.entrySet()) {
            for (Map.Entry<String, String> file : folder.getValue().entrySet()) {
                Path target = config.resolve(folder.getKey()).resolve(file.getKey());
                write(target, file.getValue(), out, target.toString());
            }
        }
        out.println("next: review the package's changes; enter each system's instance name in the files under " + config
                + "; import each folder into its environment and activate what it wrote (rail8 config import, rail8 config activate),"
                + " the folder " + BASE + " into an environment no other folder is named after; then commit and deploy the package");
        return 0;
    }

    private static void write(Path file, String text, PrintStream out, String line) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        out.println("written " + line);
    }

    /**
     * A warning for each call through {@code direct} between two flows that were at {@code schemaVersion: 1} ({@code before}, path
     * by id), when one of them is kept there ({@code kept}, paths) and the other moved: a flow of {@code before} whose send, by a
     * prop or not, names the address of a flow fed by {@code direct} ({@code calledAt}, path by address). The pair cannot pass
     * {@code rail8 test} until the kept flow is moved too, which is left to do by hand.
     */
    private Set<String> splitPairs(Map<String, String> before, Map<String, String> calledAt, Set<String> kept) {
        Set<String> warnings = new LinkedHashSet<>();
        before.forEach((id, caller) -> {
            for (JsonObject step : sendSteps(pkg.flows().get(id))) {
                List<Object> named = new ArrayList<>();
                named.add(step.getValue("endpoint"));
                named.addAll(step.getJsonObject("endpoints", new JsonObject()).getMap().values());
                for (Object endpoint : named) {
                    if (!(endpoint instanceof String e)) continue;
                    address(e).filter(calledAt::containsKey).ifPresent(a -> {
                        String called = calledAt.get(a);
                        boolean callerKept = kept.contains(caller);
                        if (callerKept == kept.contains(called)) return;
                        warnings.add("warning: " + caller + (callerKept ? ", which stays at schemaVersion 1, calls " : ", now at schemaVersion 2, calls ")
                                + called + " through direct at " + a + ", and " + called + (callerKept ? " is now at schemaVersion 2" : " stays at schemaVersion 1")
                                + ": rail8 test fails until both are at schemaVersion 2. Move " + (callerKept ? caller : called) + " by hand: make its send"
                                + " that chooses the receiver by a prop a router with one branch per receiver, each branch with its own send.");
                    });
                }
            }
        });
        return warnings;
    }

    /** The address of the endpoint {@code id} when it is one of {@code direct}; empty for any other. */
    private Optional<String> address(String id) {
        Use use = uses.get(id);
        if (use != null && use.adapter().equals(Package.DIRECT) && use.settings().get("address") instanceof String address) return Optional.of(address);
        return Optional.empty();
    }

    // ---------------------------------------------------------------------------------------------------------------- endpoints

    /** Why {@code flow} is kept at {@code schemaVersion: 1}: a send step that chooses its receiver by a prop; empty when it moves. */
    private static Optional<String> computed(JsonObject flow) {
        return sendSteps(flow).stream().filter(s -> s.containsKey("byProp") || s.containsKey("endpoints")).findFirst()
                .map(s -> "step '" + s.getString("name", "to") + "' chooses its receiver by the prop " + s.getValue("byProp")
                        + ", which a flow of schemaVersion 2 cannot do yet");
    }

    /** The {@code to} steps of {@code flow}, its processes' and its ways' included, in order. */
    private static List<JsonObject> sendSteps(JsonObject flow) {
        return Package.writtenSteps(flow).stream().map(Package.WrittenStep::entry).filter(s -> "to".equals(s.getValue("type"))).toList();
    }

    /** Splits every endpoint {@code flow} names, once each. */
    private void uses(JsonObject flow) {
        List<String> ids = new ArrayList<>();
        ids.add(flow.getJsonObject("from").getString("endpoint"));
        for (JsonObject step : sendSteps(flow)) {
            if (step.getValue("endpoint") instanceof String id) ids.add(id);
            step.getJsonObject("endpoints", new JsonObject()).forEach(e -> ids.add(String.valueOf(e.getValue())));
        }
        for (String id : ids) {
            if (id != null && !uses.containsKey(id) && pkg.endpoints().containsKey(id)) use(id).ifPresent(u -> uses.put(id, u));
        }
    }

    /** The endpoint {@code id} split by its adapter's forms, in the base and in each environment its override names; empty on a problem. */
    private Optional<Use> use(String id) {
        JsonObject endpoint = pkg.endpoints().get(id);
        String at = "endpoint '" + id + "'";
        String scheme = endpoint.getString("scheme");
        Component component = components.get(scheme);
        if (component == null) {
            problems.add(at + ": no adapter of the type '" + scheme + "' is loaded; give its plugin with --plugins");
            return Optional.empty();
        }
        Forms forms = component.forms();
        Direction direction = "in".equals(endpoint.getString("direction")) ? Direction.IN : Direction.OUT;
        boolean connects = forms.connects(direction);
        Mapped mapped = map.getOrDefault(id, new Mapped(Optional.empty(), Optional.empty()));
        Optional<String> system = Optional.empty();
        Optional<String> connection = Optional.empty();
        if (connects) {
            try {
                system = Optional.of(Keys.system(mapped.key().orElse(id)));
                connection = Optional.of(Keys.connection(system.get() + "/" + scheme.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]", "-")));
            } catch (IllegalArgumentException refused) {
                problems.add(at + ": " + refused.getMessage());
                return Optional.empty();
            }
        }
        int before = problems.size();
        Map<String, Object> settings = null;
        Object reply = null;
        SortedMap<String, Map<String, Object>> values = new TreeMap<>();
        List<String> environments = new ArrayList<>();
        environments.add(BASE);
        environments.addAll(new TreeSet<>(endpoint.getJsonObject("environments", new JsonObject()).fieldNames()));
        if (environments.lastIndexOf(BASE) > 0) {
            problems.add(at + ": its override names the environment '" + BASE + "', the name of the folder of the base values");
            return Optional.empty();
        }
        for (String env : environments) {
            String where = env.equals(BASE) ? at : at + " in the environment '" + env + "'";
            Map<String, Object> cfg = plain(overlaid(endpoint, env));
            for (Settings.Problem p : EndpointUse.check(forms, direction, cfg)) problems.add(where + ": " + p.path() + " " + p.message());
            EndpointConfig config = new EndpointConfig(id, URI.create(scheme + "://" + id), cfg);
            Map<String, Object> flowSide = only(EndpointUse.settings(forms, direction, config), cfg.keySet());
            Object replyLimit = direction == Direction.OUT && connects ? cfg.get("maxBodyBytes") : null;
            if (settings == null) {
                settings = flowSide;
                reply = replyLimit;
            } else if (!settings.equals(flowSide) || !Objects.equals(reply, replyLimit)) {
                problems.add(where + ": its override changes a setting in the flow, which is the same in every environment");
            }
            flowSide.forEach((key, value) -> {
                if (!(value instanceof String || value instanceof Integer || value instanceof Long || value instanceof Boolean)) {
                    problems.add(where + ": '" + key + "' is a setting in the flow, which holds a text, a whole number or a true or false, not " + value);
                }
            });
            if (!connects) continue;
            Connection split = EndpointUse.connection(forms, direction, config).orElseThrow();
            Map<String, Object> connectionValues = only(split.values(), cfg.keySet());
            for (String secret : split.secrets().keySet()) {
                Object value = cfg.get(secret);
                if (value instanceof String s && REFERENCE.matcher(s).matches()) connectionValues.put(secret, s);
                else problems.add(where + ": '" + secret + "' holds a secret's value, not a secret:// reference: keep the value in the secret store and name it");
            }
            values.put(env, order(connectionValues, cfg.keySet()));
        }
        if (problems.size() > before) return Optional.empty();
        return Optional.of(new Use(id, scheme, system, mapped.name().orElse(id), connection, order(settings, overlaid(endpoint, BASE).fieldNames()),
                Optional.ofNullable(reply), values));
    }

    /** The endpoint's {@code config} with the override of {@code env} laid over it, a key it names replaced whole, as the node does. */
    private static JsonObject overlaid(JsonObject endpoint, String env) {
        JsonObject cfg = endpoint.getJsonObject("config", new JsonObject()).copy();
        if (!env.equals(BASE)) {
            endpoint.getJsonObject("environments").getJsonObject(env).getJsonObject("config", new JsonObject()).forEach(e -> cfg.put(e.getKey(), e.getValue()));
        }
        return cfg;
    }

    /** {@code all}'s entries whose key is one of {@code keys}: what the endpoint set, not a form's default. */
    private static Map<String, Object> only(Map<String, Object> all, Set<String> keys) {
        Map<String, Object> some = new LinkedHashMap<>();
        all.forEach((k, v) -> { if (keys.contains(k)) some.put(k, v); });
        return some;
    }

    /** {@code values} in the order of {@code keys}, the endpoint file's. */
    private static Map<String, Object> order(Map<String, Object> values, Iterable<String> keys) {
        Map<String, Object> ordered = new LinkedHashMap<>();
        for (String k : keys) if (values.containsKey(k)) ordered.put(k, values.get(k));
        return ordered;
    }

    /** {@code o} as plain Java maps, lists and scalars, for the adapter's forms and for YAML. */
    private static Map<String, Object> plain(JsonObject o) {
        Map<String, Object> m = new LinkedHashMap<>();
        o.forEach(e -> { if (e.getValue() != null) m.put(e.getKey(), plainValue(e.getValue())); });
        return m;
    }

    private static Object plainValue(Object v) {
        if (v instanceof JsonObject o) return plain(o);
        if (v instanceof JsonArray a) return a.stream().map(Migrate::plainValue).toList();
        return v;
    }

    // ---------------------------------------------------------------------------------------------------------------- flows

    /** The text of the flow file at {@code path}, {@code text}, moved to {@code schemaVersion: 2}. */
    private String flowText(String path, String text, JsonObject flow) {
        MappingNode root = (MappingNode) new Yaml().compose(new StringReader(text));
        Edits edits = new Edits(text);
        edits.replace(value(root, "schemaVersion"), "2");
        Node from = value(root, "from");
        String fromId = flow.getJsonObject("from").getString("endpoint");
        Use sender = uses.get(fromId);
        if (sender == null) {
            problems.add(path + ": from names the endpoint '" + fromId + "', which cannot be moved");
        } else {
            Map<String, Object> entries = use(sender, false);
            Object schedule = flow.getJsonObject("from").getValue("schedule");
            if (rounds(sender.adapter())) entries.put("schedule", schedule instanceof JsonObject s ? plain(s) : EVERY_10S);
            flow.getJsonObject("from").fieldNames().stream().filter(k -> !Set.of("endpoint", "schedule").contains(k))
                    .forEach(k -> problems.add(path + ": from." + k + " is not moved: a sender of schemaVersion 2 takes adapter, connection, settings and schedule"));
            edits.mapping((MappingNode) from, entries);
        }
        for (MappingNode m : entries(root)) {
            if (!(value(m, "type") instanceof ScalarNode t) || !t.getValue().equals("to")) continue;
            for (NodeTuple tuple : m.getValue()) {
                if (!((ScalarNode) tuple.getKeyNode()).getValue().equals("endpoint")) continue;
                String id = ((ScalarNode) tuple.getValueNode()).getValue();
                Use receiver = uses.get(id);
                if (receiver == null) problems.add(path + ": a step names the endpoint '" + id + "', which cannot be moved");
                else edits.tuple(m, tuple, use(receiver, true));
            }
        }
        return edits.apply();
    }

    /**
     * {@code text}, a flow file's, with an id from {@link StepIds#fresh} drawn from {@code source} for each step and way of its
     * lists that has none ({@link #entries}, in that order), after its {@code type} or else first, unique in the file; every other
     * line kept. The same text when every step and way has an id.
     */
    static String withIds(String text, IntUnaryOperator source) {
        MappingNode root = (MappingNode) new Yaml().compose(new StringReader(text));
        List<MappingNode> entries = entries(root);
        Set<String> taken = new TreeSet<>();
        for (MappingNode m : entries) {
            if (value(m, "id") instanceof ScalarNode id) taken.add(id.getValue());
        }
        Edits edits = new Edits(text);
        for (MappingNode m : entries) {
            if (value(m, "id") != null) continue;
            String id = StepIds.fresh(taken, source);
            taken.add(id);
            edits.id(m, id);
        }
        return edits.apply();
    }

    /**
     * The entries of {@code root} that carry an id: the steps of its {@code steps}, then of each process, in file order, each router
     * with branches (a {@code route} without {@code prop}) followed by its ways in turn, its {@code routes} and then its
     * {@code otherwise}, each way followed by its own steps the same way down. An entry that is not a mapping is left out.
     */
    private static List<MappingNode> entries(MappingNode root) {
        List<MappingNode> entries = new ArrayList<>();
        entries(value(root, "steps"), entries);
        if (value(root, "processes") instanceof MappingNode processes) {
            for (NodeTuple p : processes.getValue()) {
                if (p.getValueNode() instanceof MappingNode process) entries(value(process, "steps"), entries);
            }
        }
        return entries;
    }

    private static void entries(Node steps, List<MappingNode> entries) {
        if (!(steps instanceof SequenceNode list)) return;
        for (Node step : list.getValue()) {
            if (!(step instanceof MappingNode m)) continue;
            entries.add(m);
            if (!(value(m, "type") instanceof ScalarNode t) || !t.getValue().equals("route") || value(m, "prop") != null) continue;
            List<Node> ways = new ArrayList<>();
            if (value(m, "routes") instanceof SequenceNode routes) ways.addAll(routes.getValue());
            if (value(m, "otherwise") instanceof MappingNode otherwise) ways.add(otherwise);
            for (Node way : ways) {
                if (!(way instanceof MappingNode w)) continue;
                entries.add(w);
                entries(value(w, "steps"), entries);
            }
        }
    }

    /** What a sender ({@code send} false) or a send step names in place of the endpoint of {@code use}. */
    private static Map<String, Object> use(Use use, boolean send) {
        Map<String, Object> entries = new LinkedHashMap<>();
        entries.put("adapter", use.adapter());
        use.connection().ifPresent(c -> entries.put("connection", c));
        if (!use.settings().isEmpty()) entries.put("settings", use.settings());
        if (send) use.maxReply().ifPresent(r -> entries.put("maxReplyBytes", r));
        return entries;
    }

    private boolean rounds(String scheme) {
        return components.get(scheme) instanceof AdapterComponent adapter && adapter.receiveMode().orElse(null) == Mode.ROUNDS;
    }

    // ---------------------------------------------------------------------------------------------------------------- tests

    /** The text of the test file at {@code path}, {@code text}, moved to {@code schemaVersion: 2}: its mocks keyed anew. */
    private String testText(String path, String text) {
        MappingNode root = (MappingNode) new Yaml().compose(new StringReader(text));
        Edits edits = new Edits(text);
        edits.replace(value(root, "schemaVersion"), "2");
        List<Node> keyed = new ArrayList<>();
        keyed.add(value(root, "mocks"));
        if (value(root, "cases") instanceof SequenceNode cases) {
            for (Node c : cases.getValue()) {
                if (!(c instanceof MappingNode one)) continue;
                keyed.add(value(one, "mocks"));
                if (value(one, "expect") instanceof MappingNode expect) keyed.add(value(expect, "sent"));
            }
        }
        for (Node node : keyed) {
            if (!(node instanceof MappingNode mocks)) continue;
            for (NodeTuple t : mocks.getValue()) {
                ScalarNode key = (ScalarNode) t.getKeyNode();
                Optional<String> renamed = mocked(key.getValue());
                if (renamed.isPresent()) edits.replace(key, Edits.scalar(renamed.get()));
                else problems.add(path + ": the mock '" + key.getValue() + "' names no endpoint that becomes a connection or a call of another flow");
            }
        }
        return edits.apply();
    }

    /** What a test of {@code schemaVersion: 2} keys the endpoint {@code id} by: its connection's key, or a call's address. */
    private Optional<String> mocked(String id) {
        Use use = uses.get(id);
        if (use == null) return Optional.empty();
        if (use.connection().isPresent()) return use.connection();
        return address(id).map(a -> Calls.BY_ADDRESS + a);
    }

    // ---------------------------------------------------------------------------------------------------------------- import files

    /**
     * The configuration's import files by folder ({@link #BASE} and each environment an override names), each by its path in the
     * folder; a problem for two endpoints that would make one system or one connection differently.
     */
    private SortedMap<String, SortedMap<String, String>> configFiles() {
        List<Use> connected = uses.values().stream().filter(u -> u.connection().isPresent()).toList();
        SortedSet<String> folders = new TreeSet<>();
        connected.forEach(u -> folders.addAll(u.values().keySet()));
        SortedMap<String, SortedMap<String, String>> all = new TreeMap<>();
        for (String folder : folders) {
            SortedMap<String, String> files = new TreeMap<>();
            Map<String, Use> madeBy = new TreeMap<>();
            for (Use u : connected.stream().sorted(Comparator.comparing(Use::id)).toList()) {
                Map<String, Object> values = u.values().getOrDefault(folder, u.values().get(BASE));
                String system = systemFile(u, folder);
                String connection = connectionFile(u, values);
                put(files, madeBy, "system/" + u.system().orElseThrow() + ".yaml", system, u, "system '" + u.system().orElseThrow() + "'");
                put(files, madeBy, "connection/" + u.connection().orElseThrow() + ".yaml", connection, u, "connection '" + u.connection().orElseThrow() + "'");
            }
            all.put(folder, files);
        }
        return all;
    }

    private void put(Map<String, String> files, Map<String, Use> madeBy, String path, String text, Use use, String what) {
        String earlier = files.putIfAbsent(path, text);
        if (earlier == null) {
            madeBy.put(path, use);
        } else if (!earlier.replaceAll("(?m)^# .*\\R", "").equals(text.replaceAll("(?m)^# .*\\R", ""))) {
            problems.add("the endpoints '" + madeBy.get(path).id() + "' and '" + use.id() + "' make the " + what + " differently: map them to systems of their own");
        }
    }

    private String systemFile(Use u, String folder) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemaVersion", 2);
        body.put("kind", "environment.system");
        body.put("key", u.system().orElseThrow());
        body.put("name", u.systemName());
        String where = folder.equals(BASE) ? "the environment this folder is imported into" : "the environment " + folder;
        return "# Written by rail8 migrate from " + endpointFiles.get(u.id()) + ".\n" + block(body)
                + "# instanceName: the name of this system's instance in " + where + ": enter it here and remove the # before the import\n";
    }

    private String connectionFile(Use u, Map<String, Object> values) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemaVersion", 2);
        body.put("kind", "environment.connection");
        body.put("key", u.connection().orElseThrow());
        body.put("name", u.id());
        body.put("adapter", u.adapter());
        body.put("values", values);
        return "# Written by rail8 migrate from " + endpointFiles.get(u.id()) + ".\n" + block(body);
    }

    private static String block(Map<String, Object> body) {
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setWidth(Integer.MAX_VALUE);
        return new Yaml(options).dump(body);
    }

    // ---------------------------------------------------------------------------------------------------------------- text

    /** The value of {@code key} in {@code m}; null when it has none. */
    private static Node value(MappingNode m, String key) {
        for (NodeTuple t : m.getValue()) {
            if (t.getKeyNode() instanceof ScalarNode k && k.getValue().equals(key)) return t.getValueNode();
        }
        return null;
    }

    /** Replacements of parts of a YAML text, each a node's span, applied last first so that every other character stays. */
    static final class Edits {
        private final String text;
        private final List<int[]> spans = new ArrayList<>();
        private final List<String> replacements = new ArrayList<>();

        Edits(String text) {
            this.text = text;
        }

        /** {@code value} as one YAML scalar or flow collection on one line. */
        static String scalar(Object value) {
            DumperOptions options = new DumperOptions();
            options.setDefaultFlowStyle(DumperOptions.FlowStyle.FLOW);
            options.setWidth(Integer.MAX_VALUE);
            return new Yaml(options).dump(value).strip();
        }

        void replace(Node node, String replacement) {
            add(node.getStartMark().getIndex(), node.getEndMark().getIndex(), replacement);
        }

        /** The mapping {@code node} replaced by {@code entries}, in its own style. */
        void mapping(MappingNode node, Map<String, Object> entries) {
            if (node.getFlowStyle() == DumperOptions.FlowStyle.FLOW) {
                add(node.getStartMark().getIndex(), node.getEndMark().getIndex(), "{ " + entries(entries, ", ") + " }");
            } else {
                List<NodeTuple> tuples = node.getValue();
                add(node.getStartMark().getIndex(), tuples.getLast().getValueNode().getEndMark().getIndex(),
                        entries(entries, "\n" + " ".repeat(node.getStartMark().getColumn())));
            }
        }

        /** The entry {@code tuple} of {@code parent} replaced by {@code entries}, in the parent's style. */
        void tuple(MappingNode parent, NodeTuple tuple, Map<String, Object> entries) {
            Node key = tuple.getKeyNode();
            String separator = parent.getFlowStyle() == DumperOptions.FlowStyle.FLOW ? ", " : "\n" + " ".repeat(key.getStartMark().getColumn());
            add(key.getStartMark().getIndex(), tuple.getValueNode().getEndMark().getIndex(), entries(entries, separator));
        }

        /** The entry {@code id: <id>} added to the step {@code step}, after its type, else first, in the step's style. */
        void id(MappingNode step, String id) {
            List<NodeTuple> tuples = step.getValue();
            NodeTuple type = tuples.stream().filter(t -> t.getKeyNode() instanceof ScalarNode k && k.getValue().equals("type")).findFirst().orElse(null);
            boolean flow = step.getFlowStyle() == DumperOptions.FlowStyle.FLOW;
            if (tuples.isEmpty()) {
                add(step.getStartMark().getIndex(), step.getEndMark().getIndex(), "{ id: " + id + " }");
            } else if (type != null) {
                int at = type.getValueNode().getEndMark().getIndex();
                add(at, at, (flow ? ", " : "\n" + " ".repeat(type.getKeyNode().getStartMark().getColumn())) + "id: " + id);
            } else {
                Node first = tuples.getFirst().getKeyNode();
                int at = first.getStartMark().getIndex();
                add(at, at, "id: " + id + (flow ? ", " : "\n" + " ".repeat(first.getStartMark().getColumn())));
            }
        }

        private static String entries(Map<String, Object> entries, String separator) {
            return entries.entrySet().stream().map(e -> e.getKey() + ": " + scalar(e.getValue())).collect(Collectors.joining(separator));
        }

        /** A replacement of the code points {@code start} to {@code end}, as SnakeYAML counts them. */
        private void add(int start, int end, String replacement) {
            spans.add(new int[] {text.offsetByCodePoints(0, start), text.offsetByCodePoints(0, end)});
            replacements.add(replacement);
        }

        String apply() {
            StringBuilder out = new StringBuilder(text);
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < spans.size(); i++) order.add(i);
            order.sort(Comparator.comparingInt((Integer i) -> spans.get(i)[0]).reversed());
            for (int i : order) out.replace(spans.get(i)[0], spans.get(i)[1], replacements.get(i));
            return out.toString();
        }
    }
}
