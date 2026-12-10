package dev.rail8.runtime.plugin;

import dev.rail8.api.Component;
import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.StepFactory;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.plugin.AdminService;
import dev.rail8.api.plugin.CommandContext;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.plugin.Plugin;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.plugin.fixture.PluginFixtures;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.PluginJars;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The loader over jars a test writes from {@link PluginFixtures}: modules found on a class path, in name order, then plugins of a
 * directory, in entry order, each plugin in a class loader of its own that sees the JDK, its own jars and the node's shared
 * packages only; what each brings, never replacing another's; and every refusal, each naming the module, plugin or entry it is
 * about. The class path here names only the modules a test puts on it, never the node's own.
 */
class PluginsTest {

    static Vertx vertx;
    static final FakeRuntime RT = FakeRuntime.create();
    /** A class path that names no module: the JDK and the node's shared packages, never a service file of the node's. */
    static final ClassLoader NO_MODULES = new Plugins.Gate(PluginsTest.class.getClassLoader());

    @TempDir Path dir;
    /** Where a test writes what is no plugin of {@link #dir}: the jars of its modules. */
    @TempDir Path elsewhere;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() {
        vertx.close().await();
    }

    static ComponentContext context() {
        return new ComponentContext(vertx, RT.blobs(), RT.ids(), RT.timer(), RT.clock(), HttpIngress.NONE);
    }

    /** {@code dir/<entry>}: a jar of every fixture class whose service file names {@code providers}. */
    Path jar(String entry, Class<?>... providers) throws IOException {
        List<String> names = java.util.Arrays.stream(providers).map(Class::getName).toList();
        return PluginJars.write(dir.resolve(entry), "1.2.0", names, PluginFixtures.classes());
    }

    /** {@code dir/<entry>}: a jar of every fixture class whose service files name {@code plugins} and {@code adapters}. */
    Path jar(String entry, List<Class<?>> plugins, List<Class<?>> adapters) throws IOException {
        return PluginJars.write(dir.resolve(entry), "1.2.0", plugins.stream().map(Class::getName).toList(), adapters.stream().map(Class::getName).toList(),
                PluginFixtures.classes());
    }

    /** The plugins of the test's directory, with no module and no setting. */
    Plugins load() {
        return Plugins.load(NO_MODULES, Optional.of(dir), Map.of());
    }

    /** A class path over {@code jars}, whose service files name its modules; the node's own modules are not on it. */
    static URLClassLoader classPath(Path... jars) throws IOException {
        URL[] urls = new URL[jars.length];
        for (int i = 0; i < jars.length; i++) urls[i] = jars[i].toUri().toURL();
        return new URLClassLoader(urls, NO_MODULES);
    }

    /** A jar of every fixture class, outside the plugin directory, whose service file names {@code providers}: modules. */
    Path moduleJar(String name, Class<?>... providers) throws IOException {
        List<String> names = java.util.Arrays.stream(providers).map(Class::getName).toList();
        return PluginJars.write(elsewhere.resolve(name), "2.0.1", names, PluginFixtures.classes());
    }

    static List<String> types(List<StepFactory> steps) {
        return steps.stream().map(StepFactory::type).toList();
    }

    static List<String> schemes(List<Component> components) {
        return components.stream().map(Component::scheme).toList();
    }

    @Test
    void noModulesAndNoPluginsAddNothing() {
        try (Plugins none = Plugins.load(NO_MODULES, Optional.empty(), Map.of())) {
            assertEquals(List.of(), none.steps());
            assertEquals(List.of(), none.languages());
            assertEquals(List.of(), none.components(context()));
            assertEquals(List.of(), none.describe());
        }
    }

    @Test
    void thePluginDirectoryIsTheVariablesUnlessItIsUnsetOrBlank() {
        assertEquals(Optional.empty(), Plugins.dir(Map.of()));
        assertEquals(Optional.empty(), Plugins.dir(Map.of(Plugins.ENV, "")));
        assertEquals(Optional.empty(), Plugins.dir(Map.of(Plugins.ENV, " \t")));
        assertEquals(Optional.of(Path.of("/opt/rail8/plugins")), Plugins.dir(Map.of(Plugins.ENV, "/opt/rail8/plugins")));
    }

    @Test
    void theComponentsOfOneModuleOrPluginAreBuiltAloneAndCheckedAsAllAre() throws IOException {
        jar("acme.jar", PluginFixtures.Acme.class);
        jar("badly.jar", PluginFixtures.BadSettings.class);
        try (Plugins plugins = load()) {
            assertEquals(List.of("acme"), schemes(plugins.components("acme", context())), "the badly described component is not built");
            String refused = assertThrows(IllegalStateException.class, () -> plugins.components("badly-described", context())).getMessage();
            assertTrue(refused.startsWith("plugin badly-described: forms() of " + PluginFixtures.BadlyDescribed.class.getName() + " failed: "), refused);
            assertEquals(List.of(), plugins.components("none", context()));
        }
    }

    @Test
    void aJarIsOnePluginAndWhatItBringsIsTheNodes() throws IOException {
        jar("acme.jar", PluginFixtures.Acme.class);
        ComponentContext context = context();
        try (Plugins plugins = load()) {
            List<StepFactory> steps = plugins.steps();
            assertEquals(List.of("sign"), types(steps));
            assertEquals(PluginFixtures.Step.class.getName(), steps.getFirst().getClass().getName());
            assertNotSame(PluginFixtures.Step.class, steps.getFirst().getClass(), "the plugin's own copy, from its jar");
            assertEquals(List.of("upper"), plugins.languages().stream().map(Expressions::language).toList());

            List<Component> components = plugins.components(context);
            assertEquals(List.of("acme"), schemes(components));
            Object acmesVertx = invoke(components.getFirst(), "vertx");
            assertSame(vertx, acmesVertx, "the plugin's component holds the node's Vert.x: io.vertx.core is shared");
        }
    }

    @Test
    void aDirectoryOfJarsIsOnePlugin() throws IOException {
        Path acme = Files.createDirectory(dir.resolve("acme"));
        PluginJars.write(acme.resolve("acme.jar"), "1.2.0", List.of(PluginFixtures.Acme.class.getName()), PluginFixtures.class, PluginFixtures.Acme.class);
        PluginJars.write(acme.resolve("lib.jar"), "3.0", List.of(), PluginFixtures.Named.class, PluginFixtures.Step.class, PluginFixtures.Language.class);
        Files.writeString(acme.resolve("NOTICE.txt"), "a plugin's directory may hold more than jars");
        try (Plugins plugins = load()) {
            assertEquals(List.of("sign"), types(plugins.steps()));
            assertEquals(List.of("acme"), schemes(plugins.components(context())));
            String line = plugins.describe().getFirst();
            assertTrue(line.startsWith("plugin acme 1.2.0 (api " + Plugin.API + ", sha256 "), line);
            assertTrue(line.endsWith(") from acme"), line);
        }
    }

    @Test
    void pluginsComeInEntryOrderEachInALoaderOfItsOwn() throws IOException {
        jar("b.jar", PluginFixtures.Acme.class);
        jar("a.jar", PluginFixtures.ChecksTheContextLoader.class);
        try (Plugins plugins = load()) {
            List<StepFactory> steps = plugins.steps();
            assertEquals(List.of("own-loader", "sign"), types(steps), "a.jar's, then b.jar's");
            assertNotSame(steps.get(0).getClass(), steps.get(1).getClass(), "two plugins, two copies of one class");
            assertEquals(2, plugins.describe().size());
            assertTrue(plugins.describe().get(0).startsWith("plugin checks ") && plugins.describe().get(1).startsWith("plugin acme "), plugins.describe().toString());
        }
    }

    @Test
    void eachCallIntoAPluginRunsWithItsOwnContextClassLoaderAndOnlyThat() throws IOException {
        jar("checks.jar", PluginFixtures.ChecksTheContextLoader.class);
        ClassLoader before = Thread.currentThread().getContextClassLoader();
        try (Plugins plugins = load()) {
            assertEquals(List.of("own-loader"), types(plugins.steps()), "the constructor, name(), api() and steps() saw the plugin's loader");
            assertSame(before, Thread.currentThread().getContextClassLoader(), "and the caller's is back after each call");
        }
    }

    @Test
    void aPluginSeesTheJdkItsOwnJarsAndTheSharedPackagesOnly() throws Exception {
        jar("acme.jar", PluginFixtures.Acme.class);
        try (Plugins plugins = load()) {
            ClassLoader loader = plugins.steps().getFirst().getClass().getClassLoader();
            for (String shared : List.of(Plugin.class.getName(), Envelope.class.getName(), Vertx.class.getName(), "io.netty.buffer.ByteBuf", "org.slf4j.Logger")) {
                assertSame(Class.forName(shared), loader.loadClass(shared), shared + " is the node's");
            }
            assertSame(String.class, loader.loadClass("java.lang.String"));
            for (String hidden : List.of("dev.rail8.core.flow.FlowBuilder", "dev.rail8.runtime.Main", Plugins.class.getName(), "io.vertx.pgclient.PgBuilder")) {
                assertThrows(ClassNotFoundException.class, () -> loader.loadClass(hidden), hidden + " is not a plugin's to see");
            }
            assertTrue(loader.getResource("dev/rail8/api/Envelope.class") != null, "a shared package's resources pass");
            assertEquals(null, loader.getResource("dev/rail8/runtime/Main.class"), "the node's other resources do not");
        }
    }

    @Test
    void aPluginReachingIntoTheNodeRefusesTheStartNamingIt() throws IOException {
        jar("reaches.jar", PluginFixtures.ReachesIntoTheNode.class);
        try (Plugins plugins = load()) {
            String refused = assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage();
            assertTrue(refused.startsWith("plugin reaches: components() failed: java.lang.NoClassDefFoundError: dev/rail8/runtime/Main"), refused);
            assertTrue(refused.contains("a plugin sees the JDK, its own jars and the node's dev.rail8.api, io.vertx.core, io.netty and org.slf4j"), refused);
        }
    }

    @Test
    void thePluginLineNamesItsVersionApiAndTheDigestOfItsJar() throws Exception {
        Path jar = jar("acme.jar", PluginFixtures.Acme.class);
        String digest = HexFormat.of().formatHex(sha256(Files.readAllBytes(jar)));
        try (Plugins plugins = load()) {
            assertEquals(List.of("plugin acme 1.2.0 (api " + Plugin.API + ", sha256 " + digest + ") from acme.jar"), plugins.describe());
        }
    }

    @Test
    void closingClosesThePluginsClassLoaders() throws Exception {
        jar("acme.jar", PluginFixtures.Acme.class);
        Plugins plugins = load();
        ClassLoader loader = plugins.steps().getFirst().getClass().getClassLoader();
        String notYetLoaded = PluginFixtures.NoVersion.class.getName();
        plugins.close();
        assertThrows(ClassNotFoundException.class, () -> loader.loadClass(notYetLoaded), "a closed loader reads its jars no more");
    }

    @Test
    void aPluginsStepsAreBuiltOverItsSettings() throws IOException {
        jar("settled.jar", PluginFixtures.Settled.class);
        try (Plugins plugins = Plugins.load(NO_MODULES, Optional.of(dir), Map.of("RAIL8_SETTLED_DEPTH", "7", "RAIL8_OTHER_DEPTH", "3"))) {
            assertEquals(List.of("depth-7"), types(plugins.steps()));
        }
        try (Plugins plugins = load()) {
            assertEquals(List.of("depth-5"), types(plugins.steps()), "no settings: the fallback");
        }
        assertRefused("plugin settled: steps() failed: java.lang.IllegalArgumentException: RAIL8_SETTLED_DEPTH must be between 1 and 9, was 0",
                () -> Plugins.load(NO_MODULES, Optional.of(dir), Map.of("RAIL8_SETTLED_DEPTH", "0")));
    }

    // --- modules: found on the class path, in name order, before the plugins

    @Test
    void modulesComeInNameOrderThenThePlugins() throws Exception {
        Path modules = moduleJar("modules.jar", PluginFixtures.ChecksTheContextLoader.class, PluginFixtures.Acme.class);
        jar("settled.jar", PluginFixtures.Settled.class);
        try (URLClassLoader classPath = classPath(modules); Plugins plugins = Plugins.load(classPath, Optional.of(dir), Map.of())) {
            assertEquals(List.of("sign", "own-loader", "depth-5"), types(plugins.steps()), "module acme's, module checks', then plugin settled's");
            assertSame(classPath, plugins.steps().getFirst().getClass().getClassLoader(), "a module is the class path's, in no loader of its own");
            assertEquals(List.of("acme"), schemes(plugins.components(context())));
            List<String> lines = plugins.describe();
            String digest = HexFormat.of().formatHex(sha256(Files.readAllBytes(modules)));
            assertEquals("module acme 2.0.1 (api " + Plugin.API + ", sha256 " + digest + ") from modules.jar", lines.get(0));
            assertEquals("module checks 2.0.1 (api " + Plugin.API + ", sha256 " + digest + ") from modules.jar", lines.get(1));
            assertTrue(lines.get(2).startsWith("plugin settled 1.2.0 "), lines.toString());
        }
    }

    @Test
    void aModuleOfADirectoryOfClassesHasNoDigest() throws IOException {
        Path services = Files.createDirectories(elsewhere.resolve("META-INF/services"));
        Files.writeString(services.resolve(Plugin.class.getName()), PluginFixtures.Acme.class.getName() + "\n");
        Path classes = Path.of(PluginFixtures.Acme.class.getProtectionDomain().getCodeSource().getLocation().getPath());
        try (URLClassLoader classPath = new URLClassLoader(new URL[] {elsewhere.toUri().toURL()}, PluginsTest.class.getClassLoader());
             Plugins plugins = Plugins.load(classPath, Optional.empty(), Map.of())) {
            assertTrue(plugins.describe().contains("module acme - (api " + Plugin.API + ", sha256 -) from " + classes), plugins.describe().toString());
        }
    }

    @Test
    void eachModuleThenEachPluginIsListedWithWhatItBringsItsSchemesOnceEveryComponentIsBuilt() throws Exception {
        Path modules = moduleJar("modules.jar", PluginFixtures.Acme.class, PluginFixtures.Serves.class);
        Path settled = jar("settled.jar", PluginFixtures.Settled.class);
        try (URLClassLoader classPath = classPath(modules); Plugins plugins = Plugins.load(classPath, Optional.of(dir), Map.of())) {
            Optional<String> moduleDigest = Optional.of(HexFormat.of().formatHex(sha256(Files.readAllBytes(modules))));
            Optional<String> pluginDigest = Optional.of(HexFormat.of().formatHex(sha256(Files.readAllBytes(settled))));
            Plugins.Listed serves = new Plugins.Listed("module", "serves", Optional.of("2.0.1"), Plugin.API, moduleDigest, Optional.of("modules.jar"),
                    List.of(), List.of(), List.of(), false);
            Plugins.Listed settledPlugin = new Plugins.Listed("plugin", "settled", Optional.of("1.2.0"), Plugin.API, pluginDigest, Optional.of("settled.jar"),
                    List.of(), List.of("depth-5"), List.of(), false);
            List<Plugins.Listed> before = List.of(new Plugins.Listed("module", "acme", Optional.of("2.0.1"), Plugin.API, moduleDigest,
                    Optional.of("modules.jar"), List.of(), List.of("sign"), List.of("upper"), false), serves, settledPlugin);
            assertEquals(before, plugins.list(), "no scheme before the components are built");
            plugins.components("acme", context());
            assertEquals(before, plugins.list(), "nor once one module's alone are built");
            plugins.components(context());
            assertEquals(List.of(new Plugins.Listed("module", "acme", Optional.of("2.0.1"), Plugin.API, moduleDigest, Optional.of("modules.jar"),
                    List.of("acme"), List.of("sign"), List.of("upper"), false), serves, settledPlugin), plugins.list(), "the schemes once every component is built");
        }
    }

    @Test
    void aModuleWithoutAVersionOrADigestIsListedWithoutThem() throws IOException {
        Path services = Files.createDirectories(elsewhere.resolve("META-INF/services"));
        Files.writeString(services.resolve(Plugin.class.getName()), PluginFixtures.Acme.class.getName() + "\n");
        Path classes = Path.of(PluginFixtures.Acme.class.getProtectionDomain().getCodeSource().getLocation().getPath());
        try (URLClassLoader classPath = new URLClassLoader(new URL[] {elsewhere.toUri().toURL()}, PluginsTest.class.getClassLoader());
             Plugins plugins = Plugins.load(classPath, Optional.empty(), Map.of())) {
            Plugins.Listed acme = plugins.list().stream().filter(l -> l.name().equals("acme")).findFirst().orElseThrow();
            assertEquals(new Plugins.Listed("module", "acme", Optional.empty(), Plugin.API, Optional.empty(), Optional.of(classes.toString()), List.of(),
                    List.of("sign"), List.of("upper"), false), acme);
        }
    }

    @Test
    void aPluginNeitherTakesAModulesNameNorReplacesWhatItBrings() throws IOException {
        Path modules = moduleJar("acme.jar", PluginFixtures.Acme.class);
        jar("acme.jar", PluginFixtures.AcmeAgain.class);
        try (URLClassLoader classPath = classPath(modules)) {
            assertRefused("plugin acme.jar: the name acme is module " + PluginFixtures.Acme.class.getName() + "'s already",
                    () -> Plugins.load(classPath, Optional.of(dir), Map.of()));
            Files.delete(dir.resolve("acme.jar"));
            jar("beta.jar", PluginFixtures.BetaWithAcmesScheme.class);
            try (Plugins plugins = Plugins.load(classPath, Optional.of(dir), Map.of())) {
                String refused = assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage();
                assertEquals("plugin beta: the scheme acme is module acme's already; a plugin adds and never replaces", refused);
            }
        }
    }

    @Test
    void aModuleIsCheckedAsAPluginIs() throws IOException {
        try (URLClassLoader twice = classPath(moduleJar("twice.jar", PluginFixtures.Acme.class, PluginFixtures.AcmeAgain.class))) {
            assertRefused("module " + PluginFixtures.AcmeAgain.class.getName() + ": the name acme is module " + PluginFixtures.Acme.class.getName() + "'s already",
                    () -> Plugins.load(twice, Optional.empty(), Map.of()));
        }
        try (URLClassLoader bad = classPath(moduleJar("bad.jar", PluginFixtures.BadName.class))) {
            assertRefused("module " + PluginFixtures.BadName.class.getName() + ": the name 'Acme' is not a lower-case letter",
                    () -> Plugins.load(bad, Optional.empty(), Map.of()));
        }
        try (URLClassLoader rail8 = classPath(moduleJar("rail8.jar", PluginFixtures.NamedRail8.class))) {
            assertRefused("module " + PluginFixtures.NamedRail8.class.getName() + ": the name rail8 stands for the platform itself",
                    () -> Plugins.load(rail8, Optional.empty(), Map.of()));
        }
        try (URLClassLoader next = classPath(moduleJar("next.jar", PluginFixtures.NextMinor.class))) {
            assertRefused("module " + PluginFixtures.NextMinor.class.getName() + ": built against api 0.6, which a node of api " + Plugin.API + " does not load",
                    () -> Plugins.load(next, Optional.empty(), Map.of()));
        }
        try (URLClassLoader failing = classPath(moduleJar("failing.jar", PluginFixtures.FailingSteps.class))) {
            assertRefused("module failing: steps() failed: java.lang.IllegalStateException: no steps today", () -> Plugins.load(failing, Optional.empty(), Map.of()));
        }
        Path missing = PluginJars.write(elsewhere.resolve("missing.jar"), "1", List.of("com.example.Missing"), PluginFixtures.classes());
        try (URLClassLoader broken = classPath(missing)) {
            String refused = assertRefused("the class path names a module that cannot be found: ", () -> Plugins.load(broken, Optional.empty(), Map.of()));
            assertTrue(refused.contains("com.example.Missing"), refused);
        }
    }

    @Test
    void theClassPathNamesAtMostSoManyModules(@TempDir Path build) throws IOException {
        Path sources = Files.createDirectories(build.resolve("src/m"));
        Path classes = Files.createDirectories(build.resolve("classes"));
        List<String> names = new java.util.ArrayList<>();
        for (int i = 0; i <= Plugins.MAX_MODULES; i++) {
            Files.writeString(sources.resolve("M" + i + ".java"), "package m; public final class M" + i + " implements dev.rail8.api.plugin.Plugin {"
                    + " public String name() { return \"m" + i + "\"; } public String api() { return API; } }");
            names.add("m.M" + i);
        }
        javax.tools.JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        String api = Path.of(Plugin.class.getProtectionDomain().getCodeSource().getLocation().getPath()).toString();
        List<String> args = new java.util.ArrayList<>(List.of("-d", classes.toString(), "-classpath", api));
        try (Stream<Path> files = Files.list(sources)) {
            files.forEach(f -> args.add(f.toString()));
        }
        assertEquals(0, javac.run(null, null, null, args.toArray(String[]::new)), "the test's modules compile");
        Path services = Files.createDirectories(classes.resolve("META-INF/services"));
        Files.writeString(services.resolve(Plugin.class.getName()), String.join("\n", names) + "\n");
        try (URLClassLoader many = new URLClassLoader(new URL[] {classes.toUri().toURL()}, NO_MODULES)) {
            assertRefused("the class path names more than " + Plugins.MAX_MODULES + " modules", () -> Plugins.load(many, Optional.empty(), Map.of()));
        }
        Files.writeString(services.resolve(Plugin.class.getName()), String.join("\n", names.subList(0, Plugins.MAX_MODULES)) + "\n");
        try (URLClassLoader enough = new URLClassLoader(new URL[] {classes.toUri().toURL()}, NO_MODULES);
             Plugins plugins = Plugins.load(enough, Optional.empty(), Map.of())) {
            assertEquals(Plugins.MAX_MODULES, plugins.describe().size());
        }
    }

    // --- admin services: a module's only, taken when the node asks for them

    static List<String> routes(List<AdminService> services) {
        return services.stream().map(s -> s.method() + " " + s.path()).toList();
    }

    @Test
    void aModulesAdminServicesAreBuiltOverItsSettingsWhenTheNodeAsks() throws IOException {
        try (URLClassLoader classPath = classPath(moduleJar("modules.jar", PluginFixtures.Serves.class, PluginFixtures.Acme.class));
             Plugins plugins = Plugins.load(classPath, Optional.empty(), Map.of())) {
            Map<String, List<AdminService>> services = plugins.services(Map.of());
            assertEquals(List.of("serves"), List.copyOf(services.keySet()), "a module that brings none is not listed");
            assertEquals(List.of("GET status", "POST status"), routes(services.get("serves")));
            assertEquals(List.of("GET status", "POST status", "POST extra"), routes(plugins.services(Map.of("RAIL8_SERVES_EXTRA", "1")).get("serves")));
            assertRefused("module serves: services() failed: java.lang.IllegalArgumentException: RAIL8_SERVES_EXTRA must be between 0 and 1, was 2",
                    () -> plugins.services(Map.of("RAIL8_SERVES_EXTRA", "2")));
        }
    }

    /** Loading, as {@code rail8 validate} and {@code rail8 test} do, never calls {@code services()}: only the node does. */
    @Test
    void loadingAloneNeverAsksForTheAdminServices() throws IOException {
        try (URLClassLoader classPath = classPath(moduleJar("failing.jar", PluginFixtures.FailingServices.class));
             Plugins plugins = Plugins.load(classPath, Optional.empty(), Map.of())) {
            assertEquals(List.of("failing-services"), plugins.describe().stream().map(line -> line.split(" ")[1]).toList(), "loaded");
            assertRefused("module failing-services: services() failed: java.lang.IllegalStateException: no services today", () -> plugins.services(Map.of()));
        }
    }

    @Test
    void aPluginOfTheDirectoryThatBringsAnAdminServiceIsRefusedNamingIt() throws IOException {
        jar("serves.jar", PluginFixtures.Serves.class);
        try (Plugins plugins = load()) {
            assertRefused("plugin serves: services() brings 2 admin services; only a module brings them, no plugin of RAIL8_PLUGINS",
                    () -> plugins.services(Map.of()));
        }
        jar("acme.jar", PluginFixtures.Acme.class);
        Files.delete(dir.resolve("serves.jar"));
        try (Plugins plugins = load()) {
            assertEquals(Map.of(), plugins.services(Map.of()), "a plugin that brings none is taken");
        }
    }

    @Test
    void anAdminServiceOutsideTheRulesIsRefusedNamingTheModule() throws IOException {
        String service = PluginFixtures.Service.class.getName();
        Map<Class<?>, String> refusals = Map.of(
                PluginFixtures.ServesTwice.class, "module twice: two admin services are POST a/b",
                PluginFixtures.ServesAPut.class, "module puts: the method of " + service + " is 'PUT'; an admin service is GET or POST",
                PluginFixtures.ServesNoPath.class, "module nulls: the path of " + service + " is 'null'; an admin service's path is 1 to 4 segments of [a-z0-9-]{1,32}",
                PluginFixtures.ServesTooMany.class, "module many: services() brings " + (Plugin.MAX_CONTRIBUTIONS + 1) + "; at most " + Plugin.MAX_CONTRIBUTIONS);
        for (Map.Entry<Class<?>, String> refused : refusals.entrySet()) {
            try (URLClassLoader classPath = classPath(moduleJar(refused.getKey().getSimpleName() + ".jar", refused.getKey()));
                 Plugins plugins = Plugins.load(classPath, Optional.empty(), Map.of())) {
                assertRefused(refused.getValue(), () -> plugins.services(Map.of()));
            }
        }
    }

    @Test
    void anAdminServicesPathIsOneToFourSegmentsOfLowerCaseLettersDigitsAndDashes() {
        String longest = "a".repeat(32);
        for (String path : List.of("a", "status", "0-9", "a/b", "mappings/compile", "a/b/c/d", longest, longest + "/" + longest)) {
            assertTrue(Plugins.servicePath(path), path);
        }
        for (String path : List.of("", "/a", "a/", "a//b", "A", "a_b", "a.b", "..", "a/../b", "a b", "a/b/c/d/e", "a".repeat(33), "é")) {
            assertTrue(!Plugins.servicePath(path), path);
        }
    }

    @Test
    void aModulesCommandIsTakenWithItsUsageAndRunsWithTheModulesContextClassLoader() throws Exception {
        try (URLClassLoader classPath = classPath(moduleJar("modules.jar", PluginFixtures.Commands.class, PluginFixtures.Acme.class));
             Plugins plugins = Plugins.load(classPath, Optional.empty(), Map.of())) {
            assertEquals(Map.of("sample", "<words>\nsay the words"), plugins.commands());
            assertEquals(List.of(false, true), plugins.list().stream().map(Plugins.Listed::command).toList(), "acme brings none, sample one");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ClassLoader before = Thread.currentThread().getContextClassLoader();
            try (PrintStream o = new PrintStream(out, true, StandardCharsets.UTF_8)) {
                assertEquals(0, plugins.run("sample", new CommandContext(List.of("a", "b"), Map.of(), o, o, RT.clock())));
            }
            assertEquals(List.of("a b at " + RT.clock().instant() + ", own loader true"), out.toString(StandardCharsets.UTF_8).lines().toList());
            assertSame(before, Thread.currentThread().getContextClassLoader(), "the caller's context class loader back");
            String none = assertThrows(IllegalArgumentException.class,
                    () -> plugins.run("acme", new CommandContext(List.of(), Map.of(), System.out, System.err, RT.clock()))).getMessage();
            assertEquals("module acme brings no command", none);
        }
    }

    @Test
    void aPluginOfTheDirectoryThatBringsACommandIsRefusedNamingIt() throws IOException {
        jar("sample.jar", PluginFixtures.Commands.class);
        assertRefused("plugin sample: command() brings a command; only a module brings one, no plugin of RAIL8_PLUGINS", () -> load().close());
    }

    @Test
    void aModuleNamedAsACommandOfTheCommandLinesOwnBringsNoCommand() throws IOException {
        assertEquals(List.of("validate", "test", "lock", "migrate", "deploy", "undeploy", "config", "user", "bootstrap", "key", "new-adapter", "help"), Plugins.CLI_COMMANDS);
        try (URLClassLoader deploy = classPath(moduleJar("deploy.jar", PluginFixtures.CommandsAsDeploy.class))) {
            assertRefused("module deploy: its command is the CLI's own deploy", () -> Plugins.load(deploy, Optional.empty(), Map.of()).close());
        }
        try (URLClassLoader named = classPath(moduleJar("named.jar", PluginFixtures.NamedDeploy.class));
             Plugins plugins = Plugins.load(named, Optional.empty(), Map.of())) {
            assertEquals(Map.of(), plugins.commands(), "without a command it loads");
        }
    }

    @Test
    void aCommandOutsideTheRulesIsRefusedNamingTheModule() throws IOException {
        String says = PluginFixtures.Says.class.getName();
        Map<Class<?>, String> refusals = Map.of(
                PluginFixtures.NullCommand.class, "module null-command: command() is null",
                PluginFixtures.FailingCommand.class, "module failing-command: command() failed: java.lang.IllegalStateException: no command today",
                PluginFixtures.NullUsage.class, "module null-usage: the usage of " + says + " is null",
                PluginFixtures.LookupUsage.class, "module lookup-usage: usage() of " + PluginFixtures.LookupUsageCommand.class.getName()
                        + " failed: java.util.ServiceConfigurationError: no provider of the usage",
                PluginFixtures.TabbedUsage.class, "module tabbed: the usage of " + says + " holds U+0009 on line 1; no control or format character");
        for (Map.Entry<Class<?>, String> refused : refusals.entrySet()) {
            try (URLClassLoader classPath = classPath(moduleJar(refused.getKey().getSimpleName() + ".jar", refused.getKey()))) {
                assertRefused(refused.getValue(), () -> Plugins.load(classPath, Optional.empty(), Map.of()).close());
            }
        }
    }

    @Test
    void aUsageIsAtMostSixteenLinesOfAHundredAndTwentyCharsWithNoControlOrFormatCharacter() {
        String sixteen = String.join("\n", java.util.Collections.nCopies(16, "x"));
        for (String usage : List.of("", "<file> [--twice]", "<file>\nprint the file", "\n", sixteen, "x".repeat(120), "é ü 日本 ✓")) {
            assertEquals(Optional.empty(), Plugins.usageRefusal(usage), usage);
        }
        Map<String, String> refused = Map.of(
                sixteen + "\nx", "has 17 lines; at most 16",
                sixteen + "\n", "has 17 lines; at most 16",
                "a\n" + "x".repeat(121), "has 121 chars on line 2; at most 120",
                "a\tb", "holds U+0009 on line 1; no control or format character",
                "a\r\nb", "holds U+000D on line 1; no control or format character",
                "a\u0085b", "holds U+0085 on line 1; no control or format character",
                "a\nb\u202Ec", "holds U+202E on line 2; no control or format character",
                "\u200B", "holds U+200B on line 1; no control or format character");
        refused.forEach((usage, why) -> assertEquals(Optional.of(why), Plugins.usageRefusal(usage), usage));
    }

    // --- refused while loading: IllegalArgumentException, the configuration is refused

    @Test
    void theDirectoryMustBeOne() throws IOException {
        assertRefused("RAIL8_PLUGINS names no directory: " + dir.resolve("missing"), () -> Plugins.load(NO_MODULES, Optional.of(dir.resolve("missing")), Map.of()));
        Path file = Files.writeString(dir.resolve("plugins"), "");
        assertRefused("RAIL8_PLUGINS names no directory: " + file, () -> Plugins.fromEnv(Map.of(Plugins.ENV, file.toString())));
    }

    @Test
    void anEntryIsAJarOrADirectoryOfJars() throws IOException {
        Files.writeString(dir.resolve("README.txt"), "");
        assertRefused("plugin README.txt: an entry of RAIL8_PLUGINS is a .jar or a directory of jars", this::load);
        Files.delete(dir.resolve("README.txt"));
        Files.createDirectory(dir.resolve("empty"));
        assertRefused("plugin empty: the directory holds no .jar", this::load);
    }

    @Test
    void anEntryNamesAtMostOnePluginOfItsOwnAndSomething() throws IOException {
        Path none = jar("none.jar");
        assertRefused("plugin none.jar: its jars name 0 implementations of dev.rail8.api.plugin.Plugin in META-INF/services and no implementations of "
                + "dev.rail8.api.adapter.Adapter; an entry names adapters, at most one plugin, or both", this::load);
        Files.delete(none);
        Path two = jar("two.jar", PluginFixtures.Acme.class, PluginFixtures.BetaWithAcmesScheme.class);
        assertRefused("plugin two.jar: its jars name 2 implementations", this::load);
        Files.delete(two);
        PluginJars.write(dir.resolve("missing.jar"), "1", List.of("com.example.Missing"), PluginFixtures.classes());
        String broken = assertRefused("plugin missing.jar: its implementation cannot be built: ", this::load);
        assertTrue(broken.contains("com.example.Missing"), broken);
    }

    @Test
    void aPluginWhoseJarCannotBeReadIsRefusedNamingIt() throws IOException {
        Path mem = Path.of("/proc/self/mem");
        assumeTrue(Files.isReadable(mem), "a file every read of which fails from its first byte: Linux's /proc/self/mem");
        Path acme = Files.createDirectory(dir.resolve("acme"));
        PluginJars.write(acme.resolve("a.jar"), "1", List.of(PluginFixtures.Acme.class.getName()), PluginFixtures.classes());
        Files.createSymbolicLink(acme.resolve("b.jar"), mem);
        assertRefused("plugin acme: its jars cannot be read: ", this::load);
    }

    @Test
    void aNameIsALowerCaseLabelNoOtherPluginHasAndNotRail8() throws IOException {
        Path bad = jar("bad.jar", PluginFixtures.BadName.class);
        assertRefused("plugin bad.jar: the name 'Acme' is not a lower-case letter followed by at most 63 lower-case letters, digits or dashes",
                this::load);
        Files.delete(bad);
        Path none = jar("none.jar", PluginFixtures.NullName.class);
        assertRefused("plugin none.jar: the name 'null' is not a lower-case letter", this::load);
        Files.delete(none);
        Path rail8 = jar("rail8.jar", PluginFixtures.NamedRail8.class);
        assertRefused("plugin rail8.jar: the name rail8 stands for the platform itself", this::load);
        Files.delete(rail8);
        jar("a.jar", PluginFixtures.Acme.class);
        jar("b.jar", PluginFixtures.AcmeAgain.class);
        assertRefused("plugin b.jar: the name acme is plugin a.jar's already", this::load);
    }

    @Test
    void aPluginBuiltAgainstAnotherApiIsRefused() throws IOException {
        Path next = jar("next.jar", PluginFixtures.NextMinor.class);
        assertRefused("plugin next.jar: built against api 0.6, which a node of api " + Plugin.API + " does not load", this::load);
        Files.delete(next);
        jar("old.jar", PluginFixtures.OnApi03.class);
        assertEquals("plugin old.jar: built against api 0.3, which a node of api " + Plugin.API + " does not load; build it again on the contract of api "
                + Plugin.API, assertRefused("plugin old.jar: ", this::load));
        Files.delete(dir.resolve("old.jar"));
        jar("latest.jar", PluginFixtures.NoVersion.class);
        assertRefused("plugin latest.jar: built against api latest, which a node of api " + Plugin.API + " does not load", this::load);
    }

    @Test
    void aPluginBuiltAgainstApi04LoadsWhileTheComponentsMove() throws IOException {
        jar("old.jar", PluginFixtures.OnApi04.class);
        try (Plugins plugins = load()) {
            assertEquals(List.of("on-api-04"), plugins.list().stream().map(Plugins.Listed::name).toList());
            assertEquals("0.4", plugins.list().getFirst().api());
        }
    }

    @Test
    void aJarWithAdaptersAndNoPluginLoads() throws IOException {
        System.clearProperty(PluginFixtures.ENDED);
        jar("hooks.jar", List.of(), List.of(PluginFixtures.Hook.class));
        Plugins plugins = load();
        try {
            List<Component> components = plugins.components(context());
            assertEquals(List.of("hook"), schemes(components));
            assertInstanceOf(AdapterComponent.class, components.getFirst());
            assertEquals(List.of("adapter hook 1.2.0 (api " + Adapter.API + ") from hooks.jar"), plugins.describe());
            assertEquals(List.of(new Plugins.Listed("adapter", "hook", Optional.of("1.2.0"), Adapter.API, Optional.empty(), Optional.of("hooks.jar"),
                    List.of("hook"), List.of(), List.of(), false)), plugins.list());
        } finally {
            plugins.close();
        }
        assertEquals("hook;", System.getProperty(PluginFixtures.ENDED), "end() is called once, at the close");
        plugins.close();
        assertEquals("hook;", System.getProperty(PluginFixtures.ENDED), "and never again");
    }

    /**
     * A check's build and then a run's, as {@code rail8 test} makes them on one loaded set: each build begins its own instance of
     * the adapter, never one already begun, and the close ends each instance once.
     */
    @Test
    void aSecondBuildBeginsAFreshInstanceAndTheCloseEndsEachOnce() throws IOException {
        System.clearProperty(PluginFixtures.HOOK_BEGUN);
        System.clearProperty(PluginFixtures.HOOK_ENDED);
        jar("hooks.jar", List.of(), List.of(PluginFixtures.Hook.class));
        Plugins plugins = load();
        try {
            assertEquals(List.of("hook"), schemes(plugins.components(context(), false)));
            assertEquals(List.of("hook"), schemes(plugins.components(context())));
        } finally {
            plugins.close();
        }
        List<String> begun = List.of(System.getProperty(PluginFixtures.HOOK_BEGUN, "").split(";"));
        assertEquals(2, begun.size(), "each build began an instance: " + begun);
        assertEquals(2, Set.copyOf(begun).size(), "no instance was begun twice: " + begun);
        List<String> ended = List.of(System.getProperty(PluginFixtures.HOOK_ENDED, "").split(";"));
        assertEquals(Set.copyOf(begun), Set.copyOf(ended), "the close ended each instance begun");
        assertEquals(2, ended.size(), "each one once: " + ended);
    }

    /** Ending the adapters waits for each one's end; the close after it ends none of them again. */
    @Test
    void endingTheAdaptersWaitsForEachEndAndTheCloseEndsNoneAgain() throws IOException {
        System.clearProperty(PluginFixtures.ENDED);
        System.clearProperty(PluginFixtures.HELD_ENDED);
        jar("hooks.jar", List.of(), List.of(PluginFixtures.Hook.class, PluginFixtures.HeldEnd.class));
        Plugins plugins = load();
        try {
            plugins.components(context());
            Future<Void> ending = plugins.end(RT.timer(), Duration.ofSeconds(10));
            assertEquals("hook;", System.getProperty(PluginFixtures.ENDED), "each adapter's end was called");
            assertEquals("held;", System.getProperty(PluginFixtures.HELD_ENDED));
            assertFalse(ending.isComplete(), "the ending waits for the end still running");
            heldEnd().complete();
            assertTrue(ending.succeeded(), "and is over once it completed");
        } finally {
            plugins.close();
        }
        assertEquals("hook;", System.getProperty(PluginFixtures.ENDED), "the close ends no adapter again");
        assertEquals("held;", System.getProperty(PluginFixtures.HELD_ENDED));
    }

    /** An end that does not complete within the bound is given up on: the ending is over, and it never fails. */
    @Test
    void endingTheAdaptersGivesUpOnAnEndThatOutlivesTheBound() throws IOException {
        jar("held.jar", List.of(), List.of(PluginFixtures.HeldEnd.class));
        try (Plugins plugins = load()) {
            plugins.components(context());
            Future<Void> ending = plugins.end(RT.timer(), Duration.ofSeconds(10));
            RT.clock().advance(Duration.ofSeconds(9));
            assertFalse(ending.isComplete(), "the ending waits within its bound");
            RT.clock().advance(Duration.ofSeconds(1));
            assertTrue(ending.succeeded(), "the bound passed: the ending is over, not failed");
            heldEnd().complete();
        }
    }

    private static Promise<Void> heldEnd() {
        @SuppressWarnings("unchecked") Promise<Void> held = (Promise<Void>) System.getProperties().get(PluginFixtures.HELD_END);
        return held;
    }

    /** An adapter's translations are read from its own jar, not from where the node's classes are. */
    @Test
    void anAdaptersTranslationsAreReadFromItsJar() throws IOException {
        Path jar = jar("hooks.jar", List.of(), List.of(PluginFixtures.Hook.class));
        try (FileSystem zip = FileSystems.newFileSystem(jar)) {
            Path german = zip.getPath("META-INF/rail8/texts/hook/de.json");
            Files.createDirectories(german.getParent());
            Files.writeString(german, "{\"hook.field.topic.label\": \"Thema\"}");
        }
        try (Plugins plugins = load()) {
            Map<String, Component> components = plugins.components(context()).stream().collect(Collectors.toMap(Component::scheme, c -> c));
            ComponentTexts texts = ComponentTexts.read(components);
            assertEquals("Thema", texts.of("hook", "de").map(de -> de.getString("hook.field.topic.label")).orElse(null), "the jar's German text");
        }
    }

    @Test
    void aJarWithBothRegistersEachAdapterAndEachPluginOnce() throws IOException {
        jar("both.jar", List.of(PluginFixtures.Acme.class), List.of(PluginFixtures.Hook.class));
        try (Plugins plugins = load()) {
            assertEquals(List.of("acme", "hook"), schemes(plugins.components(context())));
            assertEquals(List.of("plugin acme", "adapter hook"), plugins.list().stream().map(l -> l.kind() + " " + l.name()).toList());
        }
        Files.delete(dir.resolve("both.jar"));
        Path modules = PluginJars.write(elsewhere.resolve("both.jar"), "2.0.1", List.of(PluginFixtures.Acme.class.getName()),
                List.of(PluginFixtures.Hook.class.getName()), PluginFixtures.classes());
        try (URLClassLoader classPath = classPath(modules); Plugins plugins = Plugins.load(classPath, Optional.empty(), Map.of())) {
            assertEquals(List.of("acme", "hook"), schemes(plugins.components(context())));
            assertEquals(List.of("module acme", "adapter hook"), plugins.list().stream().map(l -> l.kind() + " " + l.name()).toList());
        }
    }

    @Test
    void aNameHeldByAComponentAndAnAdapterRefusesTheStartNamingBoth() throws IOException {
        jar("a.jar", PluginFixtures.Acme.class);
        jar("b.jar", List.of(), List.of(PluginFixtures.AcmeAdapter.class));
        try (Plugins plugins = load()) {
            assertEquals("adapter " + PluginFixtures.AcmeAdapter.class.getName() + " of b.jar: the type acme is plugin acme's scheme already",
                    assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage());
        }
    }

    /** Loading warns once about each adapter without a title, as a screen could not name it. */
    @Test
    void loadingWarnsOfAnAdapterWithoutATitle() throws IOException {
        jar("a.jar", List.of(), List.of(PluginFixtures.Hook.class));
        List<String> warned = new CopyOnWriteArrayList<>();
        Logger logger = Logger.getLogger(Adapters.class.getName());
        Handler capture = new Handler() {
            @Override public void publish(LogRecord r) { if (r.getLevel() == Level.WARNING) warned.add(r.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        logger.addHandler(capture);
        try (Plugins plugins = load()) {
            assertEquals(1, warned.stream().filter(w -> w.contains("(type hook) declares no title")).count(), warned.toString());
        } finally {
            logger.removeHandler(capture);
        }
    }

    @Test
    void twoAdaptersOfOneTypeAreRefusedNamingBoth() throws IOException {
        jar("a.jar", List.of(), List.of(PluginFixtures.Hook.class));
        jar("b.jar", List.of(), List.of(PluginFixtures.HookAgain.class));
        assertEquals("adapter " + PluginFixtures.HookAgain.class.getName() + " of b.jar: the type hook is adapter " + PluginFixtures.Hook.class.getName()
                + " of a.jar's already", assertRefused("adapter ", this::load));
    }

    @Test
    void anAdapterTheNodeDoesNotRunIsRefusedAtLoadNamingIt() throws IOException {
        jar("late.jar", List.of(), List.of(PluginFixtures.NextApiAdapter.class));
        assertRefused("adapter " + PluginFixtures.NextApiAdapter.class.getName() + " of late.jar (type late): built against api 0.6, which a node of api "
                + Adapter.API + " does not load", this::load);
        Files.delete(dir.resolve("late.jar"));
        jar("mute.jar", List.of(), List.of(PluginFixtures.DeclaresWhatItLacks.class));
        assertRefused("adapter " + PluginFixtures.DeclaresWhatItLacks.class.getName() + " of mute.jar (type mute): declares a receive side but does not "
                + "implement Receives", this::load);
    }

    /** A receive side the node cannot run, or one on the node's HTTP port that the port cannot serve, is refused at load. */
    @Test
    void anAdapterThatReceivesInRoundsLoads() throws IOException {
        jar("tick.jar", List.of(), List.of(PluginFixtures.Ticker.class));
        Plugins plugins = load();
        try {
            assertEquals(List.of("tick"), schemes(plugins.components(context())));
        } finally {
            plugins.close();
        }
    }

    @Test
    void aReceiveSideTheNodeCannotServeIsRefusedAtLoadNamingIt() throws IOException {
        jar("bare.jar", List.of(), List.of(PluginFixtures.Bare.class));
        assertRefused("adapter " + PluginFixtures.Bare.class.getName() + " of bare.jar (type bare): receives on the node's HTTP port, but its flow form has "
                + "no HttpIngress.ADDRESS", this::load);
        Files.delete(dir.resolve("bare.jar"));
        jar("picky.jar", List.of(), List.of(PluginFixtures.Picky.class));
        assertRefused("adapter " + PluginFixtures.Picky.class.getName() + " of picky.jar (type picky): receives on the node's HTTP port, which reads "
                + "[BASIC, API_KEY, CERTIFICATE, OAUTH2], but presents [BASIC]", this::load);
    }

    @Test
    void anAdapterWhoseBeginThrowsRefusesTheStartNamingIt() throws IOException {
        jar("tap.jar", List.of(), List.of(PluginFixtures.FailingBegin.class));
        try (Plugins plugins = load()) {
            assertEquals("adapter " + PluginFixtures.FailingBegin.class.getName() + " of tap.jar: begin() failed: java.lang.IllegalStateException: no begin today",
                    assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage());
        }
    }

    @Test
    void whileTheApiIs0xOnlyItsOwnMinorLoadsFrom1OnAMinorUpToTheNodes() {
        assertTrue(Plugins.loads("0.1", "0.1") && Plugins.loads("0.2", "0.2"));
        assertTrue(!Plugins.loads("0.1", "0.2") && !Plugins.loads("0.2", "0.1") && !Plugins.loads("0.1", "1.0"));
        assertTrue(Plugins.loads("1.2", "1.0") && Plugins.loads("1.2", "1.2"));
        assertTrue(!Plugins.loads("1.2", "1.3") && !Plugins.loads("1.2", "2.0") && !Plugins.loads("2.0", "1.0"));
        assertTrue(!Plugins.loads("1.2", "1") && !Plugins.loads("1.2", "1.2.0") && !Plugins.loads("1.2", "1.x") && !Plugins.loads("1.2", ""));
    }

    @Test
    void everyLimitIsFinite() throws IOException {
        for (int i = 0; i <= Plugins.MAX_PLUGINS; i++) Files.createDirectory(dir.resolve("p" + i));
        assertRefused("RAIL8_PLUGINS holds " + (Plugins.MAX_PLUGINS + 1) + " entries; at most " + Plugins.MAX_PLUGINS, this::load);
        for (int i = 1; i <= Plugins.MAX_PLUGINS; i++) Files.delete(dir.resolve("p" + i));
        for (int i = 0; i <= Plugins.MAX_JARS; i++) Files.writeString(dir.resolve("p0").resolve("lib" + i + ".jar"), "");
        assertRefused("plugin p0: the directory holds " + (Plugins.MAX_JARS + 1) + " jars; at most " + Plugins.MAX_JARS, this::load);
    }

    // --- refused while merging: a plugin adds and never replaces

    @Test
    void aStepTypeOrLanguageAModuleHasRefusesTheConfigurationNamingBothOwners() throws IOException {
        try (URLClassLoader classPath = classPath(moduleJar("acme.jar", PluginFixtures.Acme.class))) {
            jar("signs.jar", PluginFixtures.SignsToo.class);
            assertRefused("plugin signs-too: the step type sign is module acme's already; a plugin adds and never replaces",
                    () -> Plugins.load(classPath, Optional.of(dir), Map.of()));
            Files.delete(dir.resolve("signs.jar"));
            jar("upper.jar", PluginFixtures.UpperToo.class);
            assertRefused("plugin upper-too: the expression language upper is module acme's already; a plugin adds and never replaces",
                    () -> Plugins.load(classPath, Optional.of(dir), Map.of()));
        }
    }

    @Test
    void aBuiltInStepTypeRefusesTheConfigurationNamingTheModuleOrPlugin() throws IOException {
        jar("built-in.jar", PluginFixtures.BuiltInStepType.class);
        assertRefused("plugin built-in-step: the step type route is built in", this::load);
        try (URLClassLoader classPath = classPath(moduleJar("route.jar", PluginFixtures.BuiltInStepType.class))) {
            assertRefused("module built-in-step: the step type route is built in", () -> Plugins.load(classPath, Optional.empty(), Map.of()));
        }
    }

    /**
     * The types {@code when} and {@code otherwise} name a router's ways in the labels, and {@code end} ends a message where it
     * stands: a plugin or module that brings one of them is refused as it loads, named.
     */
    @Test
    void aStepTypeThePlatformKeepsRefusesTheConfigurationNamingTheModuleOrPlugin() throws IOException {
        jar("way.jar", PluginFixtures.WayStepType.class);
        assertRefused("plugin way-step: the step type when names a router's branches", this::load);
        Files.delete(dir.resolve("way.jar"));
        jar("otherwise.jar", PluginFixtures.OtherwiseStepType.class);
        assertRefused("plugin otherwise-step: the step type otherwise names a router's branches", this::load);
        Files.delete(dir.resolve("otherwise.jar"));
        jar("end.jar", PluginFixtures.EndStepType.class);
        assertRefused("plugin end-step: the step type end is the platform's: it ends a message where it stands", this::load);
        try (URLClassLoader classPath = classPath(moduleJar("end-module.jar", PluginFixtures.EndStepType.class))) {
            assertRefused("module end-step: the step type end is the platform's: it ends a message where it stands",
                    () -> Plugins.load(classPath, Optional.empty(), Map.of()));
        }
    }

    @Test
    void aSchemeAnotherPluginHasRefusesTheStartNamingBothOwners() throws IOException {
        jar("a.jar", PluginFixtures.Acme.class);
        jar("b.jar", PluginFixtures.BetaWithAcmesScheme.class);
        try (Plugins plugins = load()) {
            String refused = assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage();
            assertEquals("plugin beta: the scheme acme is plugin acme's already; a plugin adds and never replaces", refused);
        }
        Files.delete(dir.resolve("a.jar"));
        Files.delete(dir.resolve("b.jar"));
        jar("mock.jar", PluginFixtures.MockScheme.class);
        try (Plugins plugins = load()) {
            String refused = assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage();
            assertEquals("plugin mock-scheme: the scheme mock is the platform's mock", refused);
        }
        Files.delete(dir.resolve("mock.jar"));
        jar("rail8.jar", PluginFixtures.PlatformScheme.class);
        try (Plugins plugins = load()) {
            String refused = assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage();
            assertEquals("plugin platform-scheme: the scheme rail8 is the platform's own", refused);
        }
    }

    /**
     * The schemes {@code rail8} and {@code step}, and every scheme that starts {@code rail8.} or {@code step.}, are refused:
     * the platform's own texts and the steps' are keyed under them.
     */
    @Test
    void aSchemeThatTheTextKeysOfThePlatformOrOfTheStepsUseRefusesTheStart() throws IOException {
        Map<String, Class<?>> fixtures = Map.of("step", PluginFixtures.StepScheme.class, "rail8.x", PluginFixtures.PlatformDotScheme.class,
                "step.x", PluginFixtures.StepDotScheme.class);
        for (Map.Entry<String, Class<?>> fixture : new java.util.TreeMap<>(fixtures).entrySet()) {
            jar("reserved.jar", fixture.getValue());
            try (Plugins plugins = load()) {
                String refused = assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage();
                assertTrue(refused.contains(": the scheme " + fixture.getKey() + " is the platform's own"), refused);
            }
            Files.delete(dir.resolve("reserved.jar"));
        }
    }

    /** Only the platform's internal adapters send without a connection: a plugin's out direction that reaches none is refused. */
    @Test
    void aComponentThatSendsWithoutAConnectionRefusesTheStartNamingThePlugin() throws IOException {
        jar("loner.jar", PluginFixtures.SendsWithoutConnection.class);
        try (Plugins plugins = load()) {
            String refused = assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage();
            assertEquals("plugin loner: the out direction of scheme loner reaches no connection: only the platform's internal adapters [direct, mock] send"
                    + " without one", refused);
        }
    }

    @Test
    void aNullSchemeOrLanguageIsRefusedNamingThePlugin() throws IOException {
        jar("null.jar", PluginFixtures.NullKeys.class);
        try (Plugins plugins = load()) {
            String refused = assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage();
            assertEquals("plugin null-keys: the scheme of " + PluginFixtures.Named.class.getName() + " is null", refused);
        }
        Files.delete(dir.resolve("null.jar"));
        jar("null.jar", PluginFixtures.NullLanguage.class);
        assertRefused("plugin null-language: the expression language of " + PluginFixtures.Language.class.getName() + " is null", this::load);
    }

    @Test
    void aComponentWhoseSettingsCannotBeDescribedRefusesTheStartNamingThePlugin() throws IOException {
        jar("badly.jar", PluginFixtures.BadSettings.class);
        try (Plugins plugins = load()) {
            String refused = assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage();
            assertEquals("plugin badly-described: forms() of " + PluginFixtures.BadlyDescribed.class.getName()
                    + " failed: java.lang.IllegalArgumentException: field 'Max': a name is a lower-case letter, then at most 63 letters or digits", refused);
        }
    }

    @Test
    void aComponentThatReadsCredentialsButBuildsNoConsumerOverAnEntryRefusesTheStartNamingThePlugin() throws IOException {
        jar("entered.jar", PluginFixtures.Entered.class);
        try (Plugins plugins = load()) {
            assertEquals(List.of("entered"), plugins.components(context()).stream().map(Component::scheme).toList());
        }
        Files.delete(dir.resolve("entered.jar"));
        jar("unentered.jar", PluginFixtures.Unentered.class);
        try (Plugins plugins = load()) {
            String refused = assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage();
            assertEquals("plugin unentered: scheme unentered reads the credentials [BASIC] "
                    + "but does not override consumer(Inbound, Entry), through which its consumers hand them to the node's entry", refused);
        }
    }

    @Test
    void aComponentWhoseSettingsAreNullRefusesTheStartNamingThePlugin() throws IOException {
        jar("unsaid.jar", PluginFixtures.NullSettings.class);
        try (Plugins plugins = load()) {
            String refused = assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage();
            assertEquals("plugin null-settings: forms() of " + PluginFixtures.NullDescribed.class.getName() + " is null", refused);
        }
    }

    @Test
    void aPluginThatThrowsOrBringsTooMuchRefusesTheConfigurationNamingIt() throws IOException {
        jar("failing.jar", PluginFixtures.FailingSteps.class);
        assertRefused("plugin failing: steps() failed: java.lang.IllegalStateException: no steps today", this::load);
        Files.delete(dir.resolve("failing.jar"));
        jar("many.jar", PluginFixtures.TooManySteps.class);
        assertRefused("plugin too-many: steps() brings " + (Plugin.MAX_CONTRIBUTIONS + 1) + "; at most " + Plugin.MAX_CONTRIBUTIONS, this::load);
    }

    /** {@code call} throws an {@link IllegalArgumentException} whose message starts with {@code start}; the message. */
    private static String assertRefused(String start, org.junit.jupiter.api.function.Executable call) {
        String message = assertThrows(IllegalArgumentException.class, call).getMessage();
        assertTrue(message.startsWith(start), () -> "expected a refusal starting with\n  " + start + "\nbut was\n  " + message);
        return message;
    }

    private static Object invoke(Object target, String method) {
        try {
            return target.getClass().getMethod(method).invoke(target);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static byte[] sha256(byte[] bytes) throws NoSuchAlgorithmException {
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }
}
