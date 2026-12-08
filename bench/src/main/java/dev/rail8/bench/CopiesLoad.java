package dev.rail8.bench;

import dev.rail8.runtime.node.Node;
import dev.rail8.runtime.node.NodeConfig;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.PersonIdent;

/**
 * Working copies saved at the pool's cap beside the bench's flow: a second node on the run's database, with
 * {@code RAIL8_COPIES_DIR}, whose admin API {@value #DEVELOPERS} developers call. Each overwrites the same file of
 * {@value #FILE_BYTES} bytes in a copy of its own, two contents that do not compress in turn, as fast as the copies take them:
 * after a 429 it saves again once {@code Retry-After} passed, after a 503 at once. The pool's rate of 32 MiB a minute binds,
 * not a person's. {@code BENCH_COPIES} picks what happens beside that, {@link #DISTURBANCE} into the load:
 *
 * <ul>
 *   <li>{@code saves}: nothing more;</li>
 *   <li>{@code checkpoint}: one {@code CHECKPOINT} on a connection of the bench's;</li>
 *   <li>{@code cold}: a cold fill, each developer opening a copy of a repository the node's cache has never held, as large as
 *       the mapping corpus, and reading every file of it.</li>
 * </ul>
 *
 * <p>The load runs from {@link #start} for the duration it is given and records what it did ({@link #stop}).
 */
final class CopiesLoad {

    /** What runs beside the saves. */
    enum Mode { SAVES, CHECKPOINT, COLD }

    static final int DEVELOPERS = 4;
    static final int FILE_BYTES = 1 << 20;
    /** When the checkpoint or the cold fill comes, as a share of the load's duration. */
    static final double DISTURBANCE = 1.0 / 3;
    static final String KEY = "rail8k_" + "b".repeat(43);
    static final String PASSWORD = "a bench password of its own";
    static final String SAVED = "bench-copies";
    static final String COLD = "bench-corpus";
    /** The most bytes of files one bulk read asks for. */
    static final long READ_BYTES = 3L << 20;

    private final Mode mode;
    private final Pool pool;
    private final Node node;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final int admin;
    private final List<String> developers = new ArrayList<>();
    private final List<Thread> threads = new ArrayList<>();
    private final AtomicLong saves = new AtomicLong();
    private final AtomicLong savedBytes = new AtomicLong();
    private final AtomicLong tooFast = new AtomicLong();
    private final AtomicLong busy = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();
    private final AtomicReference<String> firstError = new AtomicReference<>();
    private final JsonObject disturbance = new JsonObject();
    private volatile boolean stopping;
    private long startedNanos;
    private long endedNanos;

    /** {@code BENCH_COPIES}: the load's mode, or null when the run saves no copy. */
    static Mode fromEnv() {
        String raw = System.getenv("BENCH_COPIES");
        if (raw == null || raw.isEmpty() || raw.equals("off")) return null;
        return switch (raw) {
            case "saves" -> Mode.SAVES;
            case "checkpoint" -> Mode.CHECKPOINT;
            case "cold" -> Mode.COLD;
            default -> throw new IllegalArgumentException("BENCH_COPIES must be off, saves, checkpoint or cold, was '" + raw + "'");
        };
    }

    private CopiesLoad(Mode mode, Pool pool, Node node) {
        this.mode = mode;
        this.pool = pool;
        this.node = node;
        this.admin = node.adminPort();
    }

    /**
     * Starts the second node in {@code data} on the database of {@code o}, reading the bench's repositories {@code repos} as the
     * first node does (it installs what the pool deployed), with the repositories of the saves and the cold fill added there;
     * makes its administrator and developers and sets the copies' pool. The run's tables were emptied before: nothing of an
     * earlier run is left.
     */
    static CopiesLoad prepare(Mode mode, NodeBenchMain.Options o, Vertx vertx, Pool pool, Path data, Path repos, Path corpus) throws Exception {
        commit(repos.resolve(SAVED), Map.of("package.yaml", "kind: package\nname: bench-copies\n".getBytes()));
        if (mode == Mode.COLD) commit(repos.resolve(COLD), corpus(corpus));
        Map<String, String> env = new HashMap<>(Map.ofEntries(Map.entry("RAIL8_ENV", "dev"), Map.entry("RAIL8_NODE_ID", "node-copies"),
                Map.entry("RAIL8_JOURNAL_KEY", NodeBenchMain.JOURNAL_KEY), Map.entry("RAIL8_SECRETS_KEY", NodeBenchMain.SECRETS_KEY),
                Map.entry("RAIL8_GIT_BASE", repos.toUri().toString()), Map.entry("RAIL8_ADMIN_TOKEN", KEY),
                Map.entry("RAIL8_ADMIN_PORT", "0"), Map.entry("RAIL8_PEER_PORT", "0"), Map.entry("RAIL8_HTTP_PORT", "0"),
                Map.entry("RAIL8_DATA_DIR", Files.createDirectories(data.resolve("node")).toString()),
                Map.entry("RAIL8_COPIES_DIR", data.resolve("cache").toString()),
                Map.entry("RAIL8_PG_HOST", o.host()), Map.entry("RAIL8_PG_PORT", String.valueOf(o.port())), Map.entry("RAIL8_PG_DATABASE", o.db()),
                Map.entry("RAIL8_PG_USER", o.user()), Map.entry("RAIL8_PG_PASSWORD", o.password()), Map.entry("RAIL8_PG_POOL_SIZE", "4")));
        Node node = Node.start(NodeConfig.from(env), vertx, ctx -> List.of(), List.of(), List.of());
        CopiesLoad load = new CopiesLoad(mode, pool, node);
        try {
            String root = load.person(KEY, "root", "administrator");
            load.call(root, "POST", "/admin/copies/-/pool", new JsonObject().put("state", "open").put("base", repos.toUri().toString())
                    .put("folder", "").put("branch", "refs/heads/main"), 200);
            for (int i = 1; i <= DEVELOPERS; i++) load.developers.add(load.person(root, "dev" + i, "developer"));
            return load;
        } catch (Exception failed) {
            node.close();
            throw failed;
        }
    }

    /** Saves for {@code duration} from now, and runs the mode's disturbance {@link #DISTURBANCE} into it. */
    void start(Duration duration) {
        startedNanos = System.nanoTime();
        long end = startedNanos + duration.toNanos();
        for (String session : developers) {
            long copy = call(session, "POST", "/admin/copies", new JsonObject().put("repository", SAVED), 201).getLong("id");
            threads.add(Thread.ofVirtual().start(() -> save(session, copy, end)));
        }
        if (mode != Mode.SAVES) {
            long at = startedNanos + (long) (duration.toNanos() * DISTURBANCE);
            threads.add(Thread.ofVirtual().start(() -> {
                pause(at);
                if (!stopping) disturb();
            }));
        }
    }

    /** Stops the load, closes the second node and answers the record of what the load did. */
    JsonObject stop() throws Exception {
        stopping = true;
        for (Thread t : threads) t.join();
        endedNanos = System.nanoTime();
        node.close();
        double seconds = (endedNanos - startedNanos) / 1e9;
        return new JsonObject().put("mode", mode.name().toLowerCase(java.util.Locale.ROOT)).put("developers", DEVELOPERS).put("fileBytes", FILE_BYTES)
                .put("seconds", seconds).put("saves", saves.get()).put("savedBytes", savedBytes.get())
                .put("savedMiBPerMinute", savedBytes.get() / (double) (1 << 20) / (seconds / 60)).put("tooFast", tooFast.get()).put("busy", busy.get())
                .put("errors", errors.get()).put("firstError", firstError.get()).put("disturbance", disturbance);
    }

    /** One developer's saves of the same file until {@code end}: the two contents in turn, each seen as the last answer said. */
    private void save(String session, long copy, long end) {
        Random random = new Random(copy);
        String[] contents = new String[2];
        for (int i = 0; i < 2; i++) {
            byte[] bytes = new byte[FILE_BYTES];
            random.nextBytes(bytes);
            contents[i] = Base64.getEncoder().encodeToString(bytes);
        }
        Object seen = null;
        int turn = 0;
        while (!stopping && System.nanoTime() < end) {
            JsonObject body = new JsonObject().put("path", "load.bin").put("seen", seen).put("base64", contents[turn]);
            HttpResponse<String> answer = send(session, "POST", "/admin/copies/" + copy + "/-/save", body);
            if (answer == null) continue;
            switch (answer.statusCode()) {
                case 200 -> {
                    seen = new JsonObject(answer.body()).getString("tag");
                    turn = 1 - turn;
                    saves.incrementAndGet();
                    savedBytes.addAndGet(FILE_BYTES);
                }
                case 429 -> {
                    tooFast.incrementAndGet();
                    long wait = answer.headers().firstValueAsLong("retry-after").orElse(1);
                    pause(Math.min(end, System.nanoTime() + Duration.ofSeconds(wait).toNanos()));
                }
                case 503 -> busy.incrementAndGet();
                default -> failed(answer.statusCode() + " " + answer.body());
            }
        }
    }

    private void disturb() {
        long from = System.nanoTime();
        try {
            if (mode == Mode.CHECKPOINT) {
                pool.query("checkpoint").execute().await();
                disturbance.put("checkpointSeconds", (System.nanoTime() - from) / 1e9);
            } else {
                List<Thread> fills = new ArrayList<>();
                AtomicLong files = new AtomicLong();
                AtomicLong bytes = new AtomicLong();
                for (String session : developers) fills.add(Thread.ofVirtual().start(() -> fill(session, files, bytes)));
                for (Thread t : fills) t.join();
                disturbance.put("coldFillSeconds", (System.nanoTime() - from) / 1e9).put("coldFillFiles", files.get()).put("coldFillBytes", bytes.get());
            }
        } catch (Exception e) {
            failed("disturbance: " + e);
        }
        disturbance.put("atSeconds", (from - startedNanos) / 1e9);
    }

    /** A copy of the cold repository and every file of it, read in bulk reads of at most {@link #READ_BYTES}. */
    private void fill(String session, AtomicLong files, AtomicLong bytes) {
        JsonObject copy = call(session, "POST", "/admin/copies", new JsonObject().put("repository", COLD), 201);
        long id = copy.getLong("id");
        List<JsonObject> entries = new ArrayList<>();
        String after = null;
        do {
            JsonObject page = patiently(session, "GET", "/admin/copies/" + id + "/files" + (after == null ? "" : "?after=" + after), null);
            page.getJsonArray("entries").forEach(e -> entries.add((JsonObject) e));
            after = page.getString("next");
        } while (after != null);
        Map<String, Long> sizes = new HashMap<>();
        List<String> batch = new ArrayList<>();
        long batchBytes = 0;
        for (JsonObject entry : entries) {
            if (!"file".equals(entry.getString("kind"))) continue;
            long size = entry.getLong("size");
            if (batchBytes + size > READ_BYTES && !batch.isEmpty()) {
                read(session, id, batch, sizes, files, bytes);
                batch = new ArrayList<>();
                batchBytes = 0;
            }
            batch.add(entry.getString("path"));
            sizes.put(entry.getString("path"), size);
            batchBytes += size;
        }
        if (!batch.isEmpty()) read(session, id, batch, sizes, files, bytes);
    }

    /** Reads {@code paths} until each came back. */
    private void read(String session, long id, List<String> paths, Map<String, Long> sizes, AtomicLong files, AtomicLong bytes) {
        List<String> rest = paths;
        while (!rest.isEmpty()) {
            JsonObject answer = patiently(session, "POST", "/admin/copies/" + id + "/read", new JsonObject().put("rev", "head").put("paths", new JsonArray(rest)));
            for (Object f : answer.getJsonArray("files")) {
                files.incrementAndGet();
                bytes.addAndGet(sizes.get(((JsonObject) f).getString("path")));
            }
            List<String> next = new ArrayList<>();
            answer.getJsonArray("rest").forEach(p -> next.add((String) p));
            if (next.size() == rest.size()) throw new IllegalStateException("a bulk read answered no file of " + rest.size());
            rest = next;
        }
    }

    /** A person {@code name} of {@code role}, made by {@code maker}, logged in and with a password of their own: the session. */
    private String person(String maker, String name, String role) {
        String first = call(maker, "POST", "/admin/users", new JsonObject().put("name", name).put("kind", "person").put("roles", new JsonArray().add(role)), 201)
                .getString("firstPassword");
        String session = call(null, "POST", "/admin/sessions", new JsonObject().put("name", name).put("password", first), 201).getString("session");
        send(session, "POST", "/admin/me/password", new JsonObject().put("current", first).put("next", PASSWORD));
        return session;
    }

    /** The 200 answer of a read: a 503 is counted as busy and asked again at once, as a save is. */
    private JsonObject patiently(String bearer, String method, String path, JsonObject body) {
        while (true) {
            HttpResponse<String> answer = send(bearer, method, path, body);
            if (answer.statusCode() == 200) return new JsonObject(answer.body());
            if (answer.statusCode() != 503) throw new IllegalStateException(method + " " + path + " answered " + answer.statusCode() + " " + answer.body());
            busy.incrementAndGet();
        }
    }

    private JsonObject call(String bearer, String method, String path, JsonObject body, int expected) {
        HttpResponse<String> answer = send(bearer, method, path, body);
        if (answer == null || answer.statusCode() != expected) {
            throw new IllegalStateException(method + " " + path + " answered " + (answer == null ? "nothing" : answer.statusCode() + " " + answer.body()));
        }
        return new JsonObject(answer.body());
    }

    private HttpResponse<String> send(String bearer, String method, String path, JsonObject body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + admin + path)).timeout(Duration.ofSeconds(60))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.encode()));
        if (body != null) request.header("Content-Type", "application/json");
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            failed(method + " " + path + ": " + e);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void failed(String what) {
        errors.incrementAndGet();
        firstError.compareAndSet(null, what);
    }

    /** Waits until {@code until} on {@link System#nanoTime}, or until the load stops. */
    private void pause(long until) {
        while (!stopping) {
            long left = until - System.nanoTime();
            if (left <= 0) return;
            try {
                Thread.sleep(Duration.ofNanos(Math.min(left, Duration.ofMillis(100).toNanos())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Every file under {@code corpus} at its path relative to it, and a {@code package.yaml}. */
    private static Map<String, byte[]> corpus(Path corpus) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(corpus)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) files.put(corpus.relativize(p).toString().replace('\\', '/'), Files.readAllBytes(p));
        }
        files.put("package.yaml", "kind: package\nname: bench-corpus\n".getBytes());
        return files;
    }

    /** {@code files} committed on {@code main} of a new repository {@code dir}. */
    private static void commit(Path dir, Map<String, byte[]> files) throws IOException {
        for (Map.Entry<String, byte[]> f : files.entrySet()) {
            Path target = dir.resolve(f.getKey());
            Files.createDirectories(target.getParent());
            Files.write(target, f.getValue());
        }
        PersonIdent bench = new PersonIdent("Rail8 bench", "bench@rail8.invalid");
        try (Git git = Git.init().setDirectory(dir.toFile()).setInitialBranch("main").call()) {
            git.add().addFilepattern(".").call();
            git.commit().setMessage("The copies' bench package\n").setAuthor(bench).setCommitter(bench).setSign(false).call();
        } catch (GitAPIException e) {
            throw new IOException("the package could not be committed in " + dir, e);
        }
    }
}
