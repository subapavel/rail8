package dev.rail8.schemas;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * A package directory as the schemas see it: {@code package.yaml} at the root, a {@code folder.yaml} in any folder below
 * it, and every other {@code *.yaml} / {@code *.yml} — in any folder, whatever its name — an endpoint, a flow or a test by its
 * {@code kind}; a YAML without a known kind is a plain file when a flow or a test names it as one, else a problem. A YAML of
 * {@code kind: system}, whatever its name, is a system file ({@link #systemFiles()}): a system is set in the environment, never in a
 * package, and nothing of such a file is read but its kind. Folder names
 * are slugs of at most 64 characters, at most four folders deep. {@link #crossCheck()} is what no single-file schema can say: a
 * flow's endpoints exist, its stylesheets exist, a test's flow exists, the fixtures a test names exist — every file reference a
 * path from the package root that stays inside it. {@link #problems()} is everything a deploy refuses the package for before any
 * component is asked. {@link #manifest()}, {@link #endpoints()} and {@link #flows()} hand out copies of the documents as loaded, by
 * id; {@link #folders()} and {@link #artifacts()} are the package's tree.
 *
 * <p>A flow of {@code schemaVersion: 1} names endpoint files of the package; one of {@code schemaVersion: 2} names an adapter
 * and the connections of systems by key ({@link #connections}), which the environment defines: whether a key is defined is the
 * deploy's to say, against the environment it runs in. A test is of its flow's
 * {@code schemaVersion}: one of 1 keys its mocks by endpoint id, one of 2 by connection key, and a call of another flow by
 * {@code direct:<address>}.
 *
 * <p>Dependencies: {@code package.yaml} declares each at an exact version, {@code package.lock} at the root (read when it
 * exists; no document of the walk) pins each with its {@link #content(Path) content digest}, its repository and its commit, and a
 * step's {@code stylesheet} or
 * {@code schema} names a dependency's file as {@code <dep>:<path from its root>} — a package name before the first {@code /};
 * anything else is a path from the package root, so a root file whose name has a colon is named {@code ./<name>}. Only a declared
 * dependency may be named, and the reference stays inside it; whether its file exists is the node's to say, which holds it.
 *
 * @since 0.1
 */
public final class Package {

    /** The deepest a folder may lie below the package root, the root's own children being 1 deep. */
    private static final int MAX_DEPTH = 4;
    /** A folder name: a slug of at most 64 characters; matched whole. */
    private static final Pattern SLUG = Pattern.compile("[a-z][a-z0-9-]{0,63}");
    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}]+");
    private static final String MANIFEST = "package.yaml";
    private static final String FOLDER = "folder.yaml";
    private static final String LOCK = "package.lock";
    /** A clone's git folder, or a worktree's git file, at the package root: no part of the package. */
    private static final String GIT = ".git";
    /** A dependency reference's prefix: a package name, then a colon, before the first {@code /}. */
    private static final Pattern DEPENDENCY = Pattern.compile("([a-z][a-z0-9-]{0,63}):");
    private static final Set<Schemas> ARTIFACTS = Set.of(Schemas.ENDPOINT, Schemas.FLOW, Schemas.TEST);
    /** The kind of a system file: a file a package may not carry. */
    private static final String SYSTEM = "system";
    /** How a test of {@code schemaVersion: 2} keys the call of another flow: the internal adapter, a colon, the address called. */
    public static final String DIRECT = "direct";

    /** What a system file is told: what replaces it, and that it goes. */
    static final String SYSTEM_FILE = "a system file: a system and its connections are set in the environment, never in a package; delete this file";

    /** What a flow that still sets {@code onFailure} is told: the choice of what a failure does to an ordered flow is gone. */
    static final String ON_FAILURE_GONE = "onFailure is gone: an ordered flow (partitionBy) always stops behind a message that failed"
            + " for good, until an operator retries or cancels it; remove onFailure";
    /** What a flow that still holds a {@code route} with {@code prop} is told, at that {@code prop}, and nothing else from inside that step. */
    public static final String ROUTE_PROP_GONE = "a router no longer sets a prop: give it branches, each with its own steps, or set the prop with a"
            + " setProp step (type: setProp, prop, value or set) before the send by prop";
    /** A mock behaviour's keys that feed a consumer: its fixtures, polled at the consumer's start. */
    private static final List<String> FEEDS = List.of("files", "messages");
    /** The {@code expect} keys that read the answer to a send, each as its problem line names it. */
    private static final Map<String, String> NEEDS_ANSWER = Map.of("status", "a status", "error", "an error");

    private final Path dir;
    private final Path root;
    private final JsonObject manifest;
    /** {@code package.yaml}'s dependencies by name, the first declaration of each; empty when it does not pass its schema. */
    private final Map<String, String> declared;
    private final List<String> declaredTwice;
    private final Read lock;   // null without a package.lock
    private final List<Locked> locked;
    private final Map<String, JsonObject> endpoints;
    private final List<String> systemFiles;
    private final Map<String, JsonObject> flows;
    private final Map<String, Path> flowFiles;
    private final List<Read> documents;
    private final List<String> layout;
    private final List<String> misplaced;
    private final List<String> duplicates;
    private final List<Folder> folders;
    private final List<Artifact> artifacts;

    private Package(Load load) {
        this.dir = load.dir;
        this.root = load.root;
        this.manifest = load.manifest;
        this.declared = load.declared;
        this.declaredTwice = List.copyOf(load.declaredTwice);
        this.lock = load.lock;
        this.locked = List.copyOf(load.locked);
        this.endpoints = load.endpoints;
        this.systemFiles = load.systemFiles.stream().sorted().toList();
        this.flows = load.flows;
        this.flowFiles = load.flowFiles;
        this.documents = List.copyOf(load.documents);
        this.layout = List.copyOf(load.layout.values());
        this.misplaced = List.copyOf(load.misplaced);
        this.duplicates = List.copyOf(load.duplicates);
        List<Folder> folders = new ArrayList<>();
        for (String path : load.folders.stream().sorted().toList()) {
            JsonObject d = load.folderDocs.getOrDefault(path, new JsonObject());
            folders.add(new Folder(path, text(d, "namespace"), text(d, "description")));
        }
        this.folders = List.copyOf(folders);
        this.artifacts = Stream.concat(
                        documents.stream().filter(r -> ARTIFACTS.contains(r.schema()))
                                .map(r -> new Artifact(r.path(), r.schema().kind(), r.schema() == Schemas.TEST ? Optional.empty() : Optional.of(id(r.document(), r.file())))),
                        systemFiles.stream().map(path -> new Artifact(path, SYSTEM, Optional.empty())))
                .sorted(Comparator.comparing(Artifact::path)).toList();
    }

    /**
     * One folder below the package root.
     *
     * @param path        from the package root, {@code /}-separated
     * @param namespace   its {@code folder.yaml}'s namespace, verbatim; empty without one
     * @param description its {@code folder.yaml}'s description; empty without one
     * @since 0.1
     */
    public record Folder(String path, Optional<String> namespace, Optional<String> description) {}

    /**
     * One endpoint, system, flow or test document of the package ({@code package.yaml} and {@code folder.yaml} are none).
     *
     * @param path from the package root, {@code /}-separated
     * @param kind {@code endpoint}, {@code system}, {@code flow} or {@code test}
     * @param id   the document's id; empty for a test and a system file, which have none
     * @since 0.1
     */
    public record Artifact(String path, String kind, Optional<String> id) {}

    /**
     * One dependency as {@code package.lock} pins it.
     *
     * @param name       the dependency's package name
     * @param version    its exact version
     * @param content    its content digest, {@code sha256:<hex>} ({@link #content(Path)})
     * @param repository the name of its git repository: one segment under the base the repositories live under
     * @param commit     the commit of that repository its files come from: 40 lower-case hex digits
     * @since 0.1
     */
    public record Locked(String name, String version, String content, String repository, String commit) {}

    /** One document as read, with the schema its kind (or its name) names and that schema's verdict on it. */
    private record Read(String path, Path file, Schemas schema, JsonObject document, Schemas.Report report) {
        Read(String path, Path file, Schemas schema, JsonObject document) { this(path, file, schema, document, schema.validate(document)); }
    }

    /**
     * Reads the package in {@code dir}: {@code package.yaml} first, then every folder below it and every YAML in them, in
     * {@code /}-path order. A file that does not parse, or cannot be read, stops the load — unless a flow or a test names it as a
     * file and it is no {@code package.yaml} or {@code folder.yaml}: an {@link IllegalArgumentException} whose message starts with
     * that file's path relative to {@code dir} (never an absolute one).
     *
     * @throws IOException a folder of the package cannot be listed
     */
    public static Package load(Path dir) throws IOException {
        Load load = new Load(dir);
        load.walk(dir, 0);
        load.classify();
        return new Package(load);
    }

    /** What {@link #load} gathers on its way through the package. */
    private static final class Load {
        final Path dir;
        final Path root;
        final JsonObject manifest;
        final Map<String, String> declared = new LinkedHashMap<>();
        final List<String> declaredTwice = new ArrayList<>();
        final Read lock;
        final List<Locked> locked = new ArrayList<>();   // package.lock's entries, when it passed its schema
        final List<Read> documents = new ArrayList<>();
        final Map<String, String> layout = new TreeMap<>();   // a folder's path → its one line: in path order
        final List<String> folders = new ArrayList<>();
        final Map<String, JsonObject> folderDocs = new HashMap<>();   // a folder's path → its folder.yaml
        final Map<String, String> namespaces = new HashMap<>();       // a namespace → the folder.yaml that declares it
        final List<Path> yamls = new ArrayList<>();
        final List<String> misplaced = new ArrayList<>();
        final List<String> duplicates = new ArrayList<>();
        final Map<String, JsonObject> endpoints = new LinkedHashMap<>();
        final Map<String, Path> endpointFiles = new HashMap<>();
        final List<String> systemFiles = new ArrayList<>();
        final Map<String, JsonObject> flows = new LinkedHashMap<>();
        final Map<String, Path> flowFiles = new LinkedHashMap<>();

        /**
         * A missing or unreadable {@code package.yaml}, or a {@code package.lock} that does not parse, stops the load before
         * anything else is read.
         */
        Load(Path dir) throws IOException {
            this.dir = dir;
            this.root = dir.toAbsolutePath().normalize();
            Path manifestFile = dir.resolve(MANIFEST);
            this.manifest = read(dir, manifestFile);
            Read m = new Read(MANIFEST, manifestFile, Schemas.PACKAGE, manifest);
            documents.add(m);
            if (m.report().valid()) {
                for (Object d : manifest.getJsonArray("dependencies", new JsonArray())) {
                    String name = ((JsonObject) d).getString("name");
                    if (declared.putIfAbsent(name, ((JsonObject) d).getString("version")) != null) declaredTwice.add("dependency '" + name + "' is declared twice");
                }
            }
            Path lockFile = dir.resolve(LOCK);
            if (Files.isRegularFile(lockFile)) {
                this.lock = new Read(LOCK, lockFile, Schemas.LOCK, parsed(dir, lockFile, () -> Documents.yaml(utf8(lockFile))));
                documents.add(lock);
                if (lock.report().valid()) {
                    for (Object e : lock.document().getJsonArray("dependencies")) {
                        JsonObject entry = (JsonObject) e;
                        locked.add(new Locked(entry.getString("name"), entry.getString("version"), entry.getString("content"),
                                entry.getString("repository"), entry.getString("commit")));
                    }
                }
            } else {
                this.lock = null;
            }
        }

        /**
         * Every folder below {@code folder} ({@code depth} deep) with its name checked, and every YAML in them; never below a folder
         * too deep, and never {@code .git} at the root.
         */
        void walk(Path folder, int depth) throws IOException {
            List<Path> entries;
            try (Stream<Path> s = Files.list(folder)) {
                entries = s.toList();
            }
            for (Path p : entries) {
                String name = p.getFileName().toString();
                if (depth == 0 && name.equals(GIT)) continue;
                if (Files.isDirectory(p)) {
                    String path = path(dir, p);
                    int deep = depth + 1;
                    if (deep > MAX_DEPTH) {
                        layout.put(path, path + ": " + deep + " folders deep, at most " + MAX_DEPTH);   // its own folders are not read
                        continue;
                    }
                    if (!SLUG.matcher(name).matches()) layout.put(path, path + ": folder name '" + name + "' is not a slug");
                    folders.add(path);
                    walk(p, deep);
                } else if (name.endsWith(".yaml") || name.endsWith(".yml")) {
                    yamls.add(p);
                }
            }
        }

        /**
         * Each YAML but the root's {@code package.yaml} by its kind {@code system} first, whatever its name: a system file, of which
         * nothing else is read. Then each by its name, then by its kind; a kind-less one, or one that does not read, is a problem
         * unless a flow or test names it.
         */
        void classify() {
            yamls.sort(Comparator.comparing(f -> path(dir, f)));
            Map<Path, Object> kindless = new LinkedHashMap<>();             // a file → its kind value, null without one
            Map<Path, RuntimeException> unread = new LinkedHashMap<>();    // a file → why it does not read
            for (Path file : yamls) {
                String path = path(dir, file);
                String name = file.getFileName().toString();
                boolean atRoot = path.equals(name);
                if (name.equals(MANIFEST) && atRoot) continue;   // read as the manifest
                JsonObject d;
                RuntimeException notADocument = null;
                try {
                    d = Documents.read(file);
                } catch (IllegalArgumentException | UncheckedIOException why) {
                    d = null;
                    notADocument = why;
                }
                if (d != null && SYSTEM.equals(d.getValue("kind"))) {
                    systemFiles.add(path);
                } else if (name.equals(MANIFEST)) {
                    misplaced.add(path + ": a package.yaml belongs at the package root only");
                } else if (name.equals(FOLDER)) {
                    if (atRoot) misplaced.add(path + ": a folder.yaml describes the folder it lies in, never the package root");
                    else if (d == null) throw unreadable(dir, file, notADocument);
                    else folder(path, d);
                } else if (d == null) {
                    unread.put(file, notADocument);
                } else {
                    Object kind = d.getValue("kind");
                    if ("endpoint".equals(kind)) byId(file, path, d, Schemas.ENDPOINT, endpoints, endpointFiles);
                    else if ("flow".equals(kind)) byId(file, path, d, Schemas.FLOW, flows, flowFiles);
                    else if ("test".equals(kind)) documents.add(new Read(path, file, Schemas.TEST, d));
                    else if ("package".equals(kind)) misplaced.add(path + ": kind 'package' belongs in package.yaml at the package root only");
                    else if ("folder".equals(kind)) misplaced.add(path + ": kind 'folder' belongs in a file named folder.yaml");
                    else kindless.put(file, kind);
                }
            }
            sameTitles();
            Named named = named();
            kindless.forEach((file, kind) -> {
                if (!named.names(file)) {
                    misplaced.add(path(dir, file) + " at '/kind': " + (kind == null ? "no kind" : "unknown kind '" + kind + "'")
                            + ": a YAML is an endpoint, a flow or a test by its kind, or a file a flow or a test names");
                }
            });
            unread.forEach((file, why) -> {
                if (!named.names(file)) throw unreadable(dir, file, why);
            });
        }

        /**
         * Two flows of the package whose titles are the same by {@link #fold}: one problem naming both files. A flow without a
         * title, or with one that is not text, is its schema's problem and is passed over here.
         */
        private void sameTitles() {
            Map<String, String> byFold = new HashMap<>();
            flows.forEach((id, flow) -> {
                if (!(flow.getValue("title") instanceof String title)) return;
                String earlier = byFold.putIfAbsent(fold(title), id);
                if (earlier != null) {
                    duplicates.add("flow title '" + title + "' is used twice, in " + path(dir, flowFiles.get(earlier)) + " and in "
                            + path(dir, flowFiles.get(id)) + ": a title is unique in its package, without regard to case, width or repeated spaces");
                }
            });
        }

        /** A folder.yaml: read by the folder schema, its folder's namespace and description; a namespace a second folder declares is a duplicate. */
        private void folder(String path, JsonObject d) {
            documents.add(new Read(path, dir.resolve(path), Schemas.FOLDER, d));
            folderDocs.put(path.substring(0, path.lastIndexOf('/')), d);
            if (d.getValue("namespace") instanceof String namespace) {
                String earlier = namespaces.put(namespace, path);
                if (earlier != null) duplicates.add("namespace '" + namespace + "' is declared twice, in " + earlier + " and in " + path);
            }
        }

        /** {@code d} under its id (its file name when it has none); a later file of the same id replaces the earlier one, and is a duplicate. */
        private void byId(Path file, String path, JsonObject d, Schemas schema, Map<String, JsonObject> byId, Map<String, Path> files) {
            documents.add(new Read(path, file, schema, d));
            String id = id(d, file);
            byId.put(id, d);
            Path earlier = files.put(id, file);
            if (earlier != null) duplicates.add(schema.kind() + " id '" + id + "' is declared twice, in " + path(dir, earlier) + " and in " + path);
        }

        /**
         * The files the flows and tests that passed their schema name: a step's {@code stylesheet} or {@code schema}, a case's
         * {@code send}, a mock's {@code reply} — each a path from the root — and a mock's {@code files} or {@code messages}, a path from
         * the root whose last segment is a glob over the file names of its folder (as the mock feeds them).
         */
        private Named named() {
            Named named = new Named(root, new HashSet<>(), new HashMap<>());
            for (Read r : documents) {
                if (!r.report().valid()) continue;
                if (r.schema() == Schemas.FLOW) {
                    for (WrittenStep step : writtenSteps(r.document())) {
                        named.stepFile(step.entry().getValue("stylesheet"));
                        named.stepFile(step.entry().getValue("schema"));
                    }
                } else if (r.schema() == Schemas.TEST) {
                    named.mocks(r.document().getJsonObject("mocks", new JsonObject()));
                    JsonArray cases = r.document().getJsonArray("cases", new JsonArray());
                    for (int i = 0; i < cases.size(); i++) {
                        named.file(cases.getJsonObject(i).getValue("send"));
                        named.mocks(cases.getJsonObject(i).getJsonObject("mocks", new JsonObject()));
                    }
                }
            }
            return named;
        }
    }

    /** The files a package's flows and tests name: by path and by glob, each absolute and normalised. */
    private record Named(Path root, Set<Path> files, Map<Path, List<PathMatcher>> globs) {

        void stepFile(Object reference) {
            if (reference instanceof String path && dependencyOf(path).isEmpty()) file(path);
        }

        void file(Object reference) {
            if (reference instanceof String path) localPath(root, path).ifPresent(files::add);
        }

        void mocks(JsonObject mocks) {
            for (String endpoint : mocks.fieldNames()) {
                JsonObject behaviour = mocks.getJsonObject(endpoint);
                file(behaviour.getValue("reply"));
                glob(behaviour.getValue("files"));
                glob(behaviour.getValue("messages"));
            }
        }

        void glob(Object reference) {
            if (!(reference instanceof String glob)) return;
            int name = glob.lastIndexOf('/') + 1;
            localPath(root, glob.substring(0, name)).ifPresent(folder -> {
                try {
                    PathMatcher matcher = folder.getFileSystem().getPathMatcher("glob:" + glob.substring(name));
                    globs.computeIfAbsent(folder, ignored -> new ArrayList<>()).add(matcher);
                } catch (PatternSyntaxException notAGlob) {
                    // A malformed pattern names no file. The mock reports it when starting its feed.
                }
            });
        }

        boolean names(Path file) {
            Path absolute = file.toAbsolutePath().normalize();
            return files.contains(absolute) || globs.getOrDefault(absolute.getParent(), List.of()).stream()
                    .anyMatch(matcher -> matcher.matches(absolute.getFileName()));
        }

    }

    private static Optional<Path> localPath(Path root, String reference) {
        try {
            return Optional.of(root.resolve(reference).normalize());
        } catch (InvalidPathException invalid) {
            return Optional.empty();
        }
    }

    /** A title as it is compared: NFKC, lower case, each run of white space one space, trimmed. */
    static String fold(String title) {
        String folded = Normalizer.normalize(title, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return SPACES.matcher(folded).replaceAll(" ").strip();
    }

    /** {@code file} as a document; one that does not parse or cannot be read is refused naming its path relative to {@code dir}. */
    private static JsonObject read(Path dir, Path file) {
        return parsed(dir, file, () -> Documents.read(file));
    }

    /** What {@code parse} reads of {@code file}; a file that does not parse or cannot be read is refused as {@link #read} refuses it. */
    private static JsonObject parsed(Path dir, Path file, java.util.function.Supplier<JsonObject> parse) {
        try {
            return parse.get();
        } catch (IllegalArgumentException | UncheckedIOException unreadable) {
            throw unreadable(dir, file, unreadable);
        }
    }

    /** {@code file} as UTF-8 text; a file that cannot be read, or is not UTF-8, is an {@link UncheckedIOException}. */
    private static String utf8(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException unreadable) {   // not UTF-8 (MalformedInputException), or a read failure
            throw new UncheckedIOException(unreadable);
        }
    }

    private static IllegalArgumentException unreadable(Path dir, Path file, RuntimeException unreadable) {
        String why = unreadable instanceof UncheckedIOException io ? "cannot be read (" + io.getCause().getClass().getSimpleName() + ")" : unreadable.getMessage();
        return new IllegalArgumentException(path(dir, file) + ": " + why, unreadable);
    }

    private static String id(JsonObject document, Path file) {
        return document.getString("id", file.getFileName().toString());
    }

    /** A document's {@code schemaVersion}, 1 when it has none that is a number. */
    public static int schemaVersion(JsonObject document) {
        return document.getValue("schemaVersion") instanceof Number n ? n.intValue() : 1;
    }

    /**
     * The connection keys the flow document {@code flow} of {@code schemaVersion: 2} names, each once, in file order: its
     * sender's, then each send step's, its processes' included. Empty for a flow of {@code schemaVersion: 1}.
     */
    public static List<String> connections(JsonObject flow) {
        Set<String> keys = new LinkedHashSet<>();
        if (schemaVersion(flow) != 2) return List.of();
        if (flow.getValue("from") instanceof JsonObject from && from.getValue("connection") instanceof String key) keys.add(key);
        for (WrittenStep step : writtenSteps(flow)) {
            if ("to".equals(step.entry().getValue("type")) && step.entry().getValue("connection") instanceof String key) keys.add(key);
        }
        return List.copyOf(keys);
    }

    /**
     * What a test of the flow document {@code flow} of {@code schemaVersion: 2} may mock and expect sends to, each once, in file
     * order: its connection keys ({@link #connections}) and, for each send step of the internal adapter, {@code direct:<address>}.
     */
    public static List<String> mockable(JsonObject flow) {
        Set<String> keys = new LinkedHashSet<>(connections(flow));
        for (WrittenStep step : writtenSteps(flow)) {
            JsonObject entry = step.entry();
            if ("to".equals(entry.getValue("type")) && DIRECT.equals(entry.getValue("adapter")) && entry.getValue("settings") instanceof JsonObject settings
                    && settings.getValue("address") instanceof String address) {
                keys.add(DIRECT + ":" + address);
            }
        }
        return List.copyOf(keys);
    }

    /**
     * What a test of the flow document {@code flow} of {@code schemaVersion: 2} may mock and expect sends to: what it may mock
     * ({@link #mockable}), and what each flow of this package that it calls, at the address that flow's sender serves, may,
     * through every call: a call runs for real inside the case, its sends the case's.
     */
    private Set<String> throughCalls(JsonObject flow) {
        Map<String, JsonObject> served = new HashMap<>();   // by address: the flow of this package fed by calls to it
        for (JsonObject f : flows.values()) {
            if (schemaVersion(f) == 2 && f.getValue("from") instanceof JsonObject from && DIRECT.equals(from.getValue("adapter"))
                    && from.getValue("settings") instanceof JsonObject settings && settings.getValue("address") instanceof String address) {
                served.putIfAbsent(address, f);
            }
        }
        Set<String> keys = new LinkedHashSet<>();
        Deque<JsonObject> reached = new ArrayDeque<>(List.of(flow));
        Set<JsonObject> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        while (!reached.isEmpty()) {
            JsonObject f = reached.pop();
            if (!seen.add(f)) continue;
            for (String key : mockable(f)) {
                keys.add(key);
                JsonObject called = key.startsWith(DIRECT + ":") ? served.get(key.substring(DIRECT.length() + 1)) : null;
                if (called != null) reached.push(called);
            }
        }
        return Set.copyOf(keys);
    }

    /** {@code key}'s value when it is a string, else empty. */
    private static Optional<String> text(JsonObject document, String key) {
        return document.getValue(key) instanceof String s ? Optional.of(s) : Optional.empty();
    }

    /** {@code file} from {@code dir}, {@code /}-separated: no path this class shows is absolute. */
    private static String path(Path dir, Path file) {
        return dir.relativize(file).toString().replace(File.separatorChar, '/');
    }

    public String name() { return manifest.getString("name"); }

    /** The package's title as {@code package.yaml} gives it; null when it gives none, which {@link #problems()} names. */
    public String title() { return manifest.getValue("title") instanceof String title ? title : null; }

    public Set<String> endpointIds() { return endpoints.keySet(); }

    public List<String> flowIds() { return List.copyOf(flows.keySet()); }

    /** {@code package.yaml} as loaded: a copy, the caller's to change. */
    public JsonObject manifest() { return manifest.copy(); }

    /** Every endpoint document by its id, in path order: copies, the caller's to change. */
    public Map<String, JsonObject> endpoints() { return copies(endpoints); }

    /**
     * The path from the package root of every system file the package carries, sorted: a YAML whose top-level {@code kind} is
     * {@code system}, whatever its name. Nothing else of such a file is read; a package that carries one is refused where it is
     * submitted ({@link #systemFileProblems()}).
     */
    public List<String> systemFiles() { return systemFiles; }

    /** One problem per system file ({@link #systemFiles()}), in path order: its path, and that a system is set in the environment. */
    public List<String> systemFileProblems() {
        return systemFiles.stream().map(path -> path + ": " + SYSTEM_FILE).toList();
    }

    /** Every flow document by its id, in path order: copies, the caller's to change. */
    public Map<String, JsonObject> flows() { return copies(flows); }

    /** Every folder below the package root, sorted by path; one more than four deep is not listed (a problem says so). */
    public List<Folder> folders() { return folders; }

    /** Every endpoint, flow and test document and every system file, sorted by path. */
    public List<Artifact> artifacts() { return artifacts; }

    /**
     * The file the flow {@code id} was read from, wherever it lies and whatever it is called; the steps' file references resolve
     * against the package root, not its folder.
     *
     * @throws IllegalArgumentException no flow of this package has the id
     */
    public Path flowFile(String id) {
        Path file = flowFiles.get(id);
        if (file == null) throw new IllegalArgumentException("no flow '" + id + "' in this package " + flowFiles.keySet());
        return file;
    }

    /**
     * The title of the flow {@code id} as its file gives it; null when it gives none, which {@link #problems()} names.
     *
     * @throws IllegalArgumentException no flow of this package has the id
     */
    public String flowTitle(String id) {
        JsonObject flow = flows.get(id);
        if (flow == null) throw new IllegalArgumentException("no flow '" + id + "' in this package " + flows.keySet());
        return flow.getValue("title") instanceof String title ? title : null;
    }

    private static Map<String, JsonObject> copies(Map<String, JsonObject> documents) {
        Map<String, JsonObject> copies = new LinkedHashMap<>();
        documents.forEach((id, d) -> copies.put(id, d.copy()));
        return copies;
    }

    /**
     * Everything wrong with the package, empty when nothing is: first the layout — a folder name that is no slug, a folder more than
     * four deep (one line on the shallowest) — in path order; then every document against its kind's schema, each problem as
     * {@code <file> at '<JSON pointer>': <message>} with the file relative to the package directory (a flow that still sets
     * {@code onFailure} is told {@link #ON_FAILURE_GONE} there, not that the key is unknown, and each {@code route} with {@code prop}
     * is told {@link #ROUTE_PROP_GONE} once, at its {@code prop}, and nothing else from inside it); then a {@code package.yaml} or
     * {@code folder.yaml} out of its place and a YAML of no known kind that no flow or test names ({@code <file> at '/kind': …});
     * then each endpoint or flow id, or folder namespace, that a second file declares again (only the later file is kept); then
     * {@link #crossCheck()}.
     */
    public List<String> problems() {
        List<String> problems = new ArrayList<>(layout);
        for (Read r : documents) {
            List<String> oldRoutes = r.schema() == Schemas.FLOW ? propRoutes(r.document()) : List.of();
            for (Schemas.Problem p : r.report().problems()) {
                if (oldRoutes.stream().anyMatch(at -> p.path().equals(at) || p.path().startsWith(at + "/"))) continue;
                boolean gone = r.schema() == Schemas.FLOW && p.path().equals("/onFailure");
                problems.add(r.path() + " at '" + p.path() + "': " + (gone ? ON_FAILURE_GONE : p.message()));
            }
            for (String oldRoute : oldRoutes) problems.add(r.path() + " at '" + oldRoute + "/prop': " + ROUTE_PROP_GONE);
        }
        problems.addAll(misplaced);
        problems.addAll(duplicates);
        problems.addAll(lockProblems());
        problems.addAll(crossCheck());
        return List.copyOf(problems);
    }

    /**
     * The JSON pointer of each {@code route} with {@code prop} in the flow {@code flow}, in its steps, its processes' steps and the
     * steps of every way, at any depth, in document order; an old route inside another is not listed apart, since the outer one's
     * problem covers it.
     */
    private static List<String> propRoutes(JsonObject flow) {
        List<String> found = new ArrayList<>();
        propRoutes(flow.getValue("steps"), "/steps", found);
        if (flow.getValue("processes") instanceof JsonObject processes) {
            for (String name : processes.fieldNames()) {
                if (processes.getValue(name) instanceof JsonObject process) propRoutes(process.getValue("steps"), "/processes/" + pointerToken(name) + "/steps", found);
            }
        }
        return found;
    }

    private static void propRoutes(Object steps, String at, List<String> found) {
        if (!(steps instanceof JsonArray list)) return;
        for (int i = 0; i < list.size(); i++) {
            if (!(list.getValue(i) instanceof JsonObject step) || !"route".equals(step.getValue("type"))) continue;
            String here = at + "/" + i;
            if (step.containsKey("prop")) {
                found.add(here);
                continue;
            }
            if (step.getValue("routes") instanceof JsonArray ways) {
                for (int w = 0; w < ways.size(); w++) {
                    if (ways.getValue(w) instanceof JsonObject way) propRoutes(way.getValue("steps"), here + "/routes/" + w + "/steps", found);
                }
            }
            if (step.getValue("otherwise") instanceof JsonObject otherwise) propRoutes(otherwise.getValue("steps"), here + "/otherwise/steps", found);
        }
    }

    /** {@code name} as one token of a JSON pointer: {@code ~} as {@code ~0}, {@code /} as {@code ~1}. */
    private static String pointerToken(String name) {
        return name.replace("~", "~0").replace("/", "~1");
    }

    /**
     * {@code package.yaml}'s dependencies against {@code package.lock}, once both passed their schemas: a name declared
     * twice, the package declaring itself (the shortest cycle), declared dependencies without a lock, a lock entry package.yaml
     * does not declare or declares at another version, a name the lock pins twice (once per name; each entry is compared),
     * and a declared dependency the lock does not pin. A lock with an entry that pins no repository or no commit is told to be
     * written again with {@code rail8 lock}, beside its schema's problems.
     */
    private List<String> lockProblems() {
        List<String> problems = new ArrayList<>(declaredTwice);
        if (declared.containsKey(name())) problems.add("dependency cycle: " + name() + " -> " + name());
        if (lock == null) {
            if (!declared.isEmpty()) problems.add("package.yaml declares dependencies " + declared.keySet() + ", package.lock is missing");
            return problems;
        }
        if (!lock.report().valid() && unpinnedCommits(lock.document())) {
            problems.add("package.lock does not pin each dependency's repository and commit: write it again with rail8 lock");
        }
        if (!documents.getFirst().report().valid() || !lock.report().valid()) return problems;   // their schema problems say it
        Set<String> pinned = new HashSet<>();
        Set<String> twice = new LinkedHashSet<>();
        for (Locked l : lock()) {
            if (!pinned.add(l.name())) twice.add(l.name());   // every entry is compared with package.yaml
            String version = declared.get(l.name());
            if (version == null) problems.add("package.lock pins " + l.name() + " " + l.version() + ", which package.yaml does not declare");
            else if (!version.equals(l.version())) problems.add("package.lock pins " + l.name() + " " + l.version() + ", package.yaml declares " + version);
        }
        twice.forEach(n -> problems.add("package.lock pins '" + n + "' twice"));
        declared.forEach((name, version) -> {
            if (!pinned.contains(name)) problems.add("package.yaml declares " + name + " " + version + ", package.lock does not pin it");
        });
        return problems;
    }

    /** Whether an entry of the lock {@code document} is an object without a repository or a commit. */
    private static boolean unpinnedCommits(JsonObject document) {
        if (!(document.getValue("dependencies") instanceof JsonArray entries)) return false;
        for (Object e : entries) {
            if (e instanceof JsonObject entry && (!entry.containsKey("repository") || !entry.containsKey("commit"))) return true;
        }
        return false;
    }

    /** Every entry of {@code package.lock} in its order, when it passed its schema; empty without one, or when it did not. */
    public List<Locked> lock() {
        return locked;
    }

    /**
     * The package a step's file reference names: {@code <name>} of {@code <name>:<path>}, a package name before the first
     * {@code /}; empty for a path from the package root.
     */
    public static Optional<String> dependencyOf(String reference) {
        Matcher m = DEPENDENCY.matcher(reference);
        return m.lookingAt() ? Optional.of(m.group(1)) : Optional.empty();
    }

    /**
     * The content digest of the package in {@code dir}, what {@code package.lock} pins: {@code sha256:} and the lower-case hex
     * SHA-256 over the UTF-8 lines {@code rail8-package-content 1} and {@code file <path> <sha256>} for every regular file below
     * {@code dir}, sorted by its {@code /}-separated path, each line ended by {@code \n}. The files decide — not the archive they
     * came in, their modification times or empty folders. {@code .git} at the root, a clone's folder or a worktree's file, is
     * not read.
     *
     * @throws IOException {@code dir} cannot be walked or a file read
     */
    public static String content(Path dir) throws IOException {
        Map<String, Path> files = new TreeMap<>();
        Path git = dir.resolve(GIT);
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path folder, BasicFileAttributes attributes) {
                return folder.equals(git) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (!file.equals(git) && Files.isRegularFile(file)) files.put(path(dir, file), file);   // a link to a file counts as the file
                return FileVisitResult.CONTINUE;
            }
        });
        MessageDigest digest = sha256();
        digest.update("rail8-package-content 1\n".getBytes(StandardCharsets.UTF_8));
        for (Map.Entry<String, Path> f : files.entrySet()) {
            String line = "file " + f.getKey() + " " + HexFormat.of().formatHex(sha256().digest(Files.readAllBytes(f.getValue()))) + "\n";
            digest.update(line.getBytes(StandardCharsets.UTF_8));
        }
        return "sha256:" + HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException mandatory) {
            throw new IllegalStateException("SHA-256 is mandatory in every JDK", mandatory);
        }
    }

    /**
     * Problems the schemas cannot see: dangling endpoint (a test's mock or {@code expect.sent} included), missing stylesheet or
     * XSD, test of an unknown flow, missing fixture or feed folder, a file reference that leaves the package, a test case that
     * sends nothing or expects an answer it has no send for, and a step field the flow schema leaves untyped holding a value of
     * the wrong type.
     * Empty = consistent. A line that names a file names it by its path relative to the package directory. Only the flow and test
     * files that passed their schema are read: the schema's problems already say what is wrong with the others, whose shape
     * nothing here may rely on. Their ids still count as present.
     */
    public List<String> crossCheck() {
        List<String> problems = new ArrayList<>();
        for (Read r : documents) {
            if (!r.report().valid()) continue;
            if (r.schema() == Schemas.FLOW) crossCheckFlow(problems, r.file(), r.document());
            else if (r.schema() == Schemas.TEST) crossCheckTest(problems, r.file(), r.document());
        }
        return problems;
    }

    private void crossCheckFlow(List<String> problems, Path file, JsonObject document) {
        String flow = id(document, file);
        boolean named = schemaVersion(document) == 2;   // names connections; its schema refuses an endpoint anywhere
        JsonObject from = document.getJsonObject("from", new JsonObject());
        if (named) literal(problems, file, "flow '" + flow + "' from", from.getJsonObject("settings", new JsonObject()));
        else requireEndpoint(problems, "flow '" + flow + "' from", from.getString("endpoint"));
        for (WrittenStep written : writtenSteps(document)) {
            JsonObject step = written.entry();
            String where = "flow '" + flow + "' " + written.label();
            // a step's fields beyond its type's requirements are untyped in the flow schema: each is read through a type guard
            if (!named) requireEndpoint(problems, where, string(problems, file, where + " endpoint", step.getValue("endpoint")));
            requireStepFile(problems, file, where + " stylesheet", string(problems, file, where + " stylesheet", step.getValue("stylesheet")));
            requireStepFile(problems, file, where + " schema", string(problems, file, where + " schema", step.getValue("schema")));
            if (named) {
                if ("to".equals(step.getValue("type"))) {
                    for (String computed : List.of("by", "connections")) {
                        if (!step.containsKey(computed)) continue;
                        problems.add(relative(file) + ": " + where + " " + computed + ": a computed receiver (by, connections) is not supported yet; name the connection");
                        break;
                    }
                    literal(problems, file, where, step.getJsonObject("settings", new JsonObject()));
                }
                continue;
            }
            Object endpoints = step.getValue("endpoints");
            if (endpoints instanceof JsonObject byValue) {
                for (String k : byValue.fieldNames()) {
                    String what = where + " endpoints." + k;
                    requireEndpoint(problems, what, string(problems, file, what, byValue.getValue(k)));
                }
            } else if (endpoints != null) {
                problems.add(relative(file) + ": " + where + " endpoints must map property values to endpoint ids, was " + endpoints);
            }
        }
    }

    /**
     * Every setting of {@code settings} is literal: a string value that holds {@code ${} is refused, so that rendering the
     * settings, once it ships, changes the meaning of no deployed flow.
     */
    private void literal(List<String> problems, Path file, String where, JsonObject settings) {
        for (String name : settings.fieldNames()) {
            if (settings.getValue(name) instanceof String value && value.contains("${")) {
                problems.add(relative(file) + ": " + where + " settings." + name + ": '${' is not supported yet: every setting is literal");
            }
        }
    }

    /** A step entry of a flow document as written, with the process it is a step of (empty: one of the flow's own {@code steps}). */
    public record WrittenStep(Optional<String> process, JsonObject entry) {

        /** {@code step '<name>'}, or {@code process '<process>' step '<name>'}: how a problem line names the step. */
        public String label() {
            String step = "step '" + name() + "'";
            return process.map(p -> "process '" + p + "' " + step).orElse(step);
        }

        /** The step's name as the flow loads it: its {@code name}, else, for a {@code process} call, the process it calls, else its type. */
        public String name() {
            Object name = entry.getValue("name");
            if (name != null) return String.valueOf(name);
            return String.valueOf("process".equals(entry.getValue("type")) ? entry.getValue("process") : entry.getValue("type"));
        }
    }

    /**
     * The step entries of the flow document {@code flow} as written, each once: its {@code steps}, then the steps of each process
     * under {@code processes}, in file order, whether a step calls the process or not. A router with branches (a {@code route}
     * without {@code prop}) is followed by the steps of its ways in turn, its {@code routes} in order and its {@code otherwise}
     * last, each way's the same way down: depth first, as the flow numbers them. An entry that is not an object is left out (the
     * flow schema refuses it).
     */
    public static List<WrittenStep> writtenSteps(JsonObject flow) {
        List<WrittenStep> written = new ArrayList<>();
        add(written, Optional.empty(), flow.getValue("steps"));
        if (flow.getValue("processes") instanceof JsonObject processes) {
            for (String name : processes.fieldNames()) {
                if (processes.getValue(name) instanceof JsonObject process) add(written, Optional.of(name), process.getValue("steps"));
            }
        }
        return List.copyOf(written);
    }

    private static void add(List<WrittenStep> written, Optional<String> process, Object steps) {
        if (!(steps instanceof JsonArray list)) return;
        for (Object entry : list) {
            if (!(entry instanceof JsonObject step)) continue;
            written.add(new WrittenStep(process, step));
            if (!"route".equals(step.getValue("type"))) continue;   // a route with prop holds no steps: its schema refuses them
            if (step.getValue("routes") instanceof JsonArray ways) {
                for (Object way : ways) {
                    if (way instanceof JsonObject w) add(written, process, w.getValue("steps"));
                }
            }
            if (step.getValue("otherwise") instanceof JsonObject otherwise) add(written, process, otherwise.getValue("steps"));
        }
    }

    /** An untyped field's value when it is a string or absent (null); any other value is a problem naming the file and the field. */
    private String string(List<String> problems, Path file, String what, Object value) {
        if (value == null || value instanceof String) return (String) value;
        problems.add(relative(file) + ": " + what + " must be a string, was " + value);
        return null;
    }

    /**
     * A test's flow exists, its mocks' endpoints and files ({@link #requireMocksExist}) and its cases' sends exist; a case sends,
     * or its flow's from endpoint is fed — {@code files} or {@code messages} in its effective entry, the case's own replacing the
     * document's whole — and a case without a send expects nothing of an answer ({@link #NEEDS_ANSWER}). Nothing about
     * sending is said of a case whose flow is not there or names no from endpoint: the flow's own problem says it.
     */
    private void crossCheckTest(List<String> problems, Path file, JsonObject test) {
        String flow = test.getString("flow");
        JsonObject tested = flows.get(flow);
        int version = schemaVersion(test);
        if (tested == null) problems.add(relative(file) + ": flow '" + flow + "' is not in this package");
        else if (schemaVersion(tested) != version) {
            problems.add(relative(file) + ": a test of schemaVersion " + version + " tests a flow of schemaVersion " + version + "; flow '" + flow
                    + "' is of schemaVersion " + schemaVersion(tested));
        }
        Mocked mocked = new Mocked(version, flow, tested == null || schemaVersion(tested) != 2 ? null : throughCalls(tested));
        Optional<String> from = Optional.ofNullable(tested).map(f -> f.getValue("from")).filter(JsonObject.class::isInstance)
                .map(f -> ((JsonObject) f).getValue(version == 2 ? "connection" : "endpoint")).filter(String.class::isInstance).map(String.class::cast);
        JsonObject mocks = test.getJsonObject("mocks", new JsonObject());
        requireMocksExist(problems, file, mocks, mocked);
        JsonArray cases = test.getJsonArray("cases", new JsonArray());
        for (int i = 0; i < cases.size(); i++) {
            JsonObject c = cases.getJsonObject(i);
            String where = relative(file) + ": case '" + c.getString("name") + "' ";
            requireFile(problems, file, "case '" + c.getString("name") + "' send", c.getString("send"));
            JsonObject caseMocks = c.getJsonObject("mocks", new JsonObject());
            requireMocksExist(problems, file, caseMocks, mocked);
            if (!c.containsKey("send")) {
                from.filter(endpoint -> !fed(caseMocks.getJsonObject(endpoint, mocks.getJsonObject(endpoint, new JsonObject()))))
                        .ifPresent(endpoint -> problems.add(where + "sends nothing: no send and no files/messages feed on '" + endpoint + "'"));
                for (String key : c.getJsonObject("expect").fieldNames()) {
                    String what = NEEDS_ANSWER.get(key);
                    if (what != null) problems.add(where + "expects " + what + " but sends nothing");
                }
            }
            for (String endpoint : c.getJsonObject("expect").getJsonObject("sent", new JsonObject()).fieldNames()) {
                if (version == 2) {
                    if (mocked.names() != null && !mocked.names().contains(endpoint)) {
                        problems.add(where + "expects sends to '" + endpoint + "', which flow '" + flow + "' does not name");
                    }
                } else if (!endpoints.containsKey(endpoint)) {
                    problems.add(relative(file) + ": case '" + c.getString("name") + "' expects sends to endpoint '" + endpoint + "' which is not in this package");
                }
            }
        }
    }

    private void requireEndpoint(List<String> problems, String where, String id) {
        if (id != null && !endpoints.containsKey(id)) problems.add(where + ": endpoint '" + id + "' is not in this package");
    }

    /**
     * What a test may mock: of {@code schemaVersion} 1 the package's endpoints; of 2 what its flow {@code flow} names, {@code names}
     * (null when that flow is not there or of another version: its own problem says so).
     */
    private record Mocked(int version, String flow, Set<String> names) {}

    /**
     * Each mock's endpoint exists, or what it keys is one its flow names, its {@code reply} fixture exists, and the folder its
     * {@code files} or {@code messages} feed from.
     */
    private void requireMocksExist(List<String> problems, Path testFile, JsonObject mocks, Mocked mocked) {
        for (String endpoint : mocks.fieldNames()) {
            if (mocked.version() == 2) {
                if (mocked.names() != null && !mocked.names().contains(endpoint)) {
                    problems.add(relative(testFile) + ": mock for '" + endpoint + "', which flow '" + mocked.flow() + "' does not name");
                }
            } else if (!SLUG.matcher(endpoint).matches()) {
                problems.add(relative(testFile) + ": mock for '" + endpoint + "', which is no endpoint id: a test of schemaVersion 1 keys its mocks by endpoint id");
            } else if (!endpoints.containsKey(endpoint)) {
                problems.add(relative(testFile) + ": mock for endpoint '" + endpoint + "' which is not in this package");
            }
            JsonObject behaviour = mocks.getJsonObject(endpoint);
            if (behaviour.containsKey("reply")) requireFile(problems, testFile, "mock '" + endpoint + "' reply", behaviour.getString("reply"));
            for (String feed : FEEDS) requireFolder(problems, testFile, "mock '" + endpoint + "' " + feed, behaviour.getString(feed));
        }
    }

    /** Whether a mock's behaviour feeds a consumer. */
    private static boolean fed(JsonObject behaviour) {
        return FEEDS.stream().anyMatch(behaviour::containsKey);
    }

    /**
     * A feed's glob reads its literal parent folder — everything before its last {@code /}, read as a plain path, the package root
     * without one, as the mock lists it — which is a folder in the package; the glob itself is never compiled here (a malformed
     * one is the mock's to refuse where it feeds).
     */
    private void requireFolder(List<String> problems, Path namingFile, String what, String glob) {
        if (glob == null) return;
        Optional<Path> folder = localPath(root, glob.substring(0, glob.lastIndexOf('/') + 1));
        if (folder.filter(path -> path.startsWith(root) && Files.isDirectory(path)).isEmpty()) {
            problems.add(relative(namingFile) + ": " + what + " '" + glob + "' feeds from a folder that is not in the package");
        }
    }

    /**
     * A step's stylesheet or schema: {@code <dep>:<path>} names a package package.yaml declares and stays inside it — its
     * file is the node's to find — and any other reference is a path from the package root ({@link #requireFile}).
     */
    private void requireStepFile(List<String> problems, Path namingFile, String what, String reference) {
        Optional<String> dependency = reference == null ? Optional.empty() : dependencyOf(reference);
        if (dependency.isEmpty()) {
            requireFile(problems, namingFile, what, reference);
            return;
        }
        String dep = dependency.get();
        if (!declared.containsKey(dep)) {
            problems.add(relative(namingFile) + ": " + what + " '" + reference + "' names package '" + dep + "', which package.yaml does not declare");
        } else {
            Optional<Path> target = localPath(root, reference.substring(dep.length() + 1));
            if (target.isEmpty()) problems.add(relative(namingFile) + ": " + what + " '" + reference + "' is not a valid file path");
            else if (!target.get().startsWith(root)) problems.add(relative(namingFile) + ": " + what + " '" + reference + "' leaves package " + dep);
        }
    }

    /**
     * A stylesheet, schema or fixture reference is a path from the package root, whichever file names it;
     * one that normalises outside the package leaves it, whether or not a file is there.
     */
    private void requireFile(List<String> problems, Path namingFile, String what, String reference) {
        if (reference == null) return;
        Optional<Path> target = localPath(root, reference);
        if (target.isEmpty()) problems.add(relative(namingFile) + ": " + what + " '" + reference + "' is not a valid file path");
        else if (!target.get().startsWith(root)) problems.add(relative(namingFile) + ": " + what + " '" + reference + "' leaves the package");
        else if (!Files.isRegularFile(target.get())) problems.add(relative(namingFile) + ": " + what + " '" + reference + "' does not exist");
    }

    /** A file of this package by its path relative to the package directory: no problem line carries an absolute path. */
    private String relative(Path file) {
        return path(dir, file);
    }

    @Override
    public String toString() { return "package " + name() + " at " + dir; }
}
