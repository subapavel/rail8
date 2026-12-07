package dev.rail8.cli.fixture;

import dev.rail8.api.Ack;
import dev.rail8.api.Call;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.Envelope;
import dev.rail8.api.Health;
import dev.rail8.api.Inbound;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.plugin.Plugin;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import io.vertx.core.Future;
import io.vertx.core.Vertx;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Plugins for the CLI's tests, written into a jar with every class of this file ({@link #classes()}) and loaded from it, so
 * the CLI runs its own copies.
 */
public final class CliPlugins {

    private CliPlugins() {}

    /** This class and every class nested in it: what each fixture jar holds. */
    public static Class<?>[] classes() {
        return Stream.concat(Stream.of(CliPlugins.class), Stream.of(CliPlugins.class.getDeclaredClasses())).toArray(Class<?>[]::new);
    }

    /**
     * The plugin {@code acme}: the component {@code acme}, whose endpoints need a {@code url}, and the step {@code drop}, which
     * ends its message's run where it stands, so nothing after it is sent.
     */
    public static final class Acme implements Plugin {
        @Override public String name() { return "acme"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new AcmeComponent()); }
        @Override public List<StepFactory> steps() { return List.of(new Drop()); }
    }

    /** The plugin {@code slow}: the step {@code slow}, which takes a second of wall time. */
    public static final class Slow implements Plugin {
        @Override public String name() { return "slow"; }
        @Override public String api() { return API; }
        @Override public List<StepFactory> steps() { return List.of(new SlowStep()); }
    }

    /**
     * The step {@code slow}: it sleeps a second of wall time on its message's thread, as a step that waits on something other
     * than the platform's clock does, then hands its envelope to the rest.
     */
    public record SlowStep() implements StepFactory {
        @Override public String type() { return "slow"; }
        @Override public String configSchema() { return "{\"type\": \"object\"}"; }
        @Override public Stage create(StepConfig step, StepResources resources) {
            return (e, rest) -> {
                try {
                    Thread.sleep(Duration.ofSeconds(1));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while slow", interrupted);
                }
                return rest.apply(e);
            };
        }
    }

    /** The system property {@link RunningEnd}'s {@code end()} sets to what it found its Vert.x doing. */
    public static final String RUNNING_END = "rail8.cli.fixture.running.end";

    /**
     * An adapter of type {@code running} that listens one way, with no connection. Its {@code end} runs a task on the Vert.x it
     * was begun over and sets {@link #RUNNING_END} to {@code ran} once that task ran, or to why it did not.
     */
    public static final class RunningEnd implements Receives {
        private volatile Vertx vertx;

        @Override public Description describe() {
            return Description.of("running", Adapter.API)
                    .forms(new Forms(Settings.NONE, Settings.NONE, Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
                    .receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY)).build();
        }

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

    /** A plugin whose step's type is the shipped {@code xslt}. */
    public static final class ShippedStepType implements Plugin {
        @Override public String name() { return "shipped-step"; }
        @Override public String api() { return API; }
        @Override public List<StepFactory> steps() { return List.of(new Drop("xslt")); }
    }

    /** A plugin whose component's scheme is the shipped {@code http}. */
    public static final class ShippedScheme implements Plugin {
        @Override public String name() { return "shipped-scheme"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new AcmeComponent("http")); }
    }

    /** The plugin {@code hooks}: the component {@code hook} under the HTTP prefix {@code /hook}. */
    public static final class Hooks implements Plugin {
        @Override public String name() { return "hooks"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Hook("/hook")); }
    }

    /** A plugin whose component declares the HTTP prefix {@code /rail8}, which the platform keeps for itself. */
    public static final class ReservedPrefix implements Plugin {
        @Override public String name() { return "reserved-prefix"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Hook("/rail8")); }
    }

    /** A plugin whose component declares the HTTP prefix {@code /http}, the shipped http component's. */
    public static final class ShippedPrefix implements Plugin {
        @Override public String name() { return "shipped-prefix"; }
        @Override public String api() { return API; }
        @Override public List<Component> components(ComponentContext context) { return List.of(new Hook("/http")); }
    }

    /** The component {@code hook}: in endpoints at an {@code address} under its HTTP prefix; it builds no consumer or producer. */
    public static final class Hook implements Component {
        private final String prefix;

        public Hook(String prefix) {
            this.prefix = prefix;
        }

        @Override public String scheme() { return "hook"; }

        @Override public Forms forms() { return new Forms(Settings.NONE, Settings.of(HttpIngress.ADDRESS), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)); }

        @Override public Optional<String> httpPrefix() { return Optional.of(prefix); }

        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) {
            throw new UnsupportedOperationException("hook builds no consumer");
        }

        @Override public Producer producer(Outbound out) { throw new UnsupportedOperationException("hook only takes requests"); }

        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

    /**
     * The component {@code acme}: out endpoints whose connection has a {@code url} and nothing else; its producer answers every
     * send with the envelope sent.
     */
    public static final class AcmeComponent implements Component {
        private final String scheme;

        public AcmeComponent() {
            this("acme");
        }

        public AcmeComponent(String scheme) {
            this.scheme = scheme;
        }

        @Override public String scheme() { return scheme; }

        @Override public Forms forms() {
            return new Forms(Settings.of(Field.text("url", "Address", "Where it sends.").out().required()), Settings.NONE,
                    Map.of(Direction.OUT, Forms.Reach.CONNECTION));
        }

        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) {
            throw new UnsupportedOperationException("acme only sends");
        }

        @Override public Producer producer(Outbound out) { return new Echo(); }

        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

    /** A producer that answers every send with the envelope sent. */
    public static final class Echo implements Producer {
        @Override public Future<Envelope> send(Envelope e, Call call) { return Future.succeededFuture(e); }
        @Override public Future<Void> close() { return Future.succeededFuture(); }
    }

    /** The step {@code drop}: its stage hands its envelope back without running the rest. */
    public record Drop(String type) implements StepFactory {
        public Drop() {
            this("drop");
        }

        @Override public String configSchema() { return "{\"type\": \"object\"}"; }
        @Override public Stage create(StepConfig step, StepResources resources) { return (e, rest) -> e; }
    }
}
