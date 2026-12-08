package dev.rail8.runtime;

import dev.rail8.api.Ack;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.Headers;
import dev.rail8.api.Inbound;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.components.http.HttpAdapter;
import dev.rail8.runtime.plugin.Plugins;
import dev.rail8.runtime.plugin.fixture.PluginFixtures;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.PluginJars;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shipped modules beside a plugin, on the tests' class path, which holds them as the node's does: a plugin of
 * {@code RAIL8_PLUGINS} comes after them and takes nothing of theirs; the jq module reads its own setting.
 */
class ShippedModulesTest {

    static final FakeRuntime RT = FakeRuntime.create();
    static Vertx vertx;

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

    static List<String> types(List<StepFactory> steps) {
        return steps.stream().map(StepFactory::type).toList();
    }

    static List<String> schemes(List<Component> components) {
        return components.stream().map(Component::scheme).toList();
    }

    static Path plugin(Path dir, Class<?> provider) throws IOException {
        PluginJars.write(dir.resolve(provider.getSimpleName() + ".jar"), "1.0", List.of(provider.getName()), PluginFixtures.classes());
        return dir;
    }

    /** {@code rail8 test} builds the direct adapter again for each case: each build is an instance of its own. */
    @Test
    void anAdapterBuiltAloneIsAFreshInstanceEachTime() {
        try (Plugins plugins = Plugins.fromEnv(Map.of())) {
            List<Component> first = plugins.components("direct", context());
            List<Component> second = plugins.components("direct", context());
            assertEquals(List.of("direct"), schemes(first));
            assertEquals(List.of("direct"), schemes(second));
            Inbound orders = new Inbound("orders", Optional.empty(), Map.of("address", "/orders"), 1024);
            Consumer one = first.getFirst().consumer(orders, e -> Future.succeededFuture(new Ack.Accepted(e.id())));
            Consumer other = second.getFirst().consumer(orders, e -> Future.succeededFuture(new Ack.Accepted(e.id())));
            one.start().await();
            other.start().await();   // the address of one instance is free in the other
            one.stop().await();
            other.stop().await();
            assertEquals(List.of(), plugins.components("none", context()), "nothing has that name");
        }
    }

    @Test
    void aPluginsContributionsFollowTheModules(@TempDir Path dir) throws IOException {
        try (Plugins plugins = Plugins.fromEnv(Map.of(Plugins.ENV, plugin(dir, PluginFixtures.Acme.class).toString()))) {
            assertEquals(List.of("acme", "http", "sftp", "direct"), schemes(plugins.components(context())), "the modules, the plugin's, then the adapters");
            assertEquals(List.of("jq", "mapping", "xsd", "xslt", "sign"), types(plugins.steps()));
            assertEquals(List.of("xpath", "upper"), plugins.languages().stream().map(Expressions::language).toList());
            List<String> described = plugins.describe();
            assertTrue(described.get(described.size() - 4).startsWith("plugin acme 1.0 ") && described.get(described.size() - 3).startsWith("adapter http ")
                    && described.get(described.size() - 2).startsWith("adapter sftp ") && described.getLast().startsWith("adapter direct "), described.toString());
        }
    }

    @Test
    void aPluginBringingAShippedStepTypeOrSchemeIsRefusedNamingBothOwners(@TempDir Path dir) throws IOException {
        Path steps = plugin(Files.createDirectory(dir.resolve("step")), PluginFixtures.ShippedStepType.class);
        IllegalArgumentException step = assertThrows(IllegalArgumentException.class, () -> Plugins.fromEnv(Map.of(Plugins.ENV, steps.toString())));
        assertEquals("plugin shipped-step: the step type xslt is module xslt's already; a plugin adds and never replaces", step.getMessage());
        Path schemes = plugin(Files.createDirectory(dir.resolve("scheme")), PluginFixtures.ShippedScheme.class);
        try (Plugins plugins = Plugins.fromEnv(Map.of(Plugins.ENV, schemes.toString()))) {
            String refused = assertThrows(IllegalStateException.class, () -> plugins.components(context())).getMessage();
            assertTrue(refused.startsWith("adapter " + HttpAdapter.class.getName() + " of ") && refused.endsWith(": the type http is plugin shipped-scheme's scheme already"),
                    "the http adapter refuses the plugin that brings its type: " + refused);
        }
    }

    @Test
    void aBlankPluginDirectoryLoadsTheModulesAlone() {
        try (Plugins unset = Plugins.fromEnv(Map.of()); Plugins blank = Plugins.fromEnv(Map.of(Plugins.ENV, " "))) {
            assertEquals(unset.describe(), blank.describe());
        }
    }

    /** {@code RAIL8_JQ_MAX_RECURSION_DEPTH} is the jq module's: 100 holds a count-down from 50, 10 does not, 0 is refused. */
    @Test
    void theJqModuleReadsItsRecursionDepthFromTheEnvironment() {
        try (Plugins deep = Plugins.fromEnv(Map.of("RAIL8_JQ_MAX_RECURSION_DEPTH", "100"));
             Plugins shallow = Plugins.fromEnv(Map.of("RAIL8_JQ_MAX_RECURSION_DEPTH", "10"))) {
            assertEquals("50", countDown(deep, "50"));
            assertThrows(RuntimeException.class, () -> countDown(shallow, "50"));
        }
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> Plugins.fromEnv(Map.of("RAIL8_JQ_MAX_RECURSION_DEPTH", "0")));
        assertEquals("module jq: steps() failed: java.lang.IllegalArgumentException: RAIL8_JQ_MAX_RECURSION_DEPTH must be between 1 and 4194304, was 0",
                refused.getMessage());
    }

    private static String countDown(Plugins plugins, String from) {
        StepFactory jq = plugins.steps().stream().filter(f -> f.type().equals("jq")).findFirst().orElseThrow();
        Stage stage = jq.create(new StepConfig(1, "jq", "a00001", List.of(new StepConfig.Label(Optional.of("count"), "jq", Optional.empty())), false, Map.of("filter", "def f: if . == 0 then 0 else (. - 1 | f) + 1 end; f")),
                new StepResources(RT.clock(), RT.timer(), RT.ids(), RT.blobs(), RT.hasher(), 64, Path.of(".")));
        Envelope in = RT.ingress("f", Headers.empty(), Buffer.buffer(from)).advance();
        return stage.apply(in, e -> e).body().whole().toString();
    }
}
