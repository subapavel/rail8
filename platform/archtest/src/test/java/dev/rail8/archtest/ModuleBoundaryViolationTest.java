package dev.rail8.archtest;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import dev.rail8.cli.violation.CliNamesTheMockAndTheHttpAdapter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every rule must fail on the deliberate violations under {@code dev.rail8.*.violation} and
 * {@code dev.rail8.cycle*} (test-scoped fixtures of this module) and name the offending class.
 * A rule that passes on its own violation is no rule.
 */
class ModuleBoundaryViolationTest {

    static JavaClasses fixtures;

    @BeforeAll
    static void importFixtures() {
        fixtures = new ClassFileImporter()
                .withImportOption(new ImportOption.OnlyIncludeTests())
                .importPackages("dev.rail8");
    }

    private static void assertFails(ArchRule rule, String offender) {
        AssertionError e = assertThrows(AssertionError.class, () -> rule.check(fixtures), rule.getDescription());
        assertTrue(e.getMessage().contains(offender),
                () -> "violation report should name " + offender + " but was:\n" + e.getMessage());
    }

    @Test void aComponentMakingAPlatformPhraseIsCaught() { assertFails(Rules.ONLY_THE_PLATFORM_MAKES_ITS_OWN_PHRASES, "ComponentMakesAPlatformPhrase"); }
    @Test void apiDependingOnCoreIsCaught() { assertFails(Rules.API_DEPENDS_ON_NO_OTHER_MODULE, "ApiDependsOnCore"); }
    @Test void apiUsingVertxBeyondTheAllowlistIsCaught() { assertFails(Rules.API_SURFACE, "ApiUsesVertxBeyondTheAllowlist"); }

    @Test void anotherApiClassNamingTheContextIsCaught() { assertFails(Rules.API_SURFACE, "ApiNamesAContext"); }

    /** The rule of one class that names more of Vert.x: what it names passes, and one type more is caught. */
    @Test void aClassThatNamesMoreOfVertxNamesOnlyWhatItsRuleGivesIt() {
        String fixture = dev.rail8.api.violation.ApiNamesAContext.class.getName();
        assertDoesNotThrow(() -> Rules.namesOnly(fixture, Rules.ENTRY_VERTX).check(fixtures), "the context and the node's Vert.x");
        assertFails(Rules.namesOnly(fixture, Set.of("io.vertx.core.Vertx")), "ApiNamesAContext");
        assertThrows(AssertionError.class, () -> Rules.namesOnly("dev.rail8.api.violation.NoSuchClass", Set.of()).check(fixtures), "a rule of no class is no rule");
    }

    /** The signature rule: a context named in a method's body passes, one in a public signature is caught. */
    @Test void aVertxTypeBeyondTheAllowlistInAPublicSignatureIsCaughtAndInABodyIsNot() {
        assertDoesNotThrow(() -> Rules.signaturesNameOnlyTheAllowlist(dev.rail8.api.violation.ApiHidesAContext.class.getName()).check(fixtures));
        assertFails(Rules.signaturesNameOnlyTheAllowlist(dev.rail8.api.violation.ApiNamesAContext.class.getName()), "ApiNamesAContext.current()");
        assertFails(Rules.signaturesNameOnlyTheAllowlist(dev.rail8.api.violation.ApiNamesAContext.class.getName()), "ApiNamesAContext.later()");   // in a type argument
    }

    @Test void apiUsingEveryAllowlistedVertxTypeIsAllowed() {
        JavaClasses allowedOnly = new ClassFileImporter()
                .withImportOption(new ImportOption.OnlyIncludeTests())
                .importClasses(dev.rail8.api.violation.ApiUsesAllowedVertxTypes.class);
        assertDoesNotThrow(() -> Rules.API_SURFACE.check(allowedOnly));
    }

    // --- the plugin contract: the one api package that may name Vertx, named by no other api package and no core class
    @Test void thePluginContractUsingVertxBeyondItsSurfaceIsCaught() {
        assertFails(Rules.PLUGIN_SURFACE, "PluginUsesVertxBeyondItsSurface");
    }
    @Test void thePluginContractMayNameVertxAndTheApiSurfaceRuleLeavesItAlone() {
        JavaClasses contractOnly = new ClassFileImporter()
                .withImportOption(new ImportOption.OnlyIncludeTests())
                .importClasses(dev.rail8.api.plugin.violation.PluginNamesVertx.class, dev.rail8.api.plugin.violation.PluginNamesAnHttpRequest.class);
        assertDoesNotThrow(() -> Rules.PLUGIN_SURFACE.check(contractOnly), "Vertx, HttpServerRequest, an allowlisted type and the contract itself");
        for (ArchRule rule : java.util.List.of(Rules.API_SURFACE, Rules.NOTHING_ELSE_NAMES_THE_PLUGIN_CONTRACT)) {
            AssertionError others = assertThrows(AssertionError.class, () -> rule.check(fixtures), rule.getDescription());
            assertFalse(others.getMessage().contains("PluginNamesVertx"), () -> "the contract has a rule of its own:\n" + others.getMessage());
        }
    }
    @Test void apiNamingThePluginContractIsCaught() {
        assertFails(Rules.NOTHING_ELSE_NAMES_THE_PLUGIN_CONTRACT, "ApiNamesThePluginContract");
    }
    @Test void coreNamingThePluginContractIsCaught() {
        assertFails(Rules.NOTHING_ELSE_NAMES_THE_PLUGIN_CONTRACT, "CoreNamesThePluginContract");
    }
    @Test void coreUsingJdbcIsCaught() { assertFails(Rules.CORE_SURFACE, "CoreUsesJdbc"); }
    @Test void stepDependingOnCoreIsCaught() { assertFails(Rules.STEPS_DEPEND_ON_API_ONLY, "StepDependsOnCore"); }

    @Test void coreDependingOnRuntimeIsCaught() { assertFails(Rules.CORE_DEPENDS_ON_API_ONLY, "CoreDependsOnRuntime"); }
    @Test void coreUsingAPostgresClientIsCaught() { assertFails(Rules.CORE_SURFACE, "CoreUsesAPostgresClient"); }
    @Test void componentDependingOnCoreIsCaught() { assertFails(Rules.COMPONENTS_DEPEND_ON_API_ONLY, "ComponentDependsOnCore"); }
    @Test void stepTouchingAKafkaClientIsCaught() { assertFails(Rules.ONLY_RUNTIME_TOUCHES_STORE_CLIENTS, "StepUsesAKafkaClient"); }
    @Test void coreTouchingAPostgresClientIsCaughtByTheClientRuleToo() { assertFails(Rules.ONLY_RUNTIME_TOUCHES_STORE_CLIENTS, "CoreUsesAPostgresClient"); }
    @Test void runtimeTouchingAPostgresClientIsAllowed() {
        AssertionError e = assertThrows(AssertionError.class, () -> Rules.ONLY_RUNTIME_TOUCHES_STORE_CLIENTS.check(fixtures));
        assertFalse(e.getMessage().contains("RuntimeFixture"), () -> "runtime may use the client, but the report says:\n" + e.getMessage());
    }
    @Test void testkitDependingOnRuntimeIsCaught() { assertFails(Rules.TESTKIT_DEPENDS_ON_CORE_AND_API, "TestkitDependsOnRuntime"); }
    @Test void theSharedHttpPortDependingOnRuntimeIsCaught() { assertFails(Rules.INGRESS_DEPENDS_ON_API_ONLY, "IngressDependsOnRuntime"); }
    // --- cli is the outermost module (F-16, D-079): it may depend on everything, nothing depends on it
    @Test void nothingDependsOnCliCatchesARuntimeClassNamingTheCli() { assertFails(Rules.NOTHING_DEPENDS_ON_CLI, "RuntimeDependsOnTheCli"); }
    @Test void nothingDependsOnCliCatchesAClassOfAModuleNoOtherRuleNames() { assertFails(Rules.NOTHING_DEPENDS_ON_CLI, "SchemasDependsOnTheCli"); }
    @Test void nothingDependsOnCliLetsTheCliDependOnRuntimeAndOnItself() {
        JavaClasses cliOnly = new ClassFileImporter()
                .withImportOption(new ImportOption.OnlyIncludeTests())
                .importClasses(dev.rail8.cli.violation.CliDependsOnRuntime.class, dev.rail8.cli.violation.CliFixture.class,
                        dev.rail8.runtime.violation.RuntimeFixture.class);
        assertDoesNotThrow(() -> Rules.NOTHING_DEPENDS_ON_CLI.check(cliOnly), "cli -> runtime and cli -> cli are allowed");
    }
    @Test void cliTouchingAPostgresClientIsStillCaughtByTheClientRule() {
        assertFails(Rules.ONLY_RUNTIME_TOUCHES_STORE_CLIENTS, "CliUsesAPostgresClient");
    }
    @Test void aRuntimeClassOutsideTheNodeAndTheAdminServerNamingTheFeedIsCaught() {
        assertFails(Rules.ONLY_THE_NODE_AND_THE_ADMIN_SERVER_NAME_THE_FEED, "RuntimeCallsTheFeed");
    }
    @Test void aClassOutsideTheCopiesNamingTheirCacheIsCaught() {
        assertFails(Rules.ONLY_THE_COPIES_NAME_THEIR_CACHE, "RuntimeNamesTheCopiesCache");
    }
    @Test void theCopiesCacheNamingTheMessagePathOrTheDeploysCacheIsCaught() {
        ArchRule rule = Rules.namesNothingOfTheMessagePath(dev.rail8.runtime.violation.CopiesCacheNamesTheMessagePath.class.getName());
        assertFails(rule, "dev.rail8.api.Envelope");
        assertFails(rule, Rules.DEPLOY_CACHE);
    }
    @Test void aClassOutsideTheNodeAndTheAdminServerNamingTheCopiesIsCaught() {
        assertFails(Rules.ONLY_THE_NODE_AND_THE_ADMIN_SERVER_NAME_THE_COPIES, "RuntimeNamesTheCopies");
    }
    @Test void theCopiesNamingTheMessagePathOrTheDeploysCacheIsCaught() {
        ArchRule rule = Rules.theCopiesNameNothingOfTheMessagePath(java.util.regex.Pattern.quote(
                dev.rail8.runtime.violation.CopiesNameTheMessagePath.class.getName()));
        assertFails(rule, "dev.rail8.api.Envelope");
        assertFails(rule, "dev.rail8.runtime.store.PgMessageStore");
        assertFails(rule, Rules.DEPLOY_CACHE);
        AssertionError e = assertThrows(AssertionError.class, () -> rule.check(fixtures));
        assertFalse(e.getMessage().contains("CopiesNameTheMessagePath.allowed()"), "the copies may name their caller:\n" + e.getMessage());
    }
    @Test void coreUsingJGitIsCaught() { assertFails(Rules.ONLY_RUNTIME_TOUCHES_JGIT, "CoreUsesJGit"); }
    @Test void cliUsingJGitIsCaught() { assertFails(Rules.ONLY_RUNTIME_TOUCHES_JGIT, "CliUsesJGit"); }
    @Test void runtimeUsingJGitIsAllowed() {
        AssertionError e = assertThrows(AssertionError.class, () -> Rules.ONLY_RUNTIME_TOUCHES_JGIT.check(fixtures));
        assertFalse(e.getMessage().contains("RuntimeUsesJGit"), () -> "runtime may use JGit, but the report says:\n" + e.getMessage());
    }
    // --- rail8-sim (F-36, D-143): over api, core and testkit only; nothing depends on it
    @Test void simDependingOnRuntimeIsCaught() { assertFails(Rules.SIM_DEPENDS_ON_API_CORE_TESTKIT, "SimDependsOnRuntime"); }
    @Test void coreDependingOnSimIsCaught() { assertFails(Rules.NOTHING_DEPENDS_ON_SIM, "CoreDependsOnSim"); }
    @Test void simDependingOnApiCoreTestkitAndItselfIsAllowed() {
        JavaClasses simOnly = new ClassFileImporter()
                .withImportOption(new ImportOption.OnlyIncludeTests())
                .importClasses(dev.rail8.sim.violation.SimUsesApiCoreAndTestkit.class, dev.rail8.sim.violation.SimFixture.class,
                        dev.rail8.core.violation.CoreFixture.class);
        assertDoesNotThrow(() -> Rules.SIM_DEPENDS_ON_API_CORE_TESTKIT.check(simOnly), "sim -> api, core, testkit and sim are allowed");
        assertDoesNotThrow(() -> Rules.NOTHING_DEPENDS_ON_SIM.check(simOnly), "sim -> sim is allowed");
    }
    // --- the mapping engine: only the mapping step depends on it, and only on its embedding API and its studio
    @Test void aModuleOtherThanTheMappingStepDependingOnTheEngineIsCaught() {
        assertFails(Rules.ONLY_THE_MAPPING_STEP_DEPENDS_ON_THE_MAPPING_ENGINE, "RuntimeDependsOnTheMappingEngine");
    }
    @Test void theMappingStepReachingPastTheEmbeddingApiAndTheStudioIsCaught() {
        assertFails(Rules.THE_MAPPING_STEP_USES_ONLY_THE_EMBEDDING_API_AND_THE_STUDIO, "MappingStepUsesTheEngineFacade");
    }
    @Test void theMappingStepUsingTheEmbeddingApiAndTheStudioIsAllowed() {
        AssertionError others = assertThrows(AssertionError.class,
                () -> Rules.ONLY_THE_MAPPING_STEP_DEPENDS_ON_THE_MAPPING_ENGINE.check(fixtures));
        assertFalse(others.getMessage().contains("MappingStepUsesTheEmbeddingApi"), "the step may depend on the engine");
        assertFalse(others.getMessage().contains("MappingStepUsesTheStudio"), "the step may depend on the engine");
        JavaClasses stepOnly = new ClassFileImporter()
                .withImportOption(new ImportOption.OnlyIncludeTests())
                .importClasses(dev.rail8.steps.mapping.violation.MappingStepUsesTheEmbeddingApi.class,
                        dev.rail8.steps.mapping.violation.MappingStepUsesTheStudio.class);
        assertDoesNotThrow(() -> Rules.THE_MAPPING_STEP_USES_ONLY_THE_EMBEDDING_API_AND_THE_STUDIO.check(stepOnly),
                "through its embedding API and its studio");
    }
    @Test void packageCycleIsCaught() { assertFails(Rules.NO_CYCLES, "cyclea"); }

    @Test void runtimeDependingOnAComponentIsCaught() { assertFails(Rules.RUNTIME_NAMES_NO_COMPONENT_OR_STEP, "RuntimeDependsOnAComponent"); }
    @Test void runtimeDependingOnAStepIsCaught() { assertFails(Rules.RUNTIME_NAMES_NO_COMPONENT_OR_STEP, "RuntimeDependsOnAStep"); }
    @Test void theCliNamingAComponentOtherThanTheHttpAdapterIsCaught() { assertFails(Rules.CLI_NAMES_NO_COMPONENT_OR_STEP, "CliNamesAComponent"); }
    @Test void aCliClassMakingItsOwnHttpClientIsCaught() { assertFails(Rules.ONLY_THE_ADMIN_API_MAKES_AN_HTTP_CLIENT, "CliMakesAnHttpClient"); }
    @Test void theCliNamingAStepIsCaught() { assertFails(Rules.CLI_NAMES_NO_COMPONENT_OR_STEP, "CliNamesAStep"); }
    @Test void theCliMayNameTheMockAndTheHttpAdapter() {
        JavaClasses allowedOnly = new ClassFileImporter()
                .withImportOption(new ImportOption.OnlyIncludeTests())
                .importClasses(CliNamesTheMockAndTheHttpAdapter.class);
        assertDoesNotThrow(() -> Rules.CLI_NAMES_NO_COMPONENT_OR_STEP.check(allowedOnly), "the mock and the http adapter");
    }
    @Test void aRuntimeClassMakingAnActorIsCaught() { assertFails(Rules.ONLY_THE_DECISION_POINT_MAKES_AN_ACTOR, "RuntimeMakesAnActor"); }
    @Test void runtimeDependingOnTheMockIsCaught() { assertFails(Rules.RUNTIME_NEVER_NAMES_THE_MOCK, "RuntimeDependsOnTheMock"); }
    // --- F-35 (CORE-5a): io.vertx.core.net.Net* only in the peer link
    @Test void aRuntimeClassOpeningARawSocketIsCaught() { assertFails(Rules.ONLY_THE_PEER_LINK_OPENS_RAW_TCP, "RuntimeOpensARawSocket"); }
    @Test void aComponentOpeningARawSocketIsCaught() { assertFails(Rules.ONLY_THE_PEER_LINK_OPENS_RAW_TCP, "ComponentOpensARawSocket"); }
    @Test void thePeerLinkMayOpenRawSockets() {
        AssertionError e = assertThrows(AssertionError.class, () -> Rules.ONLY_THE_PEER_LINK_OPENS_RAW_TCP.check(fixtures));
        assertFalse(e.getMessage().contains("PeerLinkFixture"), () -> "the peer link may use Net*, but the report says:\n" + e.getMessage());
        JavaClasses peerOnly = new ClassFileImporter()
                .withImportOption(new ImportOption.OnlyIncludeTests())
                .importClasses(dev.rail8.runtime.journal.peer.PeerLinkFixture.class, dev.rail8.runtime.violation.RuntimeFixture.class);
        assertDoesNotThrow(() -> Rules.ONLY_THE_PEER_LINK_OPENS_RAW_TCP.check(peerOnly), "journal.peer -> NetServer, NetClient, NetSocket; beside a runtime class using none");
    }
}
