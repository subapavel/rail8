package dev.rail8.runtime.plugin;

import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.plugin.HttpIngress;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The adapters a node finds ({@link Adapter}, by {@link ServiceLoader}) and the checks they pass when they load: the
 * description answers, matches the class and was built against this node's api; a receive side this node runs; a receive
 * side on the node's HTTP port has the address field and presents what the port reads. A describe that throws, or fails to
 * link as one built on a newer contract does, refuses the start naming the adapter.
 */
final class Adapters {

    /** The most adapters one jar, or one entry of the plugin directory, may name. */
    static final int MAX_PER_JAR = 256;
    /** The most types one WARNING of a shared title names. */
    static final int MAX_NAMED = 16;

    private static final System.Logger LOG = System.getLogger(Adapters.class.getName());

    private Adapters() {}

    /**
     * One adapter found, its description checked.
     *
     * @param where   where it was found, as a refusal names it: {@code adapter <its class> of <the module's jar or the plugin's entry>}
     * @param loader  the class loader of its class, the context class loader of its describe, begin and end
     * @param from    the jar or the entry it came from; empty for a class without a location
     * @param version the {@code Implementation-Version} of its jar; empty when none
     * @param provider makes a fresh instance of its class
     */
    record Found(String where, Adapter adapter, Description description, ClassLoader loader, Optional<String> from, Optional<String> version,
                 Supplier<Adapter> provider) {
        String type() {
            return description.type();
        }

        /** The same adapter found, with a fresh instance of its class; refused, naming it, when its constructor throws. */
        Found again() {
            return new Found(where, call(where, loader, "its constructor", provider), description, loader, from, version, provider);
        }
    }

    /**
     * The adapters {@code loader}'s service files name whose class {@code own} takes, in the order found, each checked;
     * refused with an {@link IllegalArgumentException} naming it.
     */
    static List<Found> find(ClassLoader loader, Predicate<Class<?>> own, String in, java.util.function.Function<Class<?>, Optional<String>> from) {
        List<ServiceLoader.Provider<Adapter>> providers;
        try {
            providers = ServiceLoader.load(Adapter.class, loader).stream().filter(p -> own.test(p.type())).toList();
        } catch (ServiceConfigurationError | LinkageError broken) {
            throw new IllegalArgumentException(in + " names an adapter that cannot be found: " + broken, broken);
        }
        Map<Optional<String>, Integer> perJar = new HashMap<>();
        List<Found> found = new ArrayList<>();
        for (ServiceLoader.Provider<Adapter> provider : providers) {
            Class<? extends Adapter> type = provider.type();
            Optional<String> jar = from.apply(type);
            if (perJar.merge(jar, 1, Integer::sum) > MAX_PER_JAR) {
                throw new IllegalArgumentException(jar.orElse(in) + " names more than " + MAX_PER_JAR + " adapters");
            }
            String where = "adapter " + type.getName() + " of " + jar.orElse(in);
            ClassLoader classLoader = type.getClassLoader();
            Adapter adapter = call(where, classLoader, "its constructor", provider::get);
            Description d = call(where, classLoader, "describe()", adapter::describe);
            if (d == null) throw new IllegalArgumentException(where + ": describe() answered null");
            check(where, adapter, d);
            found.add(new Found(where, adapter, d, classLoader, jar, Optional.ofNullable(type.getPackage()).map(Package::getImplementationVersion),
                    provider::get));
        }
        return found;
    }

    /** Refuses, naming the adapter found {@code where}, a description this node does not load. */
    static void check(String where, Adapter adapter, Description d) {
        String at = where + " (type " + d.type() + "): ";
        if (!Adapter.API.equals(d.api())) {
            throw new IllegalArgumentException(at + "built against api " + d.api() + ", which a node of api " + Adapter.API
                    + " does not load; build it again on the contract of api " + Adapter.API);
        }
        if (d.receive().isPresent() != adapter instanceof Receives) {
            throw new IllegalArgumentException(at + (adapter instanceof Receives ? "implements Receives but declares no receive side"
                    : "declares a receive side but does not implement Receives"));
        }
        if (d.send().isPresent() != adapter instanceof Sends) {
            throw new IllegalArgumentException(at + (adapter instanceof Sends ? "implements Sends but declares no send side"
                    : "declares a send side but does not implement Sends"));
        }
        Optional<ReceiveSide> in = d.receive();
        if (in.isPresent() && in.get().isOnNodePort()) {
            if (!d.forms().flow().has(HttpIngress.ADDRESS.name())) {
                throw new IllegalArgumentException(at + "receives on the node's HTTP port, but its flow form has no HttpIngress.ADDRESS");
            }
            if (!in.get().presentedKinds().equals(HttpIngress.READS)) {
                throw new IllegalArgumentException(at + "receives on the node's HTTP port, which reads " + HttpIngress.READS.stream().sorted().toList()
                        + ", but presents " + in.get().presentedKinds().stream().sorted().toList());
            }
        }
    }

    /** Refuses two adapters of one type, naming both. */
    static void unique(List<Found> found) {
        Map<String, String> owners = new HashMap<>();
        for (Found f : found) {
            String other = owners.putIfAbsent(f.type(), f.where());
            if (other != null) throw new IllegalArgumentException(f.where() + ": the type " + f.type() + " is " + other + "'s already");
        }
    }

    /**
     * Logs, once for this load, what screens cannot show well: one WARNING for each adapter of {@code found} without a title,
     * naming its type and where it came from, and one for each title two or more of them share, naming at most
     * {@value #MAX_NAMED} of their types and how many more there are. Neither refuses the start.
     */
    static void warn(List<Found> found) {
        Map<String, List<String>> byTitle = new LinkedHashMap<>();
        for (Found f : found) {
            if (f.description().title().isEmpty()) {
                LOG.log(System.Logger.Level.WARNING, f.where() + " (type " + f.type() + ") declares no title, so screens cannot name it");
            } else {
                byTitle.computeIfAbsent(f.description().title().get(), title -> new ArrayList<>()).add(f.type());
            }
        }
        byTitle.forEach((title, types) -> {
            if (types.size() < 2) return;
            String more = types.size() > MAX_NAMED ? " and " + (types.size() - MAX_NAMED) + " more" : "";
            LOG.log(System.Logger.Level.WARNING, "the adapters of types " + String.join(", ", types.subList(0, Math.min(MAX_NAMED, types.size()))) + more
                    + " share the title '" + title + "', so screens cannot tell them apart");
        });
    }

    /** {@code body} with the thread's context class loader set to {@code loader}; a throw refused, naming the adapter and the call. */
    static <T> T call(String where, ClassLoader loader, String method, Supplier<T> body) {
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        thread.setContextClassLoader(Objects.requireNonNull(loader, "loader"));
        try {
            return body.get();
        } catch (RuntimeException | ServiceConfigurationError | LinkageError failed) {
            throw new IllegalArgumentException(where + ": " + method + " failed: " + failed, failed);
        } finally {
            thread.setContextClassLoader(before);
        }
    }
}
