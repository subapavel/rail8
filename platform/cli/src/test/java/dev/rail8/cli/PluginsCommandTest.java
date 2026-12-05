package dev.rail8.cli;

import dev.rail8.cli.CliRuns.Ran;
import dev.rail8.cli.fixture.CliPlugins;
import dev.rail8.testkit.PluginJars;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.rail8.cli.CliRuns.FIXTURES;
import static dev.rail8.cli.CliRuns.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code rail8 validate} and {@code rail8 test} with plugins: those of {@code --plugins}, else of {@code RAIL8_PLUGINS}, none when
 * it is blank. The
 * package {@code plugin} sends to a partner of the plugin acme's scheme and runs a flow through its {@code drop} step: with the
 * plugin it validates and its cases pass (the platform's mock stands in for the plugin's scheme, the plugin's step runs), without
 * it both are problems. Plugins a node would refuse are one line on stderr and 2; a plugin's component a node would refuse, its
 * HTTP prefix included, is a problem of the dry build.
 */
class PluginsCommandTest {

    static final Path PACKAGE = FIXTURES.resolve("plugin");

    @TempDir Path plugins;

    /** {@code plugins/<entry>}: a jar of every fixture class whose service file names {@code provider}. */
    Path plugin(String entry, Class<?> provider) throws IOException {
        return PluginJars.write(plugins.resolve(entry), "1.0", List.of(provider.getName()), CliPlugins.classes());
    }

    @Test
    void withoutThePluginItsSchemeAndStepAreProblems(@TempDir Path copy) throws IOException {
        Ran ran = run("validate", PACKAGE.toString());
        assertEquals(1, ran.exit(), ran.toString());
        assertTrue(ran.problems().stream().anyMatch(p -> p.contains("no component on this node serves the scheme 'acme'")), ran.toString());
        Path pkg = CliRuns.copy(PACKAGE, copy.resolve("plugin"));
        Files.writeString(pkg.resolve("endpoints/partner.yaml"), """
                schemaVersion: 1
                kind: endpoint
                id: partner
                scheme: http
                direction: out
                config: { url: "http://127.0.0.1:18088/partner", maxBodyBytes: 1048576 }
                """);
        Ran overHttp = run("validate", pkg.toString());
        assertEquals(1, overHttp.exit(), overHttp.toString());
        assertEquals(List.of("problem: flow 'dropped' does not build: step 'drop' (step 1, drop): unknown step type 'drop'"), overHttp.problems());
    }

    @Test
    void withThePluginThePackageValidates() throws IOException {
        plugin("acme.jar", CliPlugins.Acme.class);
        Ran ran = run("validate", PACKAGE.toString(), "--plugins", plugins.toString());
        assertEquals(0, ran.exit(), ran.toString());
        assertEquals(List.of(), ran.problems());
        assertEquals("", ran.err());
    }

    @Test
    void withoutTheOptionThePluginsAreRail8Plugins() throws IOException {
        plugin("acme.jar", CliPlugins.Acme.class);
        Ran ran = run(Map.of("RAIL8_PLUGINS", plugins.toString()), "validate", PACKAGE.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    @Test
    void aBlankRail8PluginsLoadsNoPlugin() {
        Ran validated = run(Map.of("RAIL8_PLUGINS", " "), "validate", FIXTURES.resolve("tree").toString());
        assertEquals(0, validated.exit(), validated.toString());
        Ran tested = run(Map.of("RAIL8_PLUGINS", " "), "test", FIXTURES.resolve("calls").toString());
        assertEquals(0, tested.exit(), tested.toString());
        assertEquals("", tested.err());
    }

    @Test
    void thePluginsComponentChecksItsEndpointsOptions(@TempDir Path copy) throws IOException {
        plugin("acme.jar", CliPlugins.Acme.class);
        Path pkg = CliRuns.copy(PACKAGE, copy.resolve("plugin"));
        Path partner = pkg.resolve("endpoints/partner.yaml");
        Files.writeString(partner, Files.readString(partner).replace("url: acme://partner", "url: 42"));
        Ran ran = run("validate", pkg.toString(), "--plugins", plugins.toString());
        assertEquals(1, ran.exit(), ran.toString());
        assertTrue(ran.problems().stream().anyMatch(p -> p.contains("partner") && p.contains("url")), ran.toString());
    }

    @Test
    void theCasesRunThePluginsStepOnAMockForItsScheme() throws IOException {
        plugin("acme.jar", CliPlugins.Acme.class);
        Ran ran = run("test", PACKAGE.toString(), "--plugins", plugins.toString());
        assertEquals(0, ran.exit(), ran.toString());
        assertTrue(ran.outLines().stream().anyMatch(l -> l.startsWith("PASS dropped: ended before the partner")), ran.toString());
        assertTrue(ran.outLines().stream().anyMatch(l -> l.startsWith("PASS forward: sent to the partner")), ran.toString());
    }

    /** An adapter's end runs while the Vert.x it was begun over still runs, under {@code rail8 test} and {@code rail8 validate}. */
    @Test
    void anAdapterEndsBeforeItsVertxCloses() throws IOException {
        PluginJars.write(plugins.resolve("running.jar"), "1.0", List.of(CliPlugins.Acme.class.getName()), List.of(CliPlugins.RunningEnd.class.getName()),
                CliPlugins.classes());
        for (String command : List.of("test", "validate")) {
            System.clearProperty(CliPlugins.RUNNING_END);
            Ran ran = run(command, PACKAGE.toString(), "--plugins", plugins.toString());
            assertEquals(0, ran.exit(), ran.toString());
            assertEquals("ran", System.getProperty(CliPlugins.RUNNING_END), command);
        }
    }

    @Test
    void pluginsANodeWouldRefuseAndAMissingPluginsDirectoryAreOneLine() throws IOException {
        plugin("xslt.jar", CliPlugins.ShippedStepType.class);
        for (String command : List.of("validate", "test")) {
            Ran ran = run(command, PACKAGE.toString(), "--plugins", plugins.toString());
            assertEquals(2, ran.exit(), ran.toString());
            assertEquals(List.of("rail8: plugins refused: plugin shipped-step: the step type xslt is module xslt's already; a plugin adds and never replaces"),
                    ran.errLines());
            assertEquals("", ran.out());
        }
        for (String command : List.of("validate", "test")) {
            Ran missing = run(command, PACKAGE.toString(), "--plugins", plugins.resolve("missing").toString());
            assertEquals(2, missing.exit(), missing.toString());
            assertEquals(List.of("rail8: " + command + ": --plugins names no directory: " + plugins.resolve("missing")), missing.errLines(),
                    "the reason alone, without the usage");
        }
        Ran unloadable = run(Map.of("RAIL8_PLUGINS", plugins.resolve("missing").toString()), "validate", PACKAGE.toString());
        assertEquals(2, unloadable.exit(), unloadable.toString());
        assertEquals(List.of("rail8: plugins refused: RAIL8_PLUGINS names no directory: " + plugins.resolve("missing")), unloadable.errLines());
    }

    @Test
    void aPluginsComponentANodeWouldRefuseIsAProblem() throws IOException {
        plugin("acme.jar", CliPlugins.Acme.class);
        plugin("http.jar", CliPlugins.ShippedScheme.class);
        Ran ran = run("validate", PACKAGE.toString(), "--plugins", plugins.toString());
        assertEquals(1, ran.exit(), ran.toString());
        assertEquals(1, ran.problems().size(), ran.toString());
        String problem = ran.problems().getFirst();
        assertTrue(problem.startsWith("problem: adapter dev.rail8.components.http.HttpAdapter of ")
                && problem.endsWith(": the type http is plugin shipped-scheme's scheme already"), problem);
    }

    /** A plugin's component whose HTTP prefix a node's start would refuse, the platform's own or a shipped component's, is the one problem. */
    @Test
    void aPluginsComponentWithAPrefixANodeWouldRefuseIsAProblem() throws IOException {
        plugin("acme.jar", CliPlugins.Acme.class);
        Path reserved = plugin("hook.jar", CliPlugins.ReservedPrefix.class);
        Ran ran = run("validate", PACKAGE.toString(), "--plugins", plugins.toString());
        assertEquals(1, ran.exit(), ran.toString());
        assertEquals(List.of("problem: the component of the scheme hook (" + CliPlugins.Hook.class.getName()
                + ") declares the HTTP prefix /rail8, which is kept for the platform itself"), ran.problems());

        Files.delete(reserved);
        plugin("hook.jar", CliPlugins.ShippedPrefix.class);
        Ran clash = run("validate", PACKAGE.toString(), "--plugins", plugins.toString());
        assertEquals(1, clash.exit(), clash.toString());
        assertEquals(1, clash.problems().size(), clash.toString());
        String line = clash.problems().getFirst();
        assertTrue(line.contains("the component of the scheme hook (" + CliPlugins.Hook.class.getName() + ")")
                && line.contains("the component of the scheme http (") && line.endsWith("both declare the HTTP prefix /http; a prefix has one component"), line);
    }
}
