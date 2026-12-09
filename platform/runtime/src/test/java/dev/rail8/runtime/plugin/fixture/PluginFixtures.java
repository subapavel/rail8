package dev.rail8.runtime.plugin.fixture;

import java.util.Map;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.Outbound;
import dev.rail8.api.Inbound;
import dev.rail8.api.Ack;
import dev.rail8.api.Component;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Consumer;
import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.Producer;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Login;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.adapter.Dispatch;
import dev.rail8.api.adapter.Use;
import dev.rail8.api.NackException;
import dev.rail8.api.Timer;
import dev.rail8.api.plugin.AdminReply;
import dev.rail8.api.plugin.AdminRequest;
import dev.rail8.api.plugin.AdminService;
import dev.rail8.api.plugin.Command;
import dev.rail8.api.plugin.CommandContext;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.plugin.Plugin;
import dev.rail8.api.plugin.PluginSettings;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Settings;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.Vertx;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Plugins, and what they bring, for the loader's tests. A test writes the one it needs into a jar of its own, with every class
 * of this file ({@link #classes()}), so the loader defines copies of them in the plugin's class loader; the test's own copies
 * are never the plugin's.
 */
public final class PluginFixtures {

    private PluginFixtures() {}

    /** Forms that describe nothing, each direction reaching a connection. */
    static final Forms CONNECTED = new Forms(Settings.NONE, Settings.NONE, Map.of(Direction.IN, Forms.Reach.CONNECTION, Direction.OUT, Forms.Reach.CONNECTION));

    /** This class and every class nested in it: what each fixture jar holds. */
    public static Class<?>[] classes() {
        return Stream.concat(Stream.of(PluginFixtures.class), Stream.of(PluginFixtures.class.getDeclaredClasses())).toArray(Class<?>[]::new);
    }

    /** A component of {@code scheme} that is never started; built over a node's context, it keeps that context's Vert.x. */
    public static final class Named implements Component {
        private final String scheme;
        private final Vertx vertx;

        public Named(String scheme, ComponentContext context) {
            this.scheme = scheme;
            this.vertx = context.vertx();
        }

        /** The Vert.x of the context it was built over. */
        public Vertx vertx() {
            return vertx;
        }

        @Override public String scheme() { return scheme; }
        @Override public Forms forms() { return CONNECTED; }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { throw new UnsupportedOperationException("never started"); }
        @Override public Producer producer(Outbound out) { throw new UnsupportedOperationException("never started"); }
        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

    /** A step factory of {@code type} whose stage hands the envelope on. */
    public record Step(String type) implements StepFactory {
        @Override public String configSchema() { return "{\"type\":\"object\"}"; }
        @Override public Stage create(StepConfig step, StepResources resources) { return (e, rest) -> rest.apply(e); }
    }

    /** An expression language named {@code language} whose conditions are false and whose values are empty. */
    public record Language(String language) implements Expressions {
        @Override public Predicate<Envelope> predicate(String expression, StepResources resources) { return e -> false; }
        @Override public Function<Envelope, Optional<String>> value(String expression, StepResources resources) { return e -> Optional.empty(); }
    }

    /** A plugin named {@code acme}: the component {@code acme}, the step {@code sign} and the language {@code upper}. */
    public static final class Acme implements Plugin {
        @Override public String name() { return "acme"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Named("acme", context)); }
        @Override public List<StepFactory> steps() { return List.of(new Step("sign")); }
        @Override public List<Expressions> languages() { return List.of(new Language("upper")); }
    }

    /** A plugin named {@code beta} whose component's scheme is {@code acme}, as the plugin {@code acme}'s is. */
    public static final class BetaWithAcmesScheme implements Plugin {
        @Override public String name() { return "beta"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Named("acme", context)); }
    }

    /** A plugin named {@code acme} that brings nothing: a second plugin of {@link Acme}'s name. */
    public static final class AcmeAgain implements Plugin {
        @Override public String name() { return "acme"; }
        @Override public String api() { return API; }
    }

    /** A plugin that brings a step of the shipped type {@code xslt}. */
    public static final class ShippedStepType implements Plugin {
        @Override public String name() { return "shipped-step"; }
        @Override public String api() { return API; }
        @Override public List<StepFactory> steps() { return List.of(new Step("xslt")); }
    }

    /** A plugin that brings a step of the built-in type {@code route}. */
    public static final class BuiltInStepType implements Plugin {
        @Override public String name() { return "built-in-step"; }
        @Override public String api() { return API; }
        @Override public List<StepFactory> steps() { return List.of(new Step("route")); }
    }

    /** A plugin that brings a step type {@code when}, the type in the label of a router's way. */
    public static final class WayStepType implements Plugin {
        @Override public String name() { return "way-step"; }
        @Override public String api() { return API; }
        @Override public List<StepFactory> steps() { return List.of(new Step("when")); }
    }

    /** A plugin that brings a step type {@code otherwise}, the type in the label of a router's otherwise. */
    public static final class OtherwiseStepType implements Plugin {
        @Override public String name() { return "otherwise-step"; }
        @Override public String api() { return API; }
        @Override public List<StepFactory> steps() { return List.of(new Step("otherwise")); }
    }

    /** A plugin that brings a step type {@code end}, the platform's step that ends a message where it stands. */
    public static final class EndStepType implements Plugin {
        @Override public String name() { return "end-step"; }
        @Override public String api() { return API; }
        @Override public List<StepFactory> steps() { return List.of(new Step("end")); }
    }

    /** A plugin that brings the shipped language {@code xpath}. */
    public static final class ShippedLanguage implements Plugin {
        @Override public String name() { return "shipped-language"; }
        @Override public String api() { return API; }
        @Override public List<Expressions> languages() { return List.of(new Language("xpath")); }
    }

    /** A plugin that brings a component of the shipped scheme {@code http}. */
    public static final class ShippedScheme implements Plugin {
        @Override public String name() { return "shipped-scheme"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Named("http", context)); }
    }

    /** A plugin that brings a component of the scheme {@code rail8}, whose text keys are the platform's own. */
    public static final class PlatformScheme implements Plugin {
        @Override public String name() { return "platform-scheme"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Named("rail8", context)); }
    }

    /** A plugin that brings a component of the scheme {@code step}, whose text keys are kept for the steps. */
    public static final class StepScheme implements Plugin {
        @Override public String name() { return "step-scheme"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Named("step", context)); }
    }

    /** A plugin that brings a component of the scheme {@code rail8.x}, under the platform's own text keys. */
    public static final class PlatformDotScheme implements Plugin {
        @Override public String name() { return "platform-dot-scheme"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Named("rail8.x", context)); }
    }

    /** A plugin that brings a component of the scheme {@code step.x}, under the text keys kept for the steps. */
    public static final class StepDotScheme implements Plugin {
        @Override public String name() { return "step-dot-scheme"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Named("step.x", context)); }
    }

    /** A component of the scheme {@code loner} whose out direction reaches no connection, as only an internal adapter's may. */
    public static final class Unconnected implements Component {
        private final String scheme;

        public Unconnected(String scheme) { this.scheme = scheme; }

        @Override public String scheme() { return scheme; }
        @Override public Forms forms() {
            return new Forms(Settings.NONE, Settings.of(Field.text("address", "Address", "Where it sends.").out()), Map.of(Direction.OUT, Forms.Reach.NO_CONNECTION));
        }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { throw new UnsupportedOperationException("never started"); }
        @Override public Producer producer(Outbound out) { throw new UnsupportedOperationException("never started"); }
        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

    /** A plugin named {@code loner} whose one component, {@link Unconnected} of the scheme {@code loner}, sends without a connection. */
    public static final class SendsWithoutConnection implements Plugin {
        @Override public String name() { return "loner"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Unconnected("loner")); }
    }

    /** A plugin that brings a component of the platform's scheme {@code mock}. */
    public static final class MockScheme implements Plugin {
        @Override public String name() { return "mock-scheme"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Named("mock", context)); }
    }

    /** A plugin that brings one step factory more than a plugin may. */
    public static final class TooManySteps implements Plugin {
        @Override public String name() { return "too-many"; }
        @Override public String api() { return API; }
        @Override public List<StepFactory> steps() {
            return IntStream.rangeClosed(0, MAX_CONTRIBUTIONS).<StepFactory>mapToObj(i -> new Step("s" + i)).toList();
        }
    }

    /** A plugin whose {@code steps()} throws. */
    public static final class FailingSteps implements Plugin {
        @Override public String name() { return "failing"; }
        @Override public String api() { return API; }
        @Override public List<StepFactory> steps() { throw new IllegalStateException("no steps today"); }
    }

    /** A plugin whose {@code components()} reaches a class of the node that a plugin does not see. */
    public static final class ReachesIntoTheNode implements Plugin {
        @Override public String name() { return "reaches"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) {
            return List.of(new Named(dev.rail8.runtime.Main.class.getSimpleName(), context));
        }
    }

    /**
     * A plugin that checks the context class loader of each call the node makes into it (its constructor, {@code name()},
     * {@code api()}, {@code steps()}) and answers in its one step's type: {@code own-loader} when every call saw the plugin's own
     * class loader, else {@code other-loader}.
     */
    public static final class ChecksTheContextLoader implements Plugin {
        private final List<ClassLoader> seen = new ArrayList<>();

        public ChecksTheContextLoader() {
            seen.add(Thread.currentThread().getContextClassLoader());
        }

        @Override public String name() {
            seen.add(Thread.currentThread().getContextClassLoader());
            return "checks";
        }

        @Override public String api() {
            seen.add(Thread.currentThread().getContextClassLoader());
            return API;
        }

        @Override public List<StepFactory> steps() {
            seen.add(Thread.currentThread().getContextClassLoader());
            boolean own = seen.size() == 4 && seen.stream().allMatch(l -> l == ChecksTheContextLoader.class.getClassLoader());
            return List.of(new Step(own ? "own-loader" : "other-loader"));
        }
    }

    /** A component of the scheme {@code badly} whose connection form names a field {@code Max}, which no field may be named. */
    public static final class BadlyDescribed implements Component {
        @Override public String scheme() { return "badly"; }
        @Override public Forms forms() {
            return new Forms(Settings.of(Field.integer("Max", "Max", "The most.")), Settings.NONE, Map.of(Direction.IN, Forms.Reach.CONNECTION));
        }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { throw new UnsupportedOperationException("never started"); }
        @Override public Producer producer(Outbound out) { throw new UnsupportedOperationException("never started"); }
        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

    /** A plugin named {@code badly-described} whose one component is {@link BadlyDescribed}. */
    public static final class BadSettings implements Plugin {
        @Override public String name() { return "badly-described"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new BadlyDescribed()); }
    }

    /** A component of the scheme {@code unsaid} whose forms are null. */
    public static final class NullDescribed implements Component {
        @Override public String scheme() { return "unsaid"; }
        @Override public Forms forms() { return null; }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { throw new UnsupportedOperationException("never started"); }
        @Override public Producer producer(Outbound out) { throw new UnsupportedOperationException("never started"); }
        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

    /** A plugin named {@code null-settings} whose one component is {@link NullDescribed}. */
    public static final class NullSettings implements Plugin {
        @Override public String name() { return "null-settings"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new NullDescribed()); }
    }

    /** A component of the scheme {@code unentered} that reads Basic credentials and builds its consumers over a handler only. */
    public static final class ReadsWithoutEntry implements Component {
        @Override public String scheme() { return "unentered"; }
        @Override public Forms forms() { return new Forms(Settings.NONE, Settings.NONE, Map.of(Direction.IN, Forms.Reach.CONNECTION)); }
        @Override public java.util.Set<dev.rail8.api.CredentialKind> reads() { return java.util.Set.of(dev.rail8.api.CredentialKind.BASIC); }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { throw new UnsupportedOperationException("never started"); }
        @Override public Producer producer(Outbound out) { throw new UnsupportedOperationException("never started"); }
        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

    /** {@link ReadsWithoutEntry} with a consumer over an entry: through it, what it reads reaches the node. */
    public static final class ReadsThroughEntry implements Component {
        private final ReadsWithoutEntry same = new ReadsWithoutEntry();
        @Override public String scheme() { return "entered"; }
        @Override public Forms forms() { return same.forms(); }
        @Override public java.util.Set<dev.rail8.api.CredentialKind> reads() { return same.reads(); }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { throw new UnsupportedOperationException("never started"); }
        @Override public Consumer consumer(Inbound in, dev.rail8.api.Entry entry) { throw new UnsupportedOperationException("never started"); }
        @Override public Producer producer(Outbound out) { throw new UnsupportedOperationException("never started"); }
        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

    /** A plugin named {@code unentered} whose components are {@link ReadsThroughEntry} and {@link ReadsWithoutEntry}. */
    public static final class Unentered implements Plugin {
        @Override public String name() { return "unentered"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new ReadsThroughEntry(), new ReadsWithoutEntry()); }
    }

    /** A plugin named {@code entered} whose one component is {@link ReadsThroughEntry}. */
    public static final class Entered implements Plugin {
        @Override public String name() { return "entered"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new ReadsThroughEntry()); }
    }

    /** A plugin whose name is null. */
    public static final class NullName implements Plugin {
        @Override public String name() { return null; }
        @Override public String api() { return API; }
    }

    /** A plugin whose one component's scheme is null. */
    public static final class NullKeys implements Plugin {
        @Override public String name() { return "null-keys"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Named(null, context)); }
    }

    /** A plugin whose one language's name is null. */
    public static final class NullLanguage implements Plugin {
        @Override public String name() { return "null-language"; }
        @Override public String api() { return API; }
        @Override public List<Expressions> languages() { return List.of(new Language(null)); }
    }

    /** A plugin that brings the step {@code sign}, as {@link Acme} does. */
    public static final class SignsToo implements Plugin {
        @Override public String name() { return "signs-too"; }
        @Override public String api() { return API; }
        @Override public List<StepFactory> steps() { return List.of(new Step("sign")); }
    }

    /** A plugin that brings the language {@code upper}, as {@link Acme} does. */
    public static final class UpperToo implements Plugin {
        @Override public String name() { return "upper-too"; }
        @Override public String api() { return API; }
        @Override public List<Expressions> languages() { return List.of(new Language("upper")); }
    }

    /** A plugin named as the platform itself is. */
    public static final class NamedRail8 implements Plugin {
        @Override public String name() { return "rail8"; }
        @Override public String api() { return API; }
    }

    /** A plugin whose name has an upper-case letter. */
    public static final class BadName implements Plugin {
        @Override public String name() { return "Acme"; }
        @Override public String api() { return API; }
    }

    /** A plugin built against the next api minor. */
    public static final class NextMinor implements Plugin {
        @Override public String name() { return "next-minor"; }
        @Override public String api() { return "0.6"; }
    }

    /** A plugin built against api 0.3, the contract before connections. */
    /** A plugin named {@code on-api-04}, built against api 0.4, which a node loads while its components move onto adapters. */
    public static final class OnApi04 implements Plugin {
        @Override public String name() { return "on-api-04"; }
        @Override public String api() { return "0.4"; }
    }

    public static final class OnApi03 implements Plugin {
        @Override public String name() { return "on-api-03"; }
        @Override public String api() { return "0.3"; }
    }

    /** A plugin named {@code settled} whose one step's type is {@code depth-<n>}, {@code n} its setting {@code DEPTH}: 1 to 9, 5 unset. */
    public static final class Settled implements Plugin {
        @Override public String name() { return "settled"; }
        @Override public String api() { return API; }
        @Override public List<StepFactory> steps(PluginSettings settings) { return List.of(new Step("depth-" + settings.whole("DEPTH", 5, 1, 9))); }
    }

    /** A plugin whose api is no version. */
    public static final class NoVersion implements Plugin {
        @Override public String name() { return "no-version"; }
        @Override public String api() { return "latest"; }
    }

    /** An admin service of {@code method} and {@code path} that answers 200 {@code {}}. */
    public record Service(String method, String path) implements AdminService {
        @Override public AdminReply handle(AdminRequest request) { return new AdminReply(200, "{}"); }
    }

    /**
     * A plugin named {@code serves} whose admin services are {@code GET status} and {@code POST status}, and {@code POST extra}
     * too when its setting {@code EXTRA} is 1 (0 or 1, 0 unset).
     */
    public static final class Serves implements Plugin {
        @Override public String name() { return "serves"; }
        @Override public String api() { return API; }
        @Override public List<AdminService> services(PluginSettings settings) {
            List<AdminService> services = new ArrayList<>(List.of(new Service("GET", "status"), new Service("POST", "status")));
            if (settings.whole("EXTRA", 0, 0, 1) == 1) services.add(new Service("POST", "extra"));
            return services;
        }
    }

    /** A plugin named {@code twice} with two admin services {@code POST a/b}. */
    public static final class ServesTwice implements Plugin {
        @Override public String name() { return "twice"; }
        @Override public String api() { return API; }
        @Override public List<AdminService> services(PluginSettings settings) { return List.of(new Service("POST", "a/b"), new Service("POST", "a/b")); }
    }

    /** A plugin named {@code puts} whose one admin service is {@code PUT status}. */
    public static final class ServesAPut implements Plugin {
        @Override public String name() { return "puts"; }
        @Override public String api() { return API; }
        @Override public List<AdminService> services(PluginSettings settings) { return List.of(new Service("PUT", "status")); }
    }

    /** A plugin named {@code nulls} whose one admin service has no path. */
    public static final class ServesNoPath implements Plugin {
        @Override public String name() { return "nulls"; }
        @Override public String api() { return API; }
        @Override public List<AdminService> services(PluginSettings settings) { return List.of(new Service("GET", null)); }
    }

    /** A plugin named {@code many} with one admin service more than a plugin may bring. */
    public static final class ServesTooMany implements Plugin {
        @Override public String name() { return "many"; }
        @Override public String api() { return API; }
        @Override public List<AdminService> services(PluginSettings settings) {
            return IntStream.rangeClosed(0, MAX_CONTRIBUTIONS).<AdminService>mapToObj(i -> new Service("GET", "s" + i)).toList();
        }
    }

    /** A plugin named {@code failing-services} whose {@code services()} throws. */
    public static final class FailingServices implements Plugin {
        @Override public String name() { return "failing-services"; }
        @Override public String api() { return API; }
        @Override public List<AdminService> services(PluginSettings settings) { throw new IllegalStateException("no services today"); }
    }

    /**
     * A command whose usage is {@code usage}: it writes its arguments, the clock's instant and whether the thread's context class
     * loader is the one that defined it, and returns 0.
     */
    public record Says(String usage) implements Command {
        @Override public int run(CommandContext context) {
            context.out().println(String.join(" ", context.args()) + " at " + context.clock().instant() + ", own loader "
                    + (Thread.currentThread().getContextClassLoader() == Says.class.getClassLoader()));
            return 0;
        }
    }

    /** A plugin named {@code sample} whose command says its arguments. */
    public static final class Commands implements Plugin {
        @Override public String name() { return "sample"; }
        @Override public String api() { return API; }
        @Override public Optional<Command> command() { return Optional.of(new Says("<words>\nsay the words")); }
    }

    /** A plugin named {@code deploy}, as a command of the command line's own is, with a command. */
    public static final class CommandsAsDeploy implements Plugin {
        @Override public String name() { return "deploy"; }
        @Override public String api() { return API; }
        @Override public Optional<Command> command() { return Optional.of(new Says("")); }
    }

    /** A plugin named {@code deploy}, as a command of the command line's own is, without a command. */
    public static final class NamedDeploy implements Plugin {
        @Override public String name() { return "deploy"; }
        @Override public String api() { return API; }
    }

    /** A plugin named {@code null-command} whose {@code command()} is null. */
    public static final class NullCommand implements Plugin {
        @Override public String name() { return "null-command"; }
        @Override public String api() { return API; }
        @Override public Optional<Command> command() { return null; }
    }

    /** A plugin named {@code failing-command} whose {@code command()} throws. */
    public static final class FailingCommand implements Plugin {
        @Override public String name() { return "failing-command"; }
        @Override public String api() { return API; }
        @Override public Optional<Command> command() { throw new IllegalStateException("no command today"); }
    }

    /** A plugin named {@code null-usage} whose command's usage is null. */
    public static final class NullUsage implements Plugin {
        @Override public String name() { return "null-usage"; }
        @Override public String api() { return API; }
        @Override public Optional<Command> command() { return Optional.of(new Says(null)); }
    }

    /** A plugin named {@code lookup-usage} whose command's usage fails a {@link java.util.ServiceLoader} lookup. */
    public static final class LookupUsage implements Plugin {
        @Override public String name() { return "lookup-usage"; }
        @Override public String api() { return API; }
        @Override public Optional<Command> command() { return Optional.of(new LookupUsageCommand()); }
    }

    /** {@link LookupUsage}'s command: its usage throws a {@link java.util.ServiceConfigurationError}. */
    public static final class LookupUsageCommand implements Command {
        @Override public String usage() { throw new java.util.ServiceConfigurationError("no provider of the usage"); }
        @Override public int run(CommandContext context) { return 0; }
    }

    /** A plugin named {@code tabbed} whose command's usage holds a tab. */
    public static final class TabbedUsage implements Plugin {
        @Override public String name() { return "tabbed"; }
        @Override public String api() { return API; }
        @Override public Optional<Command> command() { return Optional.of(new Says("<a>\tb")); }
    }

    /** The forms of the fixture adapters: a flow form with one field serving in, no connection. */
    static final Forms HOOK_FORMS = new Forms(Settings.NONE, Settings.of(Field.text("topic", "Topic", "What it hears.").in()),
            Map.of(Direction.IN, Forms.Reach.NO_CONNECTION));

    /** The system property each fixture adapter's {@code end()} appends its type to, so a test reads it across class loaders. */
    public static final String ENDED = "rail8.fixture.ended";
    /** The system property {@link Hook}'s {@code begin()} appends its instance's identity to. */
    public static final String HOOK_BEGUN = "rail8.fixture.hook.begun";
    /** The system property {@link Hook}'s {@code end()} appends its instance's identity to. */
    public static final String HOOK_ENDED = "rail8.fixture.hook.ended";

    /** A receiving adapter of type {@code type} that listens one way: its part starts and stops at once. */
    static Description hook(String type) {
        return Description.of(type, Adapter.API).forms(HOOK_FORMS).receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY)).build();
    }

    /**
     * An adapter of type {@code hook}. Its {@code begin} fails unless the thread's context class loader is its own, and appends
     * the instance's identity to {@link #HOOK_BEGUN}; its {@code end} appends {@code hook} to {@link #ENDED} and the instance's
     * identity to {@link #HOOK_ENDED}.
     */
    public static final class Hook implements Receives {
        @Override public Description describe() { return hook("hook"); }

        @Override public void begin(AdapterScope scope) {
            if (Thread.currentThread().getContextClassLoader() != Hook.class.getClassLoader()) {
                throw new IllegalStateException("begin() ran with another context class loader");
            }
            System.setProperty(HOOK_BEGUN, System.getProperty(HOOK_BEGUN, "") + System.identityHashCode(this) + ";");
        }

        @Override public Future<Void> end() {
            System.setProperty(ENDED, System.getProperty(ENDED, "") + "hook;");
            System.setProperty(HOOK_ENDED, System.getProperty(HOOK_ENDED, "") + System.identityHashCode(this) + ";");
            return Future.succeededFuture();
        }

        @Override public Receive receive(InputScope input) { return (Receive.Listener) Future::succeededFuture; }
    }

    /** The system property under which {@link HeldEnd}'s {@code end()} puts the promise its answer waits on. */
    public static final String HELD_END = "rail8.fixture.held.end";
    /** The system property {@link HeldEnd}'s {@code end()} appends {@code held} to. */
    public static final String HELD_ENDED = "rail8.fixture.held.ended";

    /**
     * An adapter of type {@code held} whose {@code end} appends {@code held} to {@link #HELD_ENDED} and answers once the promise
     * it puts under {@link #HELD_END} completes.
     */
    public static final class HeldEnd implements Receives {
        @Override public Description describe() { return hook("held"); }

        @Override public Future<Void> end() {
            System.setProperty(HELD_ENDED, System.getProperty(HELD_ENDED, "") + "held;");
            Promise<Void> ends = Promise.promise();
            System.getProperties().put(HELD_END, ends);
            return ends.future();
        }

        @Override public Receive receive(InputScope input) { return (Receive.Listener) Future::succeededFuture; }
    }

    /** The system property {@link RunningEnd}'s {@code end()} sets to what it found its Vert.x doing. */
    public static final String RUNNING_END = "rail8.fixture.running.end";

    /**
     * An adapter of type {@code running} whose {@code end} runs a task on the Vert.x it was begun over and sets
     * {@link #RUNNING_END} to {@code ran} once that task ran, or to why it did not.
     */
    public static final class RunningEnd implements Receives {
        private volatile Vertx vertx;

        @Override public Description describe() { return hook("running"); }

        @Override public void begin(AdapterScope scope) { vertx = scope.vertx(); }

        @Override public Future<Void> end() {
            try {
                return vertx.executeBlocking(() -> "ran")
                        .onComplete(ran -> System.setProperty(RUNNING_END, ran.succeeded() ? ran.result() : "failed: " + ran.cause()))
                        .mapEmpty();
            } catch (RuntimeException refused) {
                System.setProperty(RUNNING_END, "refused: " + refused);
                return Future.failedFuture(refused);
            }
        }

        @Override public Receive receive(InputScope input) { return (Receive.Listener) Future::succeededFuture; }
    }

    /** A second adapter of type {@code hook}. */
    public static final class HookAgain implements Receives {
        @Override public Description describe() { return hook("hook"); }
        @Override public Receive receive(InputScope input) { return (Receive.Listener) Future::succeededFuture; }
    }

    /** An adapter of type {@code acme}, the scheme of {@link Acme}'s component. */
    public static final class AcmeAdapter implements Receives {
        @Override public Description describe() { return hook("acme"); }
        @Override public Receive receive(InputScope input) { return (Receive.Listener) Future::succeededFuture; }
    }

    /** An adapter of type {@code tap} whose {@code begin} throws. */
    public static final class FailingBegin implements Receives {
        @Override public Description describe() { return hook("tap"); }
        @Override public void begin(AdapterScope scope) { throw new IllegalStateException("no begin today"); }
        @Override public Receive receive(InputScope input) { return (Receive.Listener) Future::succeededFuture; }
    }

    /** An adapter of type {@code late} built against api 0.6. */
    public static final class NextApiAdapter implements Receives {
        @Override public Description describe() {
            return Description.of("late", "0.6").forms(HOOK_FORMS).receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY)).build();
        }
        @Override public Receive receive(InputScope input) { return (Receive.Listener) Future::succeededFuture; }
    }

    /** An adapter of type {@code mute} that declares a receive side and does not implement {@link Receives}. */
    public static final class DeclaresWhatItLacks implements Adapter {
        @Override public Description describe() { return hook("mute"); }
    }

    /**
     * A receive-only adapter of type {@code inlet}: each input listens on its own HTTP server at the flow's {@code host} and
     * {@code port}, and each request is one message. Its caller presents nothing, its body streams in as it comes, and its
     * {@code x-order} header becomes the message's; it is answered 202 once the flow accepted the message, 503 while the
     * input takes none, 413 for a body over the flow's limit and 500 otherwise.
     */
    public static final class Inlet implements Receives {

        static final Field<String> HOST = Field.text("host", "Host", "The address it listens on.").required().in();
        static final Field<Long> PORT = Field.integer("port", "Port", "The port it listens on.").required().in();

        @Override public Description describe() {
            return Description.of("inlet", Adapter.API)
                    .forms(new Forms(Settings.NONE, Settings.of(HOST, PORT), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
                    .receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY).listensOn(HOST, PORT)).build();
        }

        @Override public Receive receive(InputScope input) {
            HttpServer server = input.adapter().vertx().createHttpServer().requestHandler(req -> {
                req.pause();
                String order = req.getHeader("x-order");
                Headers headers = order == null ? Headers.empty() : Headers.empty().with("x-order", order);
                input.arrive(new Presented.Nothing(Presented.Via.of(String.valueOf(req.remoteAddress()), false)))
                        .compose(arrival -> arrival.deliver(headers, Props.empty(), req))
                        .onComplete(done -> req.response().setStatusCode(status(done)).end());
            });
            return new InletServer(server, input.get(HOST), Math.toIntExact(input.get(PORT)));
        }

        /** The caller's status: 202 only for a message the flow took; a nack says whether to try again. */
        private static int status(AsyncResult<Ack> done) {
            if (done.succeeded()) return done.result() instanceof Ack.Nack nack ? (nack.retryable() ? 503 : 422) : 202;
            if (done.cause() instanceof Refused) return 503;
            if (done.cause() instanceof BodyNotTaken notTaken && notTaken.getCause() instanceof BodyTooLargeException) return 413;
            return 500;
        }
    }

    /**
     * The receive part of an {@link Inlet} input: its server, listening from the start until the stop. The stop takes no new
     * connection and lets each request in flight write its answer, for up to {@link #GRACE}.
     */
    public record InletServer(HttpServer server, String host, int port) implements Receive.Listener {
        static final Duration GRACE = Duration.ofSeconds(30);

        @Override public Future<Void> start() {
            return server.listen(port, host).mapEmpty();
        }

        @Override public Future<Void> stop() {
            return server.shutdown(GRACE);
        }
    }

    /** An adapter of type {@code outlet} that posts each message, one way, to the URL of its connection. */
    public static final class Outlet implements Sends {
        static final Field<String> URL = Field.text("url", "URL", "Where it sends.").required().out().server();

        @Override public Description describe() {
            return Description.of("outlet", Adapter.API)
                    .forms(new Forms(Settings.of(URL), Settings.NONE, Map.of(Direction.OUT, Forms.Reach.CONNECTION)))
                    .send(SendSide.of(Exchange.ONE_WAY).target(URL).logins(Login.NONE)).build();
        }

        @Override public Send send(ConnectionScope connection) {
            return new OutletSend(connection, URI.create(connection.get(URL)));
        }
    }

    /**
     * The send part of an {@link Outlet} connection: posts the body with its headers; a 2xx sends the message, any other status
     * fails it, retryably for a 5xx. A send still open at its deadline is cut, re-read on the adapter's timer, and fails
     * retryably; a request obtained after the cut is reset unsent. A failure to reach the partner reports the connection broken.
     */
    public static final class OutletSend implements Send {
        private final ConnectionScope connection;
        private final URI url;
        private final HttpClient client;

        OutletSend(ConnectionScope connection, URI url) {
            this.connection = connection;
            this.url = url;
            this.client = connection.adapter().vertx().createHttpClient();
        }

        @Override public Future<Envelope> send(Envelope out, Use use, Dispatch message) {
            Promise<Envelope> outcome = Promise.promise();
            cutAtDeadline(outcome, message);
            RequestOptions options = new RequestOptions().setMethod(HttpMethod.POST).setAbsoluteURI(url.toString());
            out.headers().asMap().forEach(options::putHeader);
            client.request(options).onComplete(obtained -> {
                if (obtained.failed()) {
                    connection.broken(obtained.cause());
                    outcome.tryFail(new NackException("message " + out.id() + " not sent: " + obtained.cause().getMessage(), true));
                } else if (outcome.future().isComplete()) {
                    obtained.result().reset();   // obtained after the cut: never sent
                } else {
                    HttpClientRequest request = obtained.result();
                    outcome.future().onFailure(cut -> request.reset());
                    request.send(out.body().open()).onComplete(answered -> {
                        if (answered.failed()) {
                            outcome.tryFail(new NackException("message " + out.id() + " not sent: " + answered.cause().getMessage(), true));
                        } else if (answered.result().statusCode() / 100 == 2) {
                            if (!outcome.future().isComplete()) outcome.tryComplete(message.sent(out.headers(), out.props(), out.keys()));
                        } else {
                            int status = answered.result().statusCode();
                            outcome.tryFail(new NackException("message " + out.id() + " refused with " + status, status >= 500));
                        }
                    });
                }
            });
            return outcome.future();
        }

        /** Fails the send retryably once its deadline has no time left, re-reading the deadline whenever the time left ran out. */
        private void cutAtDeadline(Promise<Envelope> outcome, Dispatch message) {
            if (outcome.future().isComplete()) return;
            Duration left = message.deadline().remaining();
            if (!left.isPositive()) {
                outcome.tryFail(new NackException("message " + message.messageId() + " cut at its deadline", true));
                return;
            }
            Timer.Cancellable cut = connection.adapter().timer().schedule(left, () -> cutAtDeadline(outcome, message));
            outcome.future().onComplete(done -> cut.cancel());
        }

        @Override public Future<Void> close() {
            return client.close();
        }
    }

    /** An adapter of type {@code tick} whose receive side runs in rounds. */
    public static final class Ticker implements Receives {
        @Override public Description describe() {
            return Description.of("tick", Adapter.API).forms(HOOK_FORMS).receive(ReceiveSide.of(Mode.ROUNDS, Exchange.ONE_WAY)).build();
        }
        @Override public Receive receive(InputScope input) { return (Receive.Rounds) () -> {}; }
    }

    /** An adapter of type {@code bare} on the node's HTTP port whose flow form has no address. */
    public static final class Bare implements Receives {
        @Override public Description describe() {
            return Description.of("bare", Adapter.API).forms(HOOK_FORMS)
                    .receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY).onNodePort().presents(HttpIngress.READS.toArray(CredentialKind[]::new))).build();
        }
        @Override public Receive receive(InputScope input) { return (Receive.Listener) Future::succeededFuture; }
    }

    /** An adapter of type {@code picky} on the node's HTTP port whose callers present only a password. */
    public static final class Picky implements Receives {
        @Override public Description describe() {
            return Description.of("picky", Adapter.API)
                    .forms(new Forms(Settings.NONE, Settings.of(HttpIngress.ADDRESS), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
                    .receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY).onNodePort().presents(CredentialKind.BASIC)).build();
        }
        @Override public Receive receive(InputScope input) { return (Receive.Listener) Future::succeededFuture; }
    }
}
