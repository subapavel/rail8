package dev.rail8.runtime.plugin;

import dev.rail8.api.Component;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Entry;
import dev.rail8.api.Expressions;
import dev.rail8.api.Inbound;
import dev.rail8.api.StepFactory;
import dev.rail8.api.Timer;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.plugin.AdminService;
import dev.rail8.api.plugin.Command;
import dev.rail8.api.plugin.CommandContext;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.Plugin;
import dev.rail8.api.plugin.PluginSettings;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.db.Deadlines;
import io.vertx.core.Future;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The plugins of a node: its modules, found on its class path, and the plugins of its plugin directory ({@value #ENV}); what
 * they add is all the components, step factories and expression languages the node has, the built-in steps and the mock aside,
 * and the services of its admin API that its modules bring. The node and the CLI load them alike; only the node takes the
 * services ({@link #services}).
 *
 * <p>A module is a {@link Plugin} that a jar on the class path names in {@code META-INF/services}: the node's own build ships
 * one per component and step (http, sftp, direct, xslt with xpath, xsd, jq, mapping). Modules share the node's class loader. At
 * most {@value #MAX_MODULES} are found; they come in name order.
 *
 * <p>Each entry of the plugin directory, in name order, is one plugin: a {@code .jar} file, or a directory whose {@code .jar}
 * files (not its subdirectories', and nothing else in it) are the plugin's. Each plugin gets a class loader of its own over its
 * jars. Its parent passes on the JDK and, from the node, the classes and resources of {@link #SHARED} only, never a service
 * file; so a plugin's jars name its one {@link Plugin} in {@code META-INF/services} themselves. The plugins come after the
 * modules.
 *
 * <p>Loading refuses, with an {@link IllegalArgumentException} naming the module or entry: more than {@value #MAX_MODULES}
 * modules; a directory that is none, cannot be read or holds more than {@value #MAX_PLUGINS} entries; an entry that is neither a
 * {@code .jar} nor a directory, or a directory without a jar or with more than {@value #MAX_JARS}; jars that cannot be read; a
 * plugin whose jars name no implementation, or more than one, or one that cannot be built; a name that is null, no lower-case
 * label, {@code rail8} or another module's or plugin's; and a module or plugin built against an api this node does not load
 * ({@link #loads}). Loading takes each one's step factories, given its settings ({@link PluginSettings#of}), and its expression
 * languages, so a refusal of those is one too; then its command and that command's usage, once each ({@link #commands}). Refused
 * of those: a call that throws or a null, a plugin of the plugin directory that brings one, a module named as one of
 * {@link #CLI_COMMANDS} that brings one, and a usage outside the rule of {@link Command}.
 *
 * <p>A module or plugin adds and never replaces: a scheme, step type or expression language that is already another's is
 * refused, naming both owners, and so are a built-in step type ({@link FlowBuilder#BUILT_INS}), a step type the platform keeps
 * ({@link FlowBuilder#KEPT}), the scheme {@code mock}, and
 * the schemes {@code rail8} and {@code step} and every scheme that starts {@code rail8.} or {@code step.}, under which the
 * platform's own texts and the steps' are keyed. So are a call that throws — a component's {@code forms()} is called once
 * as it is built, so forms that cannot be built are one —, a null scheme, step type, language or {@code forms()}, a component
 * whose out direction reaches no connection unless it is one of the platform's internal adapters ({@link #INTERNAL}), so a flow
 * sends only through a connection, a component whose {@code reads()} is null, or names a kind of credential and does not
 * override {@code consumer(Inbound, Entry)}, so a caller's credential always reaches the node's entry, and more than
 * {@link Plugin#MAX_CONTRIBUTIONS} of one kind.
 * Each call into a module or plugin runs with the thread's context class loader set to its own for that call.
 *
 * <p>The same jars name adapters ({@link Adapter}, in {@code META-INF/services}): the class path's, and each entry's of the plugin
 * directory, whose jars may name adapters, at most one {@link Plugin}, or both, and not neither; at most
 * {@value Adapters#MAX_PER_JAR} adapters per jar. Each adapter is built and described as it loads, its description checked;
 * two adapters of one type are refused, naming both. While the node moves onto the adapter contract it loads plugins built
 * against api {@value #LEGACY_API} as well as against {@link Plugin#API}, and runs their components as before.
 *
 * <p>{@link #describe} gives each module and plugin as a line of the node's log, and {@link #list} gives each one with what it
 * brings, as the admin API lists them; both from the same values.
 *
 * <p>{@link #end} ends the adapters and waits for them, bounded: call it once the node has stopped, while its Vert.x still runs.
 * {@link #close} closes the plugins' class loaders: call it once nothing of theirs runs any more, after the node and its Vert.x
 * have stopped.
 *
 * @since 0.1
 */
public final class Plugins implements AutoCloseable {

    /** The environment variable naming the plugin directory; unset or blank, a node loads no plugin of a directory. */
    public static final String ENV = "RAIL8_PLUGINS";
    /** The platform's internal adapters, the only ones whose out direction may reach no connection. */
    static final Set<String> INTERNAL = Set.of("direct", "mock");
    /** The most modules the class path may name. */
    public static final int MAX_MODULES = 64;
    /** The most entries, so plugins, the plugin directory may hold. */
    public static final int MAX_PLUGINS = 64;
    /** The most jars one plugin's directory may hold. */
    public static final int MAX_JARS = 512;
    /** The command line's own commands: a module of one of these names brings no command. */
    public static final List<String> CLI_COMMANDS = List.of("validate", "test", "lock", "migrate", "deploy", "undeploy", "config", "user", "bootstrap", "key", "new-adapter", "help");
    /** The api of the plugins a node loads besides its own while the shipped components move onto the adapter contract. */
    static final String LEGACY_API = "0.4";
    /** The packages a plugin shares with the node, by name prefix: their classes and resources are the node's. */
    static final List<String> SHARED = List.of("dev.rail8.api.", "io.vertx.core.", "io.netty.", "org.slf4j.");

    private static final System.Logger LOG = System.getLogger(Plugins.class.getName());
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,63}");
    private static final Pattern API = Pattern.compile("(\\d{1,4})\\.(\\d{1,4})");
    private static final Pattern SERVICE_PATH = Pattern.compile("[a-z0-9-]{1,32}(/[a-z0-9-]{1,32}){0,3}");
    /** The first segments of the text keys that are not an adapter's: the platform's own, and those kept for the steps. */
    private static final List<String> RESERVED = List.of(Forms.PLATFORM, "step");
    /** The name that stands for the platform itself, its built-in steps and its mock: no module's or plugin's. */
    private static final String PLATFORM = "rail8";
    /** What a {@link LinkageError} in a plugin's call is most likely about. */
    private static final String SEES = "; a plugin sees the JDK, its own jars and the node's dev.rail8.api, io.vertx.core, io.netty and org.slf4j";

    /**
     * One loaded module or plugin.
     *
     * @param kind    {@code module} or {@code plugin}
     * @param where   where it was found, as a refusal while loading names it: {@code module <its class>} or {@code plugin <its entry>}
     * @param loader  the class loader its calls run with: the one of its class
     * @param own     a plugin's class loader of its own, closed with it; none for a module
     * @param name    what {@link Plugin#name()} answered
     * @param api     what {@link Plugin#api()} answered
     * @param version the {@code Implementation-Version} of the jar its implementation comes from; empty when none
     * @param sha256  the SHA-256, in hex, over the bytes of its jars in name order; empty for a module of a directory
     * @param from    where it came from: a module's jar or directory, a plugin's entry; empty for a module whose class has no
     *                location, {@code the class path} in its log line
     */
    private record Loaded(String kind, String where, Plugin plugin, ClassLoader loader, Optional<URLClassLoader> own, String name, String api,
                          Optional<String> version, Optional<String> sha256, Optional<String> from) {
        /** Whose a contribution of it is, in a refusal: {@code module <name>} or {@code plugin <name>}. */
        String who() {
            return kind + " " + name;
        }
    }

    /** A name and an api that passed their checks. */
    private record Checked(String name, String api) {}

    /** A module's command, its usage as it answered at load, and the module's class loader it runs with. */
    private record Commanded(Command command, String usage, ClassLoader loader) {}

    /**
     * One module or plugin as the node lists it: who it is and what it brings.
     *
     * @param kind      {@code module} or {@code plugin}
     * @param name      its name
     * @param version   the {@code Implementation-Version} of the jar its implementation comes from; empty when none
     * @param api       the api version it was built against
     * @param sha256    the SHA-256, in hex, over the bytes of its jars in name order; empty for a module of a directory
     * @param from      where it came from: a module's jar or directory, a plugin's entry of the plugin directory; empty for a
     *                  module whose class has no location
     * @param schemes   the schemes of its components, sorted; none until the node has built every component
     *                  ({@link #components(ComponentContext)})
     * @param steps     the types of its step factories, sorted
     * @param languages the names of its expression languages, sorted
     * @param command   whether it brings a command of the command line
     */
    public record Listed(String kind, String name, Optional<String> version, String api, Optional<String> sha256, Optional<String> from,
                         List<String> schemes, List<String> steps, List<String> languages, boolean command) {
        public Listed {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(api, "api");
            Objects.requireNonNull(sha256, "sha256");
            Objects.requireNonNull(from, "from");
            schemes = List.copyOf(schemes);
            steps = List.copyOf(steps);
            languages = List.copyOf(languages);
        }
    }

    private final List<Loaded> loaded;
    /** The adapters found, in the order found: the class path's, then each entry's of the plugin directory. */
    private final List<Adapters.Found> adapters;
    /** The class loaders of the entries of the plugin directory that name adapters and no plugin, closed with these plugins. */
    private final List<URLClassLoader> adapterLoaders;
    /** The adapters begun ({@link #components(ComponentContext)}) and not ended yet, each ended once by {@link #end} or {@link #close}. */
    private final List<Adapters.Found> begun = Collections.synchronizedList(new ArrayList<>());
    /** Set once {@link #components(ComponentContext, boolean)} has begun the adapters' own instances. */
    private final AtomicBoolean built = new AtomicBoolean();
    private final List<StepFactory> steps;
    private final List<Expressions> languages;
    /** The step types and the languages each one brings, by its name, sorted. */
    private final Map<String, List<String>> stepTypes;
    private final Map<String, List<String>> languageNames;
    /** Each module's command, by its name, in name order. */
    private final SequencedMap<String, Commanded> commands;
    /** The schemes each one's components have, by its name, sorted: recorded when every component was built. */
    private volatile Map<String, List<String>> schemes = Map.of();

    private Plugins(List<Loaded> loaded, List<Adapters.Found> adapters, List<URLClassLoader> adapterLoaders, List<StepFactory> steps,
                    Map<String, List<String>> stepTypes, List<Expressions> languages, Map<String, List<String>> languageNames,
                    SequencedMap<String, Commanded> commands) {
        this.loaded = List.copyOf(loaded);
        this.adapters = List.copyOf(adapters);
        this.adapterLoaders = List.copyOf(adapterLoaders);
        this.steps = List.copyOf(steps);
        this.stepTypes = Map.copyOf(stepTypes);
        this.languages = List.copyOf(languages);
        this.languageNames = Map.copyOf(languageNames);
        this.commands = Collections.unmodifiableSequencedMap(new LinkedHashMap<>(commands));
    }

    /**
     * The node's: the modules of the class path {@link Plugins} is loaded from, then the plugins of the directory {@code env}
     * names in {@value #ENV} (none when it is unset or blank), each one's settings read from {@code env}.
     */
    public static Plugins fromEnv(Map<String, String> env) {
        return load(Plugins.class.getClassLoader(), dir(env), env);
    }

    /** The plugin directory {@code env} names in {@value #ENV}; empty when the variable is unset or blank. */
    public static Optional<Path> dir(Map<String, String> env) {
        return Optional.ofNullable(env.get(ENV)).filter(dir -> !dir.isBlank()).map(Path::of);
    }

    /**
     * The modules {@code classPath} names, in name order, then the plugins of {@code dir}, each entry of it one, in entry order
     * (see the class comment); their step factories and expression languages taken.
     *
     * @param classPath the class loader whose service files name the modules: the node's own
     * @param dir       the plugin directory; empty for none
     * @param env       the variables each one's settings are read from ({@link PluginSettings#of}): a node's environment, or
     *                  empty for none, as {@code rail8 validate} and {@code rail8 test} pass
     */
    public static Plugins load(ClassLoader classPath, Optional<Path> dir, Map<String, String> env) {
        Objects.requireNonNull(classPath, "classPath");
        Objects.requireNonNull(env, "env");
        List<Loaded> loaded = new ArrayList<>();
        List<Adapters.Found> adapters = new ArrayList<>();
        List<URLClassLoader> adapterLoaders = new ArrayList<>();
        try {
            loaded.addAll(modules(classPath));
            adapters.addAll(Adapters.find(classPath, type -> true, "the class path", type -> location(type).map(Plugins::fileName)));
            if (dir.isPresent()) plugins(dir.get(), loaded, adapters, adapterLoaders);
            Adapters.unique(adapters);
            Adapters.warn(adapters);
            Map<String, String> whereByName = new HashMap<>();
            for (Loaded l : loaded) {
                String other = whereByName.putIfAbsent(l.name(), l.where());
                if (other != null) throw new IllegalArgumentException(l.where() + ": the name " + l.name() + " is " + other + "'s already");
            }
            Map<String, String> builtIn = new HashMap<>();
            FlowBuilder.BUILT_INS.forEach(type -> builtIn.put(type, "is built in"));
            FlowBuilder.KEPT.forEach(builtIn::putIfAbsent);
            Map<String, List<String>> stepTypes = new HashMap<>();
            List<StepFactory> steps = merge(loaded, "steps()", l -> l.plugin().steps(PluginSettings.of(l.name(), env)), StepFactory::type,
                    "step type", builtIn, null, null, IllegalArgumentException::new, stepTypes);
            Map<String, List<String>> languageNames = new HashMap<>();
            List<Expressions> languages = merge(loaded, "languages()", l -> l.plugin().languages(), Expressions::language, "expression language",
                    Map.of(), null, null, IllegalArgumentException::new, languageNames);
            return new Plugins(loaded, adapters, adapterLoaders, steps, stepTypes, languages, languageNames, commands(loaded));
        } catch (RuntimeException refused) {
            close(loaded);
            adapterLoaders.forEach(l -> close(l.getName(), l));
            throw refused;
        }
    }

    /** The modules {@code classPath} names, in name order. */
    private static List<Loaded> modules(ClassLoader classPath) {
        List<ServiceLoader.Provider<Plugin>> providers;
        try {
            providers = ServiceLoader.load(Plugin.class, classPath).stream().limit(MAX_MODULES + 1L).toList();
        } catch (ServiceConfigurationError | LinkageError broken) {
            throw new IllegalArgumentException("the class path names a module that cannot be found: " + broken, broken);
        }
        if (providers.size() > MAX_MODULES) throw new IllegalArgumentException("the class path names more than " + MAX_MODULES + " modules");
        List<Loaded> modules = new ArrayList<>();
        for (ServiceLoader.Provider<Plugin> provider : providers) modules.add(module(provider));
        modules.sort(Comparator.comparing(Loaded::name));
        return modules;
    }

    /** The module of {@code provider}, a class of the class path. */
    private static Loaded module(ServiceLoader.Provider<Plugin> provider) {
        Class<? extends Plugin> type = provider.type();
        String where = "module " + type.getName();
        ClassLoader loader = type.getClassLoader();
        Plugin plugin;
        try {
            plugin = withContext(loader, provider::get);
        } catch (ServiceConfigurationError | LinkageError broken) {
            throw new IllegalArgumentException(where + ": its implementation cannot be built: " + broken, broken);
        }
        Checked checked = checked(where, plugin, loader);
        Optional<Path> location = location(type);
        Optional<String> from = location.map(Plugins::fileName);
        Optional<String> sha256 = location.filter(Files::isRegularFile).map(jar -> sha256(List.of(jar), where));
        return new Loaded("module", where, plugin, loader, Optional.empty(), checked.name(), checked.api(), version(type), sha256, from);
    }

    /** A jar's file name, or a directory's whole path. */
    private static String fileName(Path location) {
        return Files.isRegularFile(location) ? location.getFileName().toString() : location.toString();
    }

    /** The jar, or the directory of classes, {@code type} was loaded from; empty when that is no file. */
    private static Optional<Path> location(Class<?> type) {
        CodeSource source = type.getProtectionDomain().getCodeSource();
        URL url = source == null ? null : source.getLocation();
        if (url == null || !"file".equals(url.getProtocol())) return Optional.empty();
        try {
            return Optional.of(Path.of(url.toURI()));
        } catch (URISyntaxException | IllegalArgumentException noPath) {
            return Optional.empty();
        }
    }

    /**
     * The plugins of {@code dir}, each entry of it one, added to {@code into} as each loads, and each entry's adapters to
     * {@code adapters}; the class loader of an entry with adapters and no plugin goes into {@code adapterLoaders}, so a refusal
     * closes those before it.
     */
    private static void plugins(Path dir, List<Loaded> into, List<Adapters.Found> adapters, List<URLClassLoader> adapterLoaders) {
        if (!Files.isDirectory(dir)) throw new IllegalArgumentException(ENV + " names no directory: " + dir);
        List<Path> entries = list(dir, ENV + " " + dir);
        if (entries.size() > MAX_PLUGINS) {
            throw new IllegalArgumentException(ENV + " holds " + entries.size() + " entries; at most " + MAX_PLUGINS);
        }
        Gate gate = new Gate(Plugins.class.getClassLoader());
        for (Path entry : entries) {
            String at = entry.getFileName().toString();
            List<Path> jars = jars(entry, at);
            URLClassLoader loader = new URLClassLoader("rail8-plugin-" + at, urls(jars), gate);
            try {
                List<Adapters.Found> found = Adapters.find(loader, type -> type.getClassLoader() == loader, "plugin " + at, type -> Optional.of(at));
                Optional<Loaded> plugin = plugin(entry, at, jars, loader, found.isEmpty());
                adapters.addAll(found);
                if (plugin.isPresent()) into.add(plugin.get());
                else adapterLoaders.add(loader);
            } catch (RuntimeException refused) {
                close(at, loader);
                throw refused;
            }
        }
    }

    /**
     * The plugin of {@code entry}, whose jars {@code loader} reads; empty when they name none and {@code needed} is false, as for
     * an entry that names adapters only.
     */
    private static Optional<Loaded> plugin(Path entry, String at, List<Path> jars, URLClassLoader loader, boolean needed) {
        String where = "plugin " + at;
        List<ServiceLoader.Provider<Plugin>> own;
        Plugin plugin;
        try {
            own = ServiceLoader.load(Plugin.class, loader).stream().filter(p -> p.type().getClassLoader() == loader).toList();
            if (own.isEmpty() && !needed) return Optional.empty();
            if (own.size() != 1) {
                throw new IllegalArgumentException(where + ": its jars name " + own.size() + " implementations of " + Plugin.class.getName()
                        + " in META-INF/services and " + (needed ? "no" : "some") + " implementations of " + Adapter.class.getName()
                        + "; an entry names adapters, at most one plugin, or both");
            }
            plugin = withContext(loader, own.getFirst()::get);
        } catch (ServiceConfigurationError | LinkageError broken) {
            throw new IllegalArgumentException(where + ": its implementation cannot be built: " + broken, broken);
        }
        Checked checked = checked(where, plugin, loader);
        return Optional.of(new Loaded("plugin", where, plugin, loader, Optional.of(loader), checked.name(), checked.api(), version(own.getFirst().type()),
                Optional.of(sha256(jars, where)), Optional.of(at)));
    }

    /** The name and api of {@code plugin}, found at {@code where}, once they pass: a lower-case label, not {@code rail8}, an api this node loads. */
    private static Checked checked(String where, Plugin plugin, ClassLoader loader) {
        String name = call(where, loader, "name()", plugin::name, IllegalArgumentException::new);
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(where + ": the name '" + name
                    + "' is not a lower-case letter followed by at most 63 lower-case letters, digits or dashes");
        }
        if (PLATFORM.equals(name)) throw new IllegalArgumentException(where + ": the name " + PLATFORM + " stands for the platform itself");
        String api = String.valueOf(call(where, loader, "api()", plugin::api, IllegalArgumentException::new));
        if (!loads(Plugin.API, api) && !LEGACY_API.equals(api)) {
            throw new IllegalArgumentException(where + ": built against api " + api + ", which a node of api " + Plugin.API
                    + " does not load; build it again on the contract of api " + Plugin.API);
        }
        return new Checked(name, api);
    }

    /** The {@code Implementation-Version} of the jar {@code type} comes from; empty when none. */
    private static Optional<String> version(Class<?> type) {
        return Optional.ofNullable(type.getPackage()).map(Package::getImplementationVersion);
    }

    /**
     * Whether a node of api {@code node} loads a plugin built against {@code plugin}, both {@code major.minor}: while the node's
     * major is 0, the same major.minor only; from 1 on, the same major and a minor up to the node's.
     */
    static boolean loads(String node, String plugin) {
        var n = API.matcher(node);
        var p = API.matcher(plugin);
        if (!n.matches() || !p.matches()) return false;
        int major = Integer.parseInt(n.group(1));
        int minor = Integer.parseInt(n.group(2));
        int pluginMajor = Integer.parseInt(p.group(1));
        int pluginMinor = Integer.parseInt(p.group(2));
        return major == 0 ? pluginMajor == 0 && pluginMinor == minor : pluginMajor == major && pluginMinor <= minor;
    }

    /**
     * Each module's components, then each plugin's, built over {@code context}, then each adapter as a component, begun over a
     * scope of {@code context} ({@link Adapter#begin}); an {@link IllegalStateException} for a refusal (see the class comment),
     * as {@code Node.start} does for two components of one scheme, and for an adapter whose type is a component's scheme or
     * whose {@code begin} throws, naming it. Their schemes are what {@link #list()} lists from then on. The first call begins the
     * instance each adapter was described by; a later one, as {@code rail8 test} makes after its check, begins a fresh instance of
     * its class, so no instance is begun twice.
     */
    public List<Component> components(ComponentContext context) {
        return components(context, true);
    }

    /**
     * As {@link #components(ComponentContext)}; with {@code prepares} false, for a build that only checks a package, each
     * adapter's send parts are built without their {@code prepare}, so the check contacts no partner.
     */
    public List<Component> components(ComponentContext context, boolean prepares) {
        Objects.requireNonNull(context, "context");
        Map<String, List<String>> owned = new HashMap<>();
        List<Component> all = new ArrayList<>(components(loaded, context, owned));
        Map<String, String> owners = new HashMap<>();
        for (Loaded l : loaded) owned.getOrDefault(l.name(), List.of()).forEach(scheme -> owners.put(scheme, l.who()));
        for (Adapters.Found f : adapters) {
            String other = owners.get(f.type());
            if (other != null) throw new IllegalStateException(f.where() + ": the type " + f.type() + " is " + other + "'s scheme already");
        }
        boolean again = built.getAndSet(true);
        for (Adapters.Found f : adapters) all.add(begin(again ? f.again() : f, context, prepares));
        schemes = Map.copyOf(owned);
        return List.copyOf(all);
    }

    /** {@code f}'s adapter as a component over {@code context}, begun over its scope and ended by {@link #close}. */
    private AdapterComponent begin(Adapters.Found f, ComponentContext context, boolean prepares) {
        AdapterComponent component = new AdapterComponent(f.adapter(), f.description(), context, prepares);
        try {
            Adapters.call(f.where(), f.loader(), "begin()", () -> {
                f.adapter().begin(component.scope());
                return null;
            });
        } catch (IllegalArgumentException refused) {
            throw new IllegalStateException(refused.getMessage(), refused.getCause());
        }
        begun.add(f);
        return component;
    }

    /**
     * The components of the module or plugin named {@code name} alone, built over {@code context} and checked as
     * {@link #components(ComponentContext)} checks them; else the adapter of type {@code name} as a component, a fresh instance
     * of its class begun over a scope of {@code context} and ended by {@link #close}; none when nothing has that name. For a
     * caller that built every component once and needs one again over other fakes, as {@code rail8 test} needs the direct
     * adapter for each case.
     */
    public List<Component> components(String name, ComponentContext context) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(context, "context");
        List<Loaded> named = loaded.stream().filter(l -> l.name().equals(name)).toList();
        if (!named.isEmpty()) return components(named, context, new HashMap<>());
        for (Adapters.Found f : adapters) {
            if (f.type().equals(name)) return List.of(begin(f.again(), context, true));
        }
        return List.of();
    }

    private static List<Component> components(List<Loaded> loaded, ComponentContext context, Map<String, List<String>> owned) {
        return merge(loaded, "components()", l -> l.plugin().components(context), Component::scheme, "scheme",
                Map.of("mock", "is the platform's mock"), "forms()", Plugins::forms, IllegalStateException::new, owned);
    }

    /**
     * The forms of {@code c}, once they keep the rule of the internal adapters and its consumers enter what they read; null when
     * it has none.
     */
    private static Forms forms(Component c) {
        if (reserved(c.scheme())) throw new Broken("the scheme " + c.scheme() + " is the platform's own");
        Forms forms = c.forms();
        if (forms != null && forms.serves(Direction.OUT) && !forms.connects(Direction.OUT) && !INTERNAL.contains(c.scheme())) {
            throw new Broken("the out direction of scheme " + c.scheme() + " reaches no connection: only the platform's internal adapters "
                    + INTERNAL.stream().sorted().toList() + " send without one");
        }
        Set<CredentialKind> reads = c.reads();
        if (reads == null) throw new Broken("scheme " + c.scheme() + ": reads() answered null");
        if (!reads.isEmpty() && !entersWhatItReads(c)) {
            throw new Broken("scheme " + c.scheme() + " reads the credentials " + reads.stream().sorted().toList()
                    + " but does not override consumer(Inbound, Entry), through which its consumers hand them to the node's entry");
        }
        return forms;
    }

    /**
     * Whether {@code scheme} is one no component may have: {@code rail8} and {@code step}, and every scheme that starts
     * {@code rail8.} or {@code step.}, under which the platform's own texts and the steps' are keyed.
     */
    static boolean reserved(String scheme) {
        return RESERVED.stream().anyMatch(r -> scheme.equals(r) || scheme.startsWith(r + "."));
    }

    /** Whether {@code c}'s class overrides {@link Component#consumer(Inbound, Entry)}. */
    static boolean entersWhatItReads(Component c) {
        try {
            return c.getClass().getMethod("consumer", Inbound.class, Entry.class).getDeclaringClass() != Component.class;
        } catch (NoSuchMethodException none) {   // a public method of a public interface: always found
            return false;
        }
    }

    /** A rule a contribution breaks, found by a check of the node's own: refused naming its owner, never as a failed call. */
    private static final class Broken extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Broken(String rule) { super(rule, null, false, false); }
    }

    /**
     * Each module's services of the admin API, by its name, each module's built over its settings read from {@code env}
     * ({@link PluginSettings#of}); a module that brings none is not listed. The node calls it once, at its start; {@code rail8
     * validate} and {@code rail8 test} never do. Refused, with an {@link IllegalArgumentException} naming the module or plugin:
     * a plugin of the plugin directory that brings one, a call that throws or a null service, more than
     * {@link Plugin#MAX_CONTRIBUTIONS}, a method other than {@code GET} or {@code POST}, a path outside the rule of
     * {@link AdminService#path()} ({@link #servicePath}), and two services of one module with the same method and path.
     */
    public Map<String, List<AdminService>> services(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        Map<String, List<AdminService>> all = new LinkedHashMap<>();
        for (Loaded l : loaded) {
            String who = l.who();
            List<AdminService> brought = call(who, l.loader(), "services()", () -> List.copyOf(l.plugin().services(PluginSettings.of(l.name(), env))),
                    IllegalArgumentException::new);
            if (brought.isEmpty()) continue;
            if (l.own().isPresent()) {
                throw new IllegalArgumentException(who + ": services() brings " + brought.size() + " admin services; only a module brings them, no plugin of " + ENV);
            }
            if (brought.size() > Plugin.MAX_CONTRIBUTIONS) {
                throw new IllegalArgumentException(who + ": services() brings " + brought.size() + "; at most " + Plugin.MAX_CONTRIBUTIONS);
            }
            Set<String> routes = new HashSet<>();
            for (AdminService service : brought) {
                String type = service.getClass().getName();
                String method = call(who, l.loader(), "method() of " + type, service::method, IllegalArgumentException::new);
                String path = call(who, l.loader(), "path() of " + type, service::path, IllegalArgumentException::new);
                if (!"GET".equals(method) && !"POST".equals(method)) {
                    throw new IllegalArgumentException(who + ": the method of " + type + " is '" + method + "'; an admin service is GET or POST");
                }
                if (!servicePath(path)) {
                    throw new IllegalArgumentException(who + ": the path of " + type + " is '" + path
                            + "'; an admin service's path is 1 to 4 segments of [a-z0-9-]{1,32}, joined by slashes");
                }
                if (!routes.add(method + " " + path)) throw new IllegalArgumentException(who + ": two admin services are " + method + " " + path);
            }
            all.put(l.name(), brought);
        }
        return Collections.unmodifiableMap(all);
    }

    /**
     * Each module's command, by its name, in load order, each usage taken once; refused as the class comment says.
     */
    private static SequencedMap<String, Commanded> commands(List<Loaded> loaded) {
        SequencedMap<String, Commanded> commands = new LinkedHashMap<>();
        for (Loaded l : loaded) {
            String who = l.who();
            Optional<Command> brought = call(who, l.loader(), "command()", () -> l.plugin().command(), IllegalArgumentException::new);
            if (brought == null) throw new IllegalArgumentException(who + ": command() is null");
            if (brought.isEmpty()) continue;
            if (l.own().isPresent()) throw new IllegalArgumentException(who + ": command() brings a command; only a module brings one, no plugin of " + ENV);
            if (CLI_COMMANDS.contains(l.name())) throw new IllegalArgumentException(who + ": its command is the CLI's own " + l.name());
            Command command = brought.get();
            String type = command.getClass().getName();
            String usage = call(who, l.loader(), "usage() of " + type, command::usage, IllegalArgumentException::new);
            if (usage == null) throw new IllegalArgumentException(who + ": the usage of " + type + " is null");
            Optional<String> refused = usageRefusal(usage);
            if (refused.isPresent()) throw new IllegalArgumentException(who + ": the usage of " + type + " " + refused.get());
            commands.put(l.name(), new Commanded(command, usage, l.loader()));
        }
        return commands;
    }

    /**
     * Why {@code usage} breaks the rule of {@link Command}, as the end of a refusal: more than {@value Command#MAX_USAGE_LINES}
     * lines split at {@code \n}, a line over {@value Command#MAX_USAGE_LINE} {@code char}s, a control character other than
     * {@code \n} or a format character; empty when it keeps it.
     */
    static Optional<String> usageRefusal(String usage) {
        String[] lines = usage.split("\n", -1);
        if (lines.length > Command.MAX_USAGE_LINES) return Optional.of("has " + lines.length + " lines; at most " + Command.MAX_USAGE_LINES);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.length() > Command.MAX_USAGE_LINE) {
                return Optional.of("has " + line.length() + " chars on line " + (i + 1) + "; at most " + Command.MAX_USAGE_LINE);
            }
            int at = 0;
            while (at < line.length()) {
                int c = line.codePointAt(at);
                int type = Character.getType(c);
                if (type == Character.CONTROL || type == Character.FORMAT) {
                    return Optional.of(String.format(Locale.ROOT, "holds U+%04X on line %d; no control or format character", c, i + 1));
                }
                at += Character.charCount(c);
            }
        }
        return Optional.empty();
    }

    /** The usage of each module's command, by the module's name, in name order. */
    public SequencedMap<String, String> commands() {
        SequencedMap<String, String> usages = new LinkedHashMap<>();
        commands.forEach((name, c) -> usages.put(name, c.usage()));
        return Collections.unmodifiableSequencedMap(usages);
    }

    /**
     * Runs the command of the module {@code name} once over {@code context}, on the calling thread, with the thread's context
     * class loader set to the module's for the run, and returns what it returned.
     *
     * @throws IllegalArgumentException when the module brings no command, or there is none of that name
     * @throws IOException              what the command throws
     * @throws InterruptedException     what the command throws
     */
    public int run(String name, CommandContext context) throws IOException, InterruptedException {
        Objects.requireNonNull(context, "context");
        Commanded commanded = commands.get(name);
        if (commanded == null) throw new IllegalArgumentException("module " + name + " brings no command");
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        thread.setContextClassLoader(commanded.loader());
        try {
            return commanded.command().run(context);
        } finally {
            thread.setContextClassLoader(before);
        }
    }

    /** Whether {@code path} is the path of an admin service: 1 to 4 segments of {@code [a-z0-9-]{1,32}}, joined by single slashes. */
    static boolean servicePath(String path) {
        return path != null && SERVICE_PATH.matcher(path).matches();
    }

    /** Each module's step factories, then each plugin's, as loading took them. */
    public List<StepFactory> steps() {
        return steps;
    }

    /** Each module's expression languages, then each plugin's, as loading took them. */
    public List<Expressions> languages() {
        return languages;
    }

    /**
     * One line per module, then per plugin, for the node's log: {@code module <name> <version> (api <api>, sha256 <hex>) from
     * <jar>}, {@code plugin <name> <version> (api <api>, sha256 <hex>) from <entry>}; {@code -} for a version or digest it has not.
     */
    public List<String> describe() {
        List<String> lines = new ArrayList<>();
        loaded.forEach(l -> lines.add(l.who() + " " + l.version().orElse("-") + " (api " + l.api() + ", sha256 " + l.sha256().orElse("-")
                + ") from " + l.from().orElse("the class path")));
        adapters.forEach(f -> lines.add("adapter " + f.type() + " " + f.version().orElse("-") + " (api " + f.description().api() + ") from "
                + f.from().orElse("the class path")));
        return List.copyOf(lines);
    }

    /**
     * Each module, then each plugin, with what it brings, then each adapter (kind {@code adapter}, named by its type, which is
     * its one scheme), in the order of {@link #describe()}.
     */
    public List<Listed> list() {
        Map<String, List<String>> built = schemes;
        List<Listed> listed = new ArrayList<>();
        loaded.forEach(l -> listed.add(new Listed(l.kind(), l.name(), l.version(), l.api(), l.sha256(), l.from(), built.getOrDefault(l.name(), List.of()),
                stepTypes.getOrDefault(l.name(), List.of()), languageNames.getOrDefault(l.name(), List.of()), commands.containsKey(l.name()))));
        adapters.forEach(f -> listed.add(new Listed("adapter", f.type(), f.version(), f.description().api(), Optional.empty(), f.from(),
                List.of(f.type()), List.of(), List.of(), false)));
        return List.copyOf(listed);
    }

    /**
     * Ends every adapter begun and not ended yet ({@link Adapter#end}), each with its class loader as the context class loader;
     * the answer completes once each end has completed, or once {@code bound} has passed on {@code timer}, whichever comes first.
     * A failure, a throw and the bound passing are logged, never the answer's failure. Call it while the Vert.x the adapters were
     * begun over still runs, before {@link #close}.
     */
    public Future<Void> end(Timer timer, Duration bound) {
        Objects.requireNonNull(timer, "timer");
        Objects.requireNonNull(bound, "bound");
        Future<Void> all = Future.all(taken().stream().map(Plugins::end).toList()).mapEmpty();
        return Deadlines.within(timer, bound, all, "the adapters' end", () -> { }).otherwise(late -> {
            LOG.log(System.Logger.Level.WARNING, late.getMessage());
            return null;
        });
    }

    /**
     * Ends every adapter begun and not ended yet ({@link #end}) without waiting for its end to complete, then closes every
     * plugin's class loader; one that fails to close is logged and the others are still closed.
     */
    @Override
    public void close() {
        taken().forEach(Plugins::end);
        close(loaded);
        adapterLoaders.forEach(l -> close(l.getName(), l));
    }

    /** The adapters begun and not ended yet, from now on ended. */
    private List<Adapters.Found> taken() {
        synchronized (begun) {
            List<Adapters.Found> ending = List.copyOf(begun);
            begun.clear();
            return ending;
        }
    }

    /** {@code f}'s adapter ended: completes once its end has, a failure, a throw or a null answer logged, never failing. */
    private static Future<Void> end(Adapters.Found f) {
        try {
            Future<Void> ended = Adapters.call(f.where(), f.loader(), "end()", f.adapter()::end);
            if (ended == null) {
                LOG.log(System.Logger.Level.WARNING, f.where() + ": end() answered null");
                return Future.succeededFuture();
            }
            return ended.otherwise(failed -> {
                LOG.log(System.Logger.Level.WARNING, f.where() + ": end() failed", failed);
                return null;
            });
        } catch (IllegalArgumentException failed) {
            LOG.log(System.Logger.Level.WARNING, failed.getMessage(), failed.getCause());
            return Future.succeededFuture();
        }
    }

    private static void close(List<Loaded> loaded) {
        loaded.forEach(l -> l.own().ifPresent(own -> close(l.from().orElse(l.where()), own)));
    }

    private static void close(String entry, URLClassLoader loader) {
        try {
            loader.close();
        } catch (IOException failed) {
            LOG.log(System.Logger.Level.WARNING, "closing the class loader of plugin " + entry + " failed", failed);
        }
    }

    /**
     * What each of {@code loaded} brings by {@code method} ({@code contributions}), keyed by {@code key}: a key that is
     * {@code reserved} is refused with the reason it maps to, and one that is already taken names its owner. When {@code check}
     * is not null it is called on each contribution, as {@code checked}: what it throws, or a null it returns, refuses it. The
     * keys of each one that brings any go into {@code owned}, by its name, sorted.
     */
    private static <T> List<T> merge(List<Loaded> loaded, String method, Function<Loaded, List<T>> contributions, Function<T, String> key, String keyName,
                                     Map<String, String> reserved, String checked, Function<T, ?> check, BiFunction<String, Throwable, RuntimeException> refusal,
                                     Map<String, List<String>> owned) {
        List<T> all = new ArrayList<>();
        Map<String, String> owners = new HashMap<>();
        for (Loaded p : loaded) {
            String who = p.who();
            List<T> brought = call(who, p.loader(), method, () -> List.copyOf(contributions.apply(p)), refusal);
            if (brought.size() > Plugin.MAX_CONTRIBUTIONS) {
                throw refusal.apply(who + ": " + method + " brings " + brought.size() + "; at most " + Plugin.MAX_CONTRIBUTIONS, null);
            }
            List<String> keys = new ArrayList<>();
            for (T t : brought) {
                String k = call(who, p.loader(), keyName + " of " + t.getClass().getName(), () -> key.apply(t), refusal);
                if (k == null) throw refusal.apply(who + ": the " + keyName + " of " + t.getClass().getName() + " is null", null);
                if (reserved.containsKey(k)) throw refusal.apply(who + ": the " + keyName + " " + k + " " + reserved.get(k), null);
                String owner = owners.putIfAbsent(k, who);
                if (owner != null) {
                    throw refusal.apply(who + ": the " + keyName + " " + k + " is " + owner + "'s already; a plugin adds and never replaces", null);
                }
                if (check != null && call(who, p.loader(), checked + " of " + t.getClass().getName(), () -> check.apply(t), refusal) == null) {
                    throw refusal.apply(who + ": " + checked + " of " + t.getClass().getName() + " is null", null);
                }
                all.add(t);
                keys.add(k);
            }
            if (!keys.isEmpty()) owned.put(p.name(), keys.stream().sorted().toList());
        }
        return List.copyOf(all);
    }

    /**
     * {@code body}, a call into a plugin's {@code method} with the context class loader {@code loader}; what it throws, as a
     * {@code refusal} whose message starts with {@code who}.
     */
    private static <T> T call(String who, ClassLoader loader, String method, Supplier<T> body, BiFunction<String, Throwable, RuntimeException> refusal) {
        try {
            return withContext(loader, body);
        } catch (Broken broken) {
            throw refusal.apply(who + ": " + broken.getMessage(), null);
        } catch (RuntimeException | ServiceConfigurationError | LinkageError failed) {
            throw refusal.apply(who + ": " + method + " failed: " + failed + (failed instanceof LinkageError ? SEES : ""), failed);
        }
    }

    /** {@code body} with the thread's context class loader set to {@code loader}, the caller's back afterwards. */
    private static <T> T withContext(ClassLoader loader, Supplier<T> body) {
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            return body.get();
        } finally {
            thread.setContextClassLoader(before);
        }
    }

    /** The entries of {@code dir}, in name order; a directory that cannot be read is refused, its message starting with {@code what}. */
    private static List<Path> list(Path dir, String what) {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.sorted().toList();
        } catch (IOException | UncheckedIOException failed) {
            throw new IllegalArgumentException(what + " cannot be read: " + failed, failed);
        }
    }

    /** The jars of the plugin {@code entry}: itself, or the {@code .jar} files of its directory, in name order. */
    private static List<Path> jars(Path entry, String at) {
        if (Files.isRegularFile(entry) && at.endsWith(".jar")) return List.of(entry);
        if (!Files.isDirectory(entry)) throw new IllegalArgumentException("plugin " + at + ": an entry of " + ENV + " is a .jar or a directory of jars");
        List<Path> jars = list(entry, "plugin " + at + ": its directory").stream().filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar")).toList();
        if (jars.isEmpty()) throw new IllegalArgumentException("plugin " + at + ": the directory holds no .jar");
        if (jars.size() > MAX_JARS) throw new IllegalArgumentException("plugin " + at + ": the directory holds " + jars.size() + " jars; at most " + MAX_JARS);
        return jars;
    }

    private static URL[] urls(List<Path> jars) {
        URL[] urls = new URL[jars.size()];
        for (int i = 0; i < urls.length; i++) {
            try {
                urls[i] = jars.get(i).toUri().toURL();
            } catch (MalformedURLException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        return urls;
    }

    /** The SHA-256 over {@code jars}; jars that cannot be read are refused, naming the module or plugin found {@code where}. */
    private static String sha256(List<Path> jars, String where) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Path jar : jars) {
                try (InputStream in = new DigestInputStream(Files.newInputStream(jar), digest)) {
                    in.transferTo(OutputStream.nullOutputStream());
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        } catch (IOException failed) {
            throw new IllegalArgumentException(where + ": its jars cannot be read: " + failed, failed);
        }
    }

    /**
     * The parent of every plugin's class loader: the JDK (the platform class loader) and, from the node's class loader, the
     * classes and resources of {@link #SHARED} only. A service file is no shared resource, so a plugin's loader lists the
     * providers of its own jars.
     */
    static final class Gate extends ClassLoader {
        static {
            registerAsParallelCapable();
        }

        private final ClassLoader node;

        Gate(ClassLoader node) {
            super("rail8-plugin-gate", ClassLoader.getPlatformClassLoader());
            this.node = node;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (SHARED.stream().anyMatch(name::startsWith)) return node.loadClass(name);
            throw new ClassNotFoundException(name);
        }

        @Override
        protected URL findResource(String name) {
            return shared(name) ? node.getResource(name) : null;
        }

        @Override
        protected Enumeration<URL> findResources(String name) throws IOException {
            return shared(name) ? node.getResources(name) : Collections.emptyEnumeration();
        }

        private static boolean shared(String resource) {
            return SHARED.stream().anyMatch(p -> resource.startsWith(p.replace('.', '/')));
        }
    }
}
