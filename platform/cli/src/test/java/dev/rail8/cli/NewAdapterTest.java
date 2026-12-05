package dev.rail8.cli;

import dev.rail8.cli.CliRuns.Ran;
import dev.rail8.cli.fixture.CliPlugins;
import dev.rail8.testkit.PluginJars;
import io.vertx.core.json.JsonObject;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import static dev.rail8.cli.CliRuns.run;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code rail8 new-adapter}: the sample adapter under a new scheme, package and class names. A skeleton it writes compiles,
 * passes the contract tests of the adapter and of its mock and its own tests, and loads as a plugin under which its package validates and its flow
 * tests pass. With {@code --language kotlin} or {@code groovy} the skeleton is the sample in that language. A scheme that is no
 * lower-case name, a Java keyword, {@code rail8} or one the node has, a package that is no name in the skeleton's language, a
 * language other than Java, Kotlin and Groovy, a directory that is not empty, and a missing scheme are usage errors with nothing
 * written.
 */
class NewAdapterTest {

    static final String PACKAGE = "org.acme.rail8.adapter";
    static final String PATH = "src/main/java/org/acme/rail8/adapter/";

    @TempDir Path temp;

    /** The schemes the node has are read over a Vert.x that closes only once the adapters begun over it have ended. */
    @Test
    void anAdapterOfTheClassPathEndsBeforeTheVertxItWasBegunOverCloses(@TempDir Path dir) throws IOException {
        Path jar = PluginJars.write(dir.resolve("running.jar"), "1.0", List.of(), List.of(CliPlugins.RunningEnd.class.getName()), CliPlugins.classes());
        System.clearProperty(CliPlugins.RUNNING_END);
        try (URLClassLoader modules = new URLClassLoader(new URL[] {jar.toUri().toURL()}, getClass().getClassLoader())) {
            assertTrue(NewAdapter.shippedSchemes(modules).contains("running"));
        }
        assertEquals("ran", System.getProperty(CliPlugins.RUNNING_END));
    }

    @Test
    void theSkeletonIsTheSampleUnderTheNewNames() throws IOException {
        Path dir = temp.resolve("acme-adapter");
        Ran ran = run("new-adapter", dir.toString(), "--scheme", "acme", "--package", PACKAGE);
        assertEquals(0, ran.exit(), ran.toString());

        List<String> files = files(dir);
        assertEquals(List.of(
                ".gitattributes",
                ".gitignore",
                "package/endpoints/orders-in.yaml",
                "package/endpoints/partner.yaml",
                "package/fixtures/order.xml",
                "package/flows/relay.test.yaml",
                "package/flows/relay.yaml",
                "package/package.yaml",
                "pom.xml",
                PATH + "AcmeAdapter.java",
                "src/main/resources/META-INF/rail8/texts/acme/cs.json",
                "src/main/resources/META-INF/rail8/texts/acme/de.json",
                "src/main/resources/META-INF/rail8/texts/acme/ru.json",
                "src/main/resources/META-INF/services/dev.rail8.api.adapter.Adapter",
                "src/test/java/org/acme/rail8/adapter/AcmeAdapterContractTest.java",
                "src/test/java/org/acme/rail8/adapter/AcmeAdapterTest.java",
                "src/test/java/org/acme/rail8/adapter/AcmeMockContractTest.java",
                "src/test/resources/forms/acme.json"), files);
        assertTrue(ran.outLines().containsAll(files.stream().map(f -> "  " + f).toList()), "every file written is named: " + ran);
        for (String file : files) {
            String text = Files.readString(dir.resolve(file)).toLowerCase(Locale.ROOT);
            assertFalse(text.contains("webhook") || text.contains("examples") || text.contains("sample"), file + " keeps a name of the sample");
        }
        assertEquals("org.acme.rail8.adapter.AcmeAdapter\n", Files.readString(dir.resolve("src/main/resources/META-INF/services/dev.rail8.api.adapter.Adapter")));
        assertTrue(Files.readString(dir.resolve(PATH + "AcmeAdapter.java")).contains("public static final String TYPE = \"acme\";"));
        assertTrue(Files.readString(dir.resolve("pom.xml")).contains("<groupId>org.acme.rail8.adapter</groupId>"));
        assertTrue(Files.readString(dir.resolve("package/endpoints/orders-in.yaml")).contains("scheme: acme"));
        JsonObject cs = new JsonObject(Files.readString(dir.resolve("src/main/resources/META-INF/rail8/texts/acme/cs.json")));
        assertTrue(cs.containsKey("acme.field.url.label") && cs.fieldNames().stream().allMatch(key -> key.startsWith("acme.")),
                "the translations' keys take the new scheme: " + cs.fieldNames());
        assertEquals("* -text\n", Files.readString(dir.resolve(".gitattributes")), "git keeps the bytes as written: no line ending changes");
        assertEquals("target/\n", Files.readString(dir.resolve(".gitignore")), "the build's output is never committed");
    }

    /**
     * With {@code --language kotlin} or {@code groovy}, the skeleton is the sample in that language, with the contract tests of
     * the adapter and of its mock, under the new names, and the same package as the Java skeleton's.
     */
    @Test
    void inKotlinOrGroovyTheSkeletonIsThatLanguagesSampleUnderTheNewNames() throws IOException {
        Map<String, String> typeLines = Map.of("kotlin", "const val TYPE = \"acme\"", "groovy", "public static final String TYPE = 'acme'");
        for (String language : List.of("kotlin", "groovy")) {
            Path dir = temp.resolve("acme-" + language);
            Ran ran = run("new-adapter", dir.toString(), "--scheme", "acme", "--package", PACKAGE, "--language", language);
            assertEquals(0, ran.exit(), ran.toString());

            String ext = language.equals("kotlin") ? "kt" : "groovy";
            String main = "src/main/" + language + "/org/acme/rail8/adapter/";
            String test = "src/test/" + language + "/org/acme/rail8/adapter/";
            List<String> files = files(dir);
            assertEquals(List.of(
                    ".gitattributes",
                    ".gitignore",
                    "package/endpoints/orders-in.yaml",
                    "package/endpoints/partner.yaml",
                    "package/fixtures/order.xml",
                    "package/flows/relay.test.yaml",
                    "package/flows/relay.yaml",
                    "package/package.yaml",
                    "pom.xml",
                    main + "AcmeAdapter." + ext,
                    "src/main/resources/META-INF/rail8/texts/acme/cs.json",
                    "src/main/resources/META-INF/rail8/texts/acme/de.json",
                    "src/main/resources/META-INF/rail8/texts/acme/ru.json",
                    "src/main/resources/META-INF/services/dev.rail8.api.adapter.Adapter",
                    test + "AcmeAdapterContractTest." + ext,
                    test + "AcmeMockContractTest." + ext,
                    "src/test/resources/forms/acme.json"), files, language);
            for (String file : files) {
                String text = Files.readString(dir.resolve(file)).toLowerCase(Locale.ROOT);
                assertFalse(text.contains("webhook") || text.contains("examples") || text.contains("sample"), file + " keeps a name of the sample");
            }
            assertTrue(ran.out().contains(" in " + language + " "), ran.toString());
            assertEquals("org.acme.rail8.adapter.AcmeAdapter\n", Files.readString(dir.resolve("src/main/resources/META-INF/services/dev.rail8.api.adapter.Adapter")));
            assertTrue(Files.readString(dir.resolve(main + "AcmeAdapter." + ext)).contains(typeLines.get(language)), language);
            assertTrue(Files.readString(dir.resolve("pom.xml")).contains("<groupId>org.acme.rail8.adapter</groupId>"), language);
        }
    }

    /**
     * Each template the build puts on the class path holds the sample's files and nothing else: its build, its sources and the
     * Java sample's package. A file the sample no longer has is gone from the template, even when the build ran without
     * {@code clean}.
     */
    @Test
    void eachTemplateIsExactlyTheSamplesFiles() throws Exception {
        Path examples = Path.of("../../examples");
        Predicate<String> build = f -> f.equals("pom.xml") || f.startsWith("src/");
        Predicate<String> pkg = f -> f.startsWith("package/");
        Map<String, Map<Path, Predicate<String>>> samples = Map.of(
                "java", Map.of(examples.resolve("webhook-plugin"), build.or(pkg)),
                "kotlin", Map.of(examples.resolve("webhook-kotlin"), build, examples.resolve("webhook-plugin"), pkg),
                "groovy", Map.of(examples.resolve("webhook-groovy"), build, examples.resolve("webhook-plugin"), pkg));
        for (Map.Entry<String, String> template : NewAdapter.TEMPLATES.entrySet()) {
            URL marker = NewAdapter.class.getResource(template.getValue() + "/pom.xml");
            assertTrue(marker != null, "the template " + template.getValue() + " is on the class path");
            Path copied = Path.of(marker.toURI()).getParent();
            List<String> expected = new ArrayList<>();
            for (Map.Entry<Path, Predicate<String>> sample : samples.get(template.getKey()).entrySet()) {
                expected.addAll(files(sample.getKey()).stream().filter(sample.getValue()).toList());
            }
            assertEquals(expected.stream().sorted().toList(), files(copied), template.getKey());
        }
    }

    /** The skeleton is a git repository on {@code main} with one commit, which holds every file written: nothing is left uncommitted. */
    @Test
    void theSkeletonIsAGitRepositoryWithOneCommitOfEveryFile() throws Exception {
        Path dir = temp.resolve("acme-adapter");
        Ran ran = run("new-adapter", dir.toString(), "--scheme", "acme", "--package", PACKAGE);
        assertEquals(0, ran.exit(), ran.toString());

        try (Git git = Git.open(dir.toFile())) {
            assertEquals("main", git.getRepository().getBranch());
            List<RevCommit> commits = new ArrayList<>();
            git.log().call().forEach(commits::add);
            assertEquals(1, commits.size(), "one commit: " + commits);
            List<String> committed = new ArrayList<>();
            try (TreeWalk walk = new TreeWalk(git.getRepository())) {
                walk.addTree(commits.getFirst().getTree());
                walk.setRecursive(true);
                while (walk.next()) committed.add(walk.getPathString());
            }
            assertEquals(files(dir), committed.stream().sorted().toList(), "the commit holds every file written");
            assertTrue(git.status().call().isClean(), "nothing is left uncommitted");
            assertTrue(ran.out().contains(commits.getFirst().name()), "the commit is named: " + ran);
        }
    }

    @Test
    void withoutAPackageThePackageComesFromTheSchemeAndAnEmptyDirectoryIsTaken() throws IOException {
        Path dir = Files.createDirectory(temp.resolve("empty"));
        Ran ran = run("new-adapter", dir.toString(), "--scheme", "files2");
        assertEquals(0, ran.exit(), ran.toString());
        assertTrue(Files.isRegularFile(dir.resolve("src/main/java/com/example/files2/Files2Adapter.java")), ran.toString());
    }

    @Test
    void theSkeletonBuildsPassesItsTestsAndItsPackageRunsWithIt() throws Exception {
        Path dir = temp.resolve("acme-adapter");
        assertEquals(0, run("new-adapter", dir.toString(), "--scheme", "acme", "--package", PACKAGE).exit());

        Path main = compile(dir.resolve("src/main/java"), temp.resolve("classes"), List.of());
        Path tests = compile(dir.resolve("src/test/java"), temp.resolve("test-classes"), List.of(main));
        Files.copy(dir.resolve("src/main/resources/META-INF/services/dev.rail8.api.adapter.Adapter"),
                Files.createDirectories(main.resolve("META-INF/services")).resolve("dev.rail8.api.adapter.Adapter"));
        Files.copy(dir.resolve("src/test/resources/forms/acme.json"), Files.createDirectories(tests.resolve("forms")).resolve("acme.json"));
        Path texts = Files.createDirectories(main.resolve("META-INF/rail8/texts/acme"));
        for (String language : List.of("cs", "de", "ru")) {
            Files.copy(dir.resolve("src/main/resources/META-INF/rail8/texts/acme/" + language + ".json"), texts.resolve(language + ".json"));
        }

        try (URLClassLoader loader = new URLClassLoader(new URL[] {main.toUri().toURL(), tests.toUri().toURL()}, getClass().getClassLoader())) {
            List<String> classes = List.of("AcmeAdapterContractTest", "AcmeMockContractTest", "AcmeAdapterTest");
            LauncherDiscoveryRequestBuilder request = LauncherDiscoveryRequestBuilder.request();
            for (String test : classes) request.selectors(selectClass(loader.loadClass(PACKAGE + "." + test)));
            TestExecutionSummary summary = launch(request.build(), loader);
            StringWriter failures = new StringWriter();
            summary.printFailuresTo(new PrintWriter(failures), 20);
            assertEquals(0, summary.getTotalFailureCount(), failures.toString());
            assertTrue(summary.getTestsSucceededCount() > 20, "the contract suites ran: " + summary.getTestsSucceededCount() + " passed");
        }

        Path plugins = Files.createDirectory(temp.resolve("plugins"));
        jar(main, plugins.resolve("acme.jar"));
        Ran validated = run("validate", dir.resolve("package").toString(), "--plugins", plugins.toString());
        assertEquals(0, validated.exit(), validated.toString());
        Ran tested = run("test", dir.resolve("package").toString(), "--plugins", plugins.toString());
        assertEquals(0, tested.exit(), tested.toString());
        assertTrue(tested.out().contains("PASS"), tested.toString());
    }

    @Test
    void aWrongSchemePackageOrDirectoryIsAUsageErrorAndWritesNothing() throws IOException {
        Path dir = temp.resolve("none");
        for (String scheme : List.of("Acme", "1acme", "ac-me", "", "class", "http", "sftp", "mock", "rail8", "step", "a".repeat(NewAdapter.SCHEME_MAX + 1))) {
            Ran ran = run("new-adapter", dir.toString(), "--scheme", scheme);
            assertEquals(2, ran.exit(), scheme + ": " + ran);
            assertFalse(Files.exists(dir), scheme + ": nothing written");
        }
        for (String pkg : List.of("org.acme.", "org.int.acme", "org..acme", "1org.acme")) {
            Ran ran = run("new-adapter", dir.toString(), "--scheme", "acme", "--package", pkg);
            assertEquals(2, ran.exit(), pkg + ": " + ran);
            assertTrue(ran.err().contains("--package"), pkg + ": " + ran);
            assertFalse(Files.exists(dir), pkg + ": nothing written");
        }
        for (String[] wrong : List.of(new String[] {"--language", "scala"}, new String[] {"--language", "kotlin", "--package", "org.fun.acme"},
                new String[] {"--language", "groovy", "--package", "org.def.acme"})) {
            List<String> args = new ArrayList<>(List.of("new-adapter", dir.toString(), "--scheme", "acme"));
            args.addAll(List.of(wrong));
            Ran ran = run(args.toArray(String[]::new));
            assertEquals(2, ran.exit(), String.join(" ", wrong) + ": " + ran);
            assertTrue(ran.err().contains(wrong.length == 2 ? "--language 'scala' is not one of [groovy, java, kotlin]" : "--package"), ran.toString());
            assertFalse(Files.exists(dir), String.join(" ", wrong) + ": nothing written");
        }
        Ran missing = run("new-adapter", dir.toString());
        assertEquals(2, missing.exit(), missing.toString());
        assertTrue(missing.err().contains("--scheme is missing"), missing.toString());
        assertEquals(2, run("new-adapter", "--scheme", "acme").exit(), "no directory");

        Path full = Files.createDirectory(temp.resolve("full"));
        Files.writeString(full.resolve("notes.txt"), "mine");
        Ran taken = run("new-adapter", full.toString(), "--scheme", "acme");
        assertEquals(2, taken.exit(), taken.toString());
        assertTrue(taken.err().contains("is not an empty directory"), taken.toString());
        assertEquals(List.of("notes.txt"), files(full));
        Ran taken2 = run("new-adapter", full.resolve("notes.txt").toString(), "--scheme", "acme");
        assertEquals(2, taken2.exit(), "a file is no empty directory: " + taken2);

        Ran http = run("new-adapter", dir.toString(), "--scheme", "http");
        assertTrue(http.err().contains("the scheme 'http' is taken"), http.toString());
        Ran rail8 = run("new-adapter", dir.toString(), "--scheme", "rail8");
        assertEquals(List.of("rail8: new-adapter: the scheme 'rail8' is taken: its HTTP prefix /rail8 is kept for the platform itself"),
                rail8.errLines().subList(0, 1), "the skeleton's prefix would be the platform's own: " + rail8);
        Ran step = run("new-adapter", dir.toString(), "--scheme", "step");
        assertEquals(List.of("rail8: new-adapter: the scheme 'step' is taken: the texts of the steps are keyed under it"),
                step.errLines().subList(0, 1), "the steps' text keys start with step.: " + step);
    }

    /** The regular files under {@code dir}, relative to it with '/', sorted. */
    static List<String> files(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).map(p -> dir.relativize(p).toString().replace('\\', '/')).filter(f -> !f.startsWith(".git/")).sorted().toList();
        }
    }

    /** The Java sources under {@code sources} compiled into {@code classes}, over this test's class path and {@code more}. */
    static Path compile(Path sources, Path classes, List<Path> more) throws IOException {
        Files.createDirectories(classes);
        List<String> args = new ArrayList<>(List.of("-d", classes.toString(), "-proc:none", "--release", "25", "-cp", classPath(more)));
        try (Stream<Path> walk = Files.walk(sources)) {
            walk.filter(p -> p.toString().endsWith(".java")).forEach(p -> args.add(p.toString()));
        }
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int code = javac.run(null, null, errors, args.toArray(String[]::new));
        assertEquals(0, code, "the skeleton compiles: " + errors.toString(StandardCharsets.UTF_8));
        return classes;
    }

    private static String classPath(List<Path> more) {
        List<String> entries = new ArrayList<>(more.stream().map(Path::toString).toList());
        entries.add(System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
        return String.join(java.io.File.pathSeparator, entries);
    }

    /** Runs {@code request} with {@code loader} as the thread's context class loader, as a build's test run would. */
    private static TestExecutionSummary launch(LauncherDiscoveryRequest request, ClassLoader loader) {
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            Launcher launcher = LauncherFactory.create();
            SummaryGeneratingListener listener = new SummaryGeneratingListener();
            launcher.execute(request, listener);
            return listener.getSummary();
        } finally {
            thread.setContextClassLoader(before);
        }
    }

    /** A plugin jar at {@code jar} of every file under {@code classes}, with the version the node logs. */
    private static void jar(Path classes, Path jar) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, "0.1.0-SNAPSHOT");
        try (OutputStream file = Files.newOutputStream(jar); JarOutputStream out = new JarOutputStream(file, manifest);
             Stream<Path> walk = Files.walk(classes)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(new JarEntry(classes.relativize(p).toString().replace('\\', '/')));
                Files.copy(p, out);
                out.closeEntry();
            }
        }
    }
}
