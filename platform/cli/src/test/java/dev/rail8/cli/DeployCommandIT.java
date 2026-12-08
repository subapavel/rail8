package dev.rail8.cli;

import dev.rail8.cli.CliRuns.Ran;
import dev.rail8.runtime.node.Node;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.plugin.Plugins;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static dev.rail8.cli.CliRuns.DEMO;
import static dev.rail8.cli.CliRuns.FIXTURES;
import static dev.rail8.cli.CliRuns.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * {@code rail8 deploy} against a real node — started in this JVM over the modules on its class path ({@link Plugins}), on a
 * Postgres of its own (Testcontainers, a database per case, as runtime's QuickstartIT), its admin API on port 0 behind a bearer
 * token, its HTTP port on port 0 too, its {@code RAIL8_GIT_BASE} a folder of git repositories this test commits to. The demo's
 * commit deploys (200, exit 0) and the node lists its repository, commit and exactly its files at their package-relative paths;
 * {@code --check} of {@code HEAD} answers what the deploy would do and deploys nothing (exit 0); a package whose stylesheet does
 * not compile is refused (422, exit 1) and nothing is deployed; without the token the node refuses (401, exit 1). A pipeline
 * reads the state with {@code --check} and sends it with {@code --expect}; a deploy that expects another state is refused (412,
 * exit 1) and changes nothing.
 * On a node whose RAIL8_ADMIN_TOKEN is a key from {@code rail8 key new}, {@code rail8 bootstrap} makes the administrator, whose
 * printed password logs in, and the deploy account, whose token in the file deploys the demo through RAIL8_TOKEN, while the key
 * alone deploys nothing.
 */
class DeployCommandIT {

    static final Duration BOUND = Duration.ofSeconds(60);
    static final String TOKEN = "deploy-command-it-token";

    static final SharedPostgres pg = SharedPostgres.database();
    static final AtomicInteger cases = new AtomicInteger();
    static Vertx vertx;

    @TempDir Path work;
    Path repos;
    Node node;

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stop() {
        if (vertx != null) vertx.close().await();
        pg.stop();
    }

    @BeforeEach
    void startTheNode() throws Exception {
        repos = Files.createDirectories(work.resolve("repos"));
        node = startNode(work, repos, "cli_deploy_" + cases.incrementAndGet(), TOKEN);
    }

    /**
     * A dev node in this JVM on a new database {@code database} of {@link #pg}, its data under {@code work}, its repositories in
     * {@code repos}, {@code adminToken} its RAIL8_ADMIN_TOKEN, every port on any free port.
     */
    static Node startNode(Path work, Path repos, String database, String adminToken) throws Exception {
        try (Connection admin = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             Statement create = admin.createStatement()) {
            create.execute("CREATE DATABASE \"" + database + "\"");
        }
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", "dev");
        env.put("RAIL8_INSTALLATION", "test");
        env.put("RAIL8_NODE_ID", "cli-deploy-it");
        env.put("RAIL8_ADMIN_PORT", "0");
        env.put("RAIL8_PEER_PORT", "0");   // any free port: test JVMs run side by side
        env.put("RAIL8_HTTP_PORT", "0");   // the node's HTTP port on any free port too
        env.put("RAIL8_DATA_DIR", Files.createDirectories(work.resolve("data")).toString());
        env.put("RAIL8_GIT_BASE", repos.toUri().toString());   // file://: a dev node reads its repositories from this folder
        env.put("RAIL8_PG_HOST", pg.getHost());
        env.put("RAIL8_PG_PORT", String.valueOf(pg.getMappedPort(5432)));
        env.put("RAIL8_PG_DATABASE", database);
        env.put("RAIL8_PG_USER", pg.getUsername());
        env.put("RAIL8_PG_PASSWORD", pg.getPassword());
        env.put("RAIL8_PG_POOL_SIZE", "4");
        env.put("RAIL8_ADMIN_TOKEN", adminToken);
        // a node needs a journal master key (CORE-4c1, D-106): a required configuration, a key made for this run and never stored
        byte[] journalKey = new byte[32];
        new java.security.SecureRandom().nextBytes(journalKey);
        env.put("RAIL8_JOURNAL_KEY", java.util.Base64.getEncoder().encodeToString(journalKey));
        // and the secret store's key: a node without it does not start
        byte[] storeKey = new byte[32];
        new java.security.SecureRandom().nextBytes(storeKey);
        env.put("RAIL8_SECRETS_KEY", java.util.Base64.getEncoder().encodeToString(storeKey));
        // the demo's sftp-inbox keeps its password and host key as secret:// references (P2-06): the node it is deployed to has both
        env.put("RAIL8_SECRET_SFTP_PASSWORD", "demo");
        env.put("RAIL8_SECRET_SFTP_HOST_KEY", "SHA256:zuCbj2cX0buHOs3UvKwKc/FsR3hTNWRKrSBVsfc5gzU");
        NodeConfig config = NodeConfig.from(env);
        Plugins shipped = Plugins.fromEnv(env);
        return onVirtualThread(() -> Node.start(config, vertx, shipped::components, shipped.steps(), shipped.languages()));
    }

    @AfterEach
    void stopTheNode() throws Exception {
        if (node != null) onVirtualThread(() -> { node.close(); return null; });
    }

    // --- fixture

    /** Runs {@code call} on a virtual thread (Node.start and close block) and waits up to {@link #BOUND}, naming where it sits on a timeout. */
    static <T> T onVirtualThread(Callable<T> call) throws Exception {
        CompletableFuture<T> outcome = new CompletableFuture<>();
        Thread t = Thread.ofVirtual().name("cli-it-call").start(() -> {
            try {
                outcome.complete(call.call());
            } catch (Throwable failed) {
                outcome.completeExceptionally(failed);
            }
        });
        try {
            return outcome.get(BOUND.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception x) throw x;
            throw e;
        } catch (TimeoutException late) {
            return fail("still running after " + BOUND + " at " + Arrays.toString(t.getStackTrace()));
        }
    }

    String adminUrl() {
        return "http://127.0.0.1:" + node.adminPort();
    }

    JsonArray packages() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> answer = client.send(HttpRequest.newBuilder(URI.create(adminUrl() + "/admin/packages")).timeout(Duration.ofSeconds(20))
                    .header("authorization", "Bearer " + TOKEN).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, answer.statusCode(), answer.body());
            return new JsonObject(answer.body()).getJsonArray("items");
        }
    }

    /**
     * The quickstart's environment put in force on the node at {@code url} as {@code deploy/quickstart/configure} puts it, with
     * the credentials of {@code env}: the dry run of the import of {@code deploy/quickstart/config}, the import with its expect,
     * and the activation of each object not in force. The demo's flows of schemaVersion 2 deploy only where their connections
     * are set and their systems have instance names.
     */
    static void configured(Map<String, String> env, String url) {
        configured(env, url, CliRuns.REPO.resolve("deploy/quickstart/config"));
    }

    /** The configuration's import files of {@code dir} put in force on the node at {@code url}, as {@link #configured(Map, String)} does. */
    static void configured(Map<String, String> env, String url, Path dir) {
        String folder = dir.toString();
        Ran check = run(env, "config", "import", folder, "--check", "--admin", url);
        assertEquals(0, check.exit(), "fixture: the dry run of the quickstart's environment: " + check);
        Ran imported = run(env, "config", "import", folder, "--expect", new JsonObject(check.out().trim()).getString("expect"), "--admin", url);
        assertEquals(0, imported.exit(), "fixture: the import of the quickstart's environment: " + imported);
        for (Object each : new JsonObject(imported.out().trim()).getJsonArray("objects")) {
            JsonObject object = (JsonObject) each;
            if (object.getBoolean("inForce")) continue;
            Ran activated = run(env, "config", "activate", object.getString("kind"), object.getString("key"), "--expect", object.getString("etag"), "--admin", url);
            assertEquals(0, activated.exit(), "fixture: the activation of " + object.getString("kind") + " " + object.getString("key") + ": " + activated);
        }
    }

    /**
     * The quickstart's environment put in force on the node of the shared token, which holds no role of the configuration: through
     * it, {@code rail8 bootstrap} makes an administrator and an account with the roles connection-administrator and
     * secret-administrator, whose token puts it in force ({@link #configured(Map, String)}).
     */
    void configured() throws Exception {
        configured(CliRuns.REPO.resolve("deploy/quickstart/config"));
    }

    /** The import files of {@code dir} put in force through an account made as {@link #configured()} makes it. */
    void configured(Path dir) throws Exception {
        Path tokenFile = work.resolve("configure.token");
        Ran made = run(Map.of("RAIL8_ADMIN_TOKEN", TOKEN, "RAIL8_ADMIN", adminUrl()), "bootstrap", "--admin", "owner", "--deploy-account", "configure",
                "--token-file", tokenFile.toString(), "--role", "connection-administrator", "--role", "secret-administrator");
        assertEquals(0, made.exit(), "fixture: the account that configures: " + made);
        configured(Map.of("RAIL8_TOKEN", Files.readString(tokenFile)), adminUrl(), dir);
    }

    /** {@code dir} copied into the repository {@code name} under {@link #repos} and committed; answers the commit's id. */
    String committed(Path dir, String name) throws Exception {
        return DepsFixture.commit(CliRuns.copy(dir, repos.resolve(name)));
    }

    /** Every regular file under {@code dir} as the admin API lists it: package-relative path and SHA-256. */
    static Set<Object> filesOf(Path dir) throws Exception {
        Set<Object> files = new HashSet<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
                files.add(new JsonObject().put("path", dir.relativize(p).toString().replace('\\', '/')).put("sha256", sha));
            }
        }
        return files;
    }

    // --- cases

    @Test
    void theDemosCommitDeploysWith200AndExits0() throws Exception {
        String commit = committed(DEMO, "demo");
        configured();

        Ran ran = run(Map.of("RAIL8_ADMIN_TOKEN", TOKEN), "deploy", "demo", commit, "--expect", "none", "--admin", adminUrl());

        assertEquals(0, ran.exit(), ran.toString());
        assertTrue(ran.out().contains("\"package\":\"demo\"") && ran.out().contains("\"demo/invoice-sync\"")
                && ran.out().contains("\"demo/invoice-async\"") && ran.out().contains("\"demo/sftp-invoice\""), "the node's answer names the three flows: " + ran);
        JsonArray items = packages();
        assertEquals(1, items.size(), "one package deployed: " + items.encode());
        JsonObject item = items.getJsonObject(0);
        assertEquals("demo", item.getString("name"), item.encode());
        assertEquals("demo", item.getString("repository"), item.encode());
        assertEquals(commit, item.getString("commit"), item.encode());
        assertEquals(filesOf(DEMO), item.getJsonArray("files").stream().collect(Collectors.toSet()),
                "the commit held every file at its package-relative path, package.yaml at the root, nothing else");
    }

    /**
     * The demo as it was before it had systems, moved by {@code rail8 migrate}: once each system's instance name is entered as
     * its file asks, the import files of its base folder are what the import takes and activates, on a node that holds no other
     * configuration, and the moved package deploys against them.
     */
    @Test
    void theDemoBeforeSystemsMigratedDeploysOnItsImportFiles() throws Exception {
        Path pkg = CliRuns.copy(MigrateCommandTest.BEFORE, work.resolve("before-systems"));
        Path config = work.resolve("config");
        Ran migrated = run("migrate", pkg.toString(), "--config", config.toString());
        assertEquals(0, migrated.exit(), migrated.toString());
        try (Stream<Path> systems = Files.walk(config.resolve("base/system"))) {
            for (Path file : systems.filter(Files::isRegularFile).toList()) {
                String instance = file.getFileName().toString().replace(".yaml", "").toUpperCase(Locale.ROOT) + "-DEV";
                Files.writeString(file, Files.readString(file).replaceFirst("(?m)^# instanceName: .*$", "instanceName: " + instance));
            }
        }
        String commit = committed(pkg, "demo");
        configured(config.resolve("base"));

        Ran ran = run(Map.of("RAIL8_ADMIN_TOKEN", TOKEN), "deploy", "demo", commit, "--expect", "none", "--admin", adminUrl());

        assertEquals(0, ran.exit(), ran.toString());
        for (String flow : List.of("invoice-sync", "invoice-async", "order-jq", "order-partner", "sftp-invoice", "greet")) {
            assertTrue(ran.out().contains("\"demo/" + flow + "\""), "the node's answer names " + flow + ": " + ran);
        }
    }

    @Test
    void aCheckOfHeadDeploysNothingAndExits0() throws Exception {
        committed(DEMO, "demo");
        configured();

        Ran ran = run(Map.of("RAIL8_ADMIN_TOKEN", TOKEN), "deploy", "demo", "HEAD", "--check", "--admin", adminUrl());

        assertEquals(0, ran.exit(), ran.toString());
        assertTrue(ran.out().contains("\"package\":\"demo\"") && ran.out().contains("\"demo/invoice-sync\""), "the check's answer names the flows: " + ran);
        assertEquals(0, packages().size(), "nothing deployed");
    }

    @Test
    void aBrokenPackageIs422AndExits1() throws Exception {
        String commit = committed(FIXTURES.resolve("broken-xslt"), "broken");

        Ran ran = run(Map.of("RAIL8_ADMIN_TOKEN", TOKEN), "deploy", "broken", commit, "--expect", "none", "--admin", adminUrl());

        assertEquals(1, ran.exit(), ran.toString());
        assertTrue(ran.out().contains("\"problems\"") && ran.out().contains("flows/invoice-to-partner.xsl"),
                "the node's 422 answer, naming the stylesheet, is printed: " + ran);
        assertEquals(0, packages().size(), "nothing deployed");
    }

    @Test
    void withoutTheTokenTheNodeRefusesAndTheDeployExits1() throws Exception {
        String commit = committed(DEMO, "demo");

        Ran ran = run(Map.of(), "deploy", "demo", commit, "--expect", "none", "--admin", adminUrl());

        assertEquals(1, ran.exit(), ran.toString());
        assertEquals(0, packages().size(), "nothing deployed");
    }

    /**
     * A pipeline's two steps: the check answers {@code replaces}, and the deploy sends it as {@code --expect}. A second deploy that
     * still expects {@code none} is 412, exit 1, naming what the pool records, and changes nothing; the next check answers that
     * commit, and a deploy expecting it goes through.
     */
    @Test
    void aPipelineReadsTheStateAndSendsItWithTheDeploy() throws Exception {
        String first = committed(DEMO, "demo");
        Map<String, String> env = Map.of("RAIL8_ADMIN_TOKEN", TOKEN);
        configured();

        Ran empty = run(env, "deploy", "demo", first, "--check", "--admin", adminUrl());
        assertEquals("none", new JsonObject(empty.out().trim()).getString("replaces"), empty.toString());
        Ran deployed = run(env, "deploy", "demo", first, "--expect", "none", "--admin", adminUrl());
        assertEquals(0, deployed.exit(), deployed.toString());

        Ran stale = run(env, "deploy", "demo", first, "--expect", "none", "--admin", adminUrl());
        assertEquals(1, stale.exit(), stale.toString());
        assertEquals(first, new JsonObject(stale.out().trim()).getString("replaces"), "the 412 names what the pool records: " + stale);
        assertEquals(first, packages().getJsonObject(0).getString("commit"), "nothing changed");

        Ran check = run(env, "deploy", "demo", "HEAD", "--check", "--admin", adminUrl());
        String replaces = new JsonObject(check.out().trim()).getString("replaces");
        assertEquals(first, replaces, check.toString());
        Ran again = run(env, "deploy", "demo", "HEAD", "--expect", replaces, "--admin", adminUrl());
        assertEquals(0, again.exit(), again.toString());
        assertEquals(first, new JsonObject(again.out().trim()).getString("replaces"), again.toString());
    }

    @Test
    void bootstrapMakesTheAdministratorAndADeployAccountWhoseTokenDeploys() throws Exception {
        String key = run(Map.of(), "key", "new").out().strip();
        Node keyed = startNode(Files.createDirectories(work.resolve("keyed")), repos, "cli_bootstrap_" + cases.incrementAndGet(), key);
        try {
            String url = "http://127.0.0.1:" + keyed.adminPort();
            String commit = committed(DEMO, "demo");
            Path tokenFile = work.resolve("deploy.token");

            Ran bootstrap = run(Map.of("RAIL8_ADMIN_TOKEN", key, "RAIL8_ADMIN", url),
                    "bootstrap", "--admin", "alice", "--deploy-account", "ci-deploy", "--token-file", tokenFile.toString(),
                    "--role", "connection-administrator", "--role", "secret-administrator");

            assertEquals(0, bootstrap.exit(), bootstrap.toString());
            String password = bootstrap.out().strip();
            String token = Files.readString(tokenFile);
            assertTrue(token.startsWith("rail8t_"), "a named token in the file");
            Ran keyOnly = run(Map.of("RAIL8_ADMIN_TOKEN", key), "deploy", "demo", commit, "--expect", "none", "--admin", url);
            assertEquals(2, keyOnly.exit(), "the key alone deploys nothing: " + keyOnly);
            configured(Map.of("RAIL8_TOKEN", token, "RAIL8_ADMIN_TOKEN", key), url);   // the deploy account's two roles put the environment in force
            Ran deploy = run(Map.of("RAIL8_TOKEN", token, "RAIL8_ADMIN_TOKEN", key), "deploy", "demo", commit, "--expect", "none", "--admin", url);
            assertEquals(0, deploy.exit(), "the deploy account's token deploys: " + deploy);
            try (HttpClient client = HttpClient.newHttpClient()) {
                HttpResponse<String> login = client.send(HttpRequest.newBuilder(URI.create(url + "/admin/sessions")).timeout(Duration.ofSeconds(20))
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(new JsonObject().put("name", "alice").put("password", password).encode())).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(201, login.statusCode(), login.body());
                JsonObject me = new JsonObject(login.body()).getJsonObject("me");
                assertEquals(false, me.getBoolean("firstPassword"), "the first password was changed: " + me.encode());
                assertEquals(new JsonArray().add("administrator"), me.getJsonArray("roles"), me.encode());
            }
        } finally {
            onVirtualThread(() -> { keyed.close(); return null; });
        }
    }
}
