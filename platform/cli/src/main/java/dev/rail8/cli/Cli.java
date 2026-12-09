package dev.rail8.cli;

import dev.rail8.api.plugin.CommandContext;
import dev.rail8.runtime.Main;
import dev.rail8.runtime.plugin.Plugins;
import dev.rail8.runtime.time.VertxTimer;
import io.vertx.core.Vertx;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.ServiceConfigurationError;
import java.util.concurrent.CompletableFuture;

/**
 * The {@code rail8} command line: {@code validate}, {@code test}, {@code lock}, {@code migrate}, {@code deploy}, {@code undeploy}, {@code user add}, {@code bootstrap},
 * {@code key new}, {@code new-adapter} and {@code help},
 * and {@code rail8 <name>}, the command a module of its class path brings ({@link dev.rail8.api.plugin.Command}).
 * Exit codes: 0 done, 1 the package has problems, a flow test failed, or the node refused or could not be reached, 2 a usage
 * error or refused plugins (nothing done).
 * Everything a command reports goes to stdout; stderr carries the usage and the tool's own failures.
 *
 * @since 0.1
 */
public final class Cli {

    /** The CLI's own commands, before the modules' commands in {@code rail8 help}. */
    static final String COMMANDS = """
            usage: rail8 <command> [arguments]
              validate <dir> [--env <env>] [--deps <dir>] [--plugins <dir>]
                  check the package in <dir> as a node would deploy it (schemas, component configs, a dry build of every
                  flow) and print its tree and its problems (environment: dev unless --env); its dependencies, read
                  from the repositories and commits package.lock pins, are held for the dry build, never deployed; nothing
                  is started or stored; the node has the plugins of --plugins, else of $RAIL8_PLUGINS, else none
              test <dir> [--deps <dir>] [--plugins <dir>]
                  run the package's flow tests (*.test.yaml) as a node of environment ci would, each case on mocks and
                  in-memory stores of its own and on virtual time; print PASS or FAIL per case and what failed (a problem
                  validate would print runs no case); each case's node deploys the package's dependencies, read as
                  validate reads them, on the same mocks; the plugins as for validate, their steps run and a mock stands
                  in for their schemes
              lock <dir> [--deps <dir>]
                  write <dir>/package.lock pinning each dependency package.yaml declares to its candidate's repository
                  (the folder's name), its HEAD commit and that commit's content digest: candidates are the folders of
                  --deps, else of the package folder's parent, whose package.yaml loads (the package's own excluded),
                  matched by name and version; each must be the root of a git working tree whose files are its HEAD's;
                  validate and test read each pinned commit from the same folders; print one line per entry
              migrate <dir> --config <dir> [--systems <file>] [--plugins <dir>]
                  move the package in <dir> from endpoint files to systems and connections: rewrite in place each flow
                  of schemaVersion 1 and its tests at schemaVersion 2, keeping every comment (a flow whose send step
                  chooses its receiver by a prop is kept as it is, and named); write into the folder of --config, which
                  must not exist or be empty, the configuration's import files: base/ for the endpoints' config, and a
                  folder for each environment an endpoint's override names, the override laid over it; in each, a system
                  and its connection for each endpoint a flow sends through or polls, named after the endpoint, its
                  instance name left to enter; secrets stay secret:// references; the YAML map of --systems gives an
                  endpoint's system its key and name (endpoint: { key: acme/erp, name: ACME ERP }); deletes nothing;
                  a problem writes nothing; the adapters are a node's and the plugins', as for validate
              deploy <repository> <commit|ref> (--expect <commit|none|any> | --check [--expect <state>]) [--admin <url>]
                  ask the node at <url>/admin/deploy to deploy that commit of the package repository <repository>, which
                  it reads under its RAIL8_GIT_BASE (a ref such as HEAD or main in dev and ci only), over the state
                  --expect names: the commit the pool records for the package, none when it records none, or any to
                  replace whatever it records; another state is refused (412) and nothing changes; with --check it
                  answers what the deploy would do, the state it replaces as replaces, and changes nothing (url:
                  --admin, else $RAIL8_ADMIN, else http://localhost:8081; plain http:// only to localhost, 127.0.0.0/8
                  or ::1 unless $RAIL8_ADMIN_TLS=off; https:// trusts the system's certificates, or those of the PEM
                  file $RAIL8_ADMIN_CA only; bearer token: $RAIL8_TOKEN, else a shared token in $RAIL8_ADMIN_TOKEN;
                  never a value of the emergency key's form, rail8k_...)
              undeploy <package> --expect <commit|any> [--admin <url>]
                  ask the node at <url>/admin/packages/<package> to undeploy the package, over the state --expect
                  names: the commit the pool records for the package, or any to undeploy whatever it records; another
                  state is refused (412) and nothing changes (url and bearer token as for deploy)
              config get connection|party|system <key> [--admin <url>]
              config list connection|party|system [--prefix <p>] [--admin <url>]
              config export <dir> [--kind connection|party|system] [--prefix <p>] [--admin <url>]
              config import <dir> [--kind connection|party|system] [--prefix <p>] (--check | --expect <sha256> [--note <text>]) [--admin <url>]
              config consent connection <key> --expect <etag> --digest <sha256> [--admin <url>]
              config activate connection|system <key> --expect <etag> [--confirm <digest>] [--note <text>] [--admin <url>]
              config stop|start <key> --expect <run> [--admin <url>]
              config mocks allow|refuse --expect true|false [--confirm <digest>] [--admin <url>]
                  the configuration of the node's environment at <url>/admin/config: read one object; list a kind, one
                  line per object, name (key) and a system's party; export
                  what is in force into <dir>, one YAML file per object, no secret's value; import the .yaml files of <dir>
                  in the scope as drafts, first as a dry run (--check) whose expect the write then gives, all or none, at
                  most 1,000 files and 4 MiB a call; consent to a draft, activate it, stop or start a connection, or allow
                  or refuse mocks, each given the state the node answered (url and bearer token as for deploy); prints the
                  node's answer
              user add <name> [--role <role>] [--admin <url>]
                  ask the node at <url>/admin/users to create the person <name> with the role (none without --role) and
                  print the first password it answers, once; the person chooses a password of their own at the first login
                  (url as for deploy; bearer token: $RAIL8_ADMIN_TOKEN only, the emergency key)
              bootstrap --admin <name> --deploy-account <name> --token-file <path> [--role <role>]...
                  make the first users of a stack that starts itself: create the administrator <name> with the emergency
                  key, log in with the first password, set a new generated password and print it, once; in that session
                  create the technical account with the developer role and each --role (operator, message-bodies,
                  secret-administrator, connection-administrator, party-administrator) and write its token to <path>,
                  then log out
                  (url: $RAIL8_ADMIN, else http://localhost:8081, otherwise as for deploy; bearer token of the first
                  step: $RAIL8_ADMIN_TOKEN only, the emergency key)
              key new
                  print a new emergency key, rail8k_ and 43 base64url characters, for the node's RAIL8_ADMIN_TOKEN while the
                  first administrator is made or administrators are locked out; unset it on the node afterwards
              new-adapter <dir> --scheme <scheme> [--package <package>] [--language java|kotlin|groovy]
                  write the skeleton of a new adapter into <dir>, which must not exist or be empty, as a git repository
                  with one commit: its Maven build, the adapter of type <scheme> with its description and forms, the
                  contract tests of the adapter and of its mock, its own tests, and a package that uses it; it builds and passes
                  the contract suite as written, over HTTP, the protocol to replace (scheme: a lower-case letter, then
                  lower-case letters and digits, not a scheme the node has; package: --package, else com.example.<scheme>;
                  language: --language, else java)
              help
                  print this text, with the command each module brings
              <module> [arguments]
                  run the command that the module of that name brings; help lists them
            """;

    /** The last line of the usage. */
    static final String EXIT_CODES = "exit codes: 0 done, 1 problems / a failed case / refused / unreachable, 2 usage / plugins refused\n";

    /** The CLI's own usage, printed after a usage error. */
    static final String USAGE = COMMANDS + EXIT_CODES;

    /** How far {@code rail8 help} indents a line after a command's first. */
    private static final String INDENT = "      ";

    private Cli() {}

    /** Runs {@link #run} on the process's arguments, environment and streams and exits with its code. */
    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }

    /** Runs {@link #run(String[], Map, PrintStream, PrintStream, ClassLoader, Clock)} over the CLI's own modules and the system clock. */
    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        return run(args, env, out, err, Cli.class.getClassLoader(), Clock.systemUTC());
    }

    /**
     * Runs the command {@code args} names, on a virtual thread of its own (the node's deploy code blocks on Vert.x futures), and
     * returns its exit code; never exits the JVM.
     *
     * @param env     the environment the command reads: deploy, undeploy, config, user and bootstrap {@code RAIL8_ADMIN}, {@code RAIL8_TOKEN} (deploy, undeploy, config),
     *                {@code RAIL8_ADMIN_TOKEN},
     *                {@code RAIL8_ADMIN_TLS} and {@code RAIL8_ADMIN_CA}, validate and test {@code RAIL8_PLUGINS}; a module's command is
     *                given all of it
     * @param modules the class loader whose service files name the modules: the CLI's own, which are a node's
     * @param clock   the clock a module's command is given
     */
    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err, ClassLoader modules, Clock clock) {
        return CompletableFuture.supplyAsync(() -> command(args, env, out, err, modules, clock), task -> Thread.ofVirtual().name("rail8").start(task))
                .join();
    }

    private static int command(String[] args, Map<String, String> env, PrintStream out, PrintStream err, ClassLoader modules, Clock clock) {
        try {
            String command = args.length == 0 ? "" : args[0];
            return switch (command) {
                case "validate" -> {
                    Options options = options("validate", args, Set.of("--env", "--deps", "--plugins"));
                    yield withPlugins(modules, options, env, plugins -> Validate.run(options, plugins, out));
                }
                case "deploy" -> Deploy.run(Deploy.arguments(args), env, out, err);
                case "undeploy" -> Undeploy.run(Undeploy.arguments(args), env, out, err);
                case "config" -> Config.run(args, env, out, err);
                case "user" -> Users.user(args, env, out, err);
                case "bootstrap" -> Bootstrap.run(Bootstrap.arguments(args), env, out, err);
                case "key" -> Users.key(args, out);
                case "help" -> help(modules, out, err);
                case "test" -> {
                    Options options = options("test", args, Set.of("--deps", "--plugins"));
                    yield withPlugins(modules, options, env, plugins -> FlowTests.run(options, plugins, out));
                }
                case "lock" -> Lock.run(options("lock", args, Set.of("--deps")), out);
                case "migrate" -> {
                    Options options = options("migrate", args, Set.of("--config", "--systems", "--plugins"));
                    Path config = Migrate.config(options);
                    yield withPlugins(modules, options, env, plugins -> Migrate.run(options, config, plugins, out));
                }
                case "new-adapter" -> {
                    Options options = parse("new-adapter", args, Set.of("--scheme", "--package", "--language"));
                    if (options.dir() == null) throw new Usage("new-adapter: the adapter directory is missing");
                    yield NewAdapter.run(options, modules, out);
                }
                case "" -> throw new Usage("no command");
                default -> moduleCommand(command, args, env, out, err, modules, clock);
            };
        } catch (Usage wrong) {
            err.println("rail8: " + wrong.getMessage());
            if (wrong.printsUsage) err.print(USAGE);
            return 2;
        } catch (Refused refused) {
            err.println("rail8: plugins refused: " + oneLine(refused.getMessage()));
            return 2;
        } catch (IOException | UncheckedIOException failed) {
            err.println("rail8: " + oneLine(failed.toString()));
            return 1;
        }
    }

    /** A command that runs over a node's modules and plugins. */
    @FunctionalInterface
    private interface OverPlugins {
        int run(Plugins plugins) throws IOException;
    }

    /**
     * Runs {@code command} over the modules {@code modules} names and the plugins of {@code --plugins}, else of
     * {@code RAIL8_PLUGINS} in {@code env}, else none ({@link Plugins#load}), and closes the plugins after it. It reads no
     * setting, so every module and plugin has its settings' fallbacks.
     *
     * @throws Refused modules or plugins, or what they bring, that a node would refuse; nothing run
     */
    private static int withPlugins(ClassLoader modules, Options options, Map<String, String> env, OverPlugins command) throws IOException {
        Optional<Path> dir = options.value("--plugins").map(Path::of).or(() -> Plugins.dir(env));
        try (Plugins plugins = plugins(modules, dir)) {
            return command.run(plugins);
        }
    }

    /**
     * {@code rail8 help}: the CLI's own commands, then the command each module of {@code modules} brings, in name order, then
     * the exit codes; 0. When a node would refuse the modules: the CLI's own usage on {@code out}, the refusal on {@code err}, 2.
     * It loads no plugin of {@code RAIL8_PLUGINS}.
     */
    private static int help(ClassLoader modules, PrintStream out, PrintStream err) {
        SequencedMap<String, String> commands;
        try (Plugins loaded = plugins(modules, Optional.empty())) {
            commands = loaded.commands();
        } catch (Refused refused) {
            out.print(USAGE);
            err.println("rail8: plugins refused: " + oneLine(refused.getMessage()));
            return 2;
        }
        out.print(COMMANDS);
        commands.forEach((name, usage) -> out.print(usage("  " + name, usage)));
        out.print(EXIT_CODES);
        return 0;
    }

    /**
     * {@code rail8 <name> [arguments]}: the command the module {@code name} of {@code modules} brings, run once on this thread
     * with the arguments after the name, all of {@code env} and {@code clock}. It loads no plugin of {@code RAIL8_PLUGINS} and
     * reads no setting for the load. What the command returns, 0, 1 or 2, is the exit code, and after a 2 its usage follows on
     * {@code err}. Any other return, and what it throws, is one line on {@code err} and 1.
     *
     * @throws Usage   no module of that name, or one that brings no command
     * @throws Refused modules a node would refuse
     */
    private static int moduleCommand(String name, String[] args, Map<String, String> env, PrintStream out, PrintStream err, ClassLoader modules,
                                     Clock clock) {
        try (Plugins loaded = plugins(modules, Optional.empty())) {
            Optional<Plugins.Listed> module = loaded.list().stream().filter(l -> l.name().equals(name)).findFirst();
            if (module.isEmpty()) throw new Usage("unknown command '" + name + "'");
            if (!module.get().command()) throw new Usage("module " + name + " brings no command");
            CommandContext context = new CommandContext(List.of(args).subList(1, args.length), env, out, err, clock);
            int code;
            try {
                code = loaded.run(name, context);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                err.println("rail8: " + name + ": " + oneLine(interrupted.toString()));
                return 1;
            } catch (IOException | RuntimeException | ServiceConfigurationError | LinkageError failed) {
                err.println("rail8: " + name + ": " + oneLine(failed.toString()));
                return 1;
            }
            if (code == 2) err.print(usage("usage: rail8 " + name, loaded.commands().get(name)));
            if (code < 0 || code > 2) {
                err.println("rail8: " + name + ": returned " + code);
                return 1;
            }
            return code;
        }
    }

    /**
     * {@code head}, then line 1 of {@code usage} after a space unless it is empty, then each other line of it indented by six
     * spaces; every line ends with a line break and has no trailing space.
     */
    static String usage(String head, String usage) {
        List<String> lines = List.of(usage.split("\n", -1));
        StringBuilder text = new StringBuilder(head);
        if (!lines.getFirst().isEmpty()) text.append(' ').append(lines.getFirst());
        text.append('\n');
        lines.subList(1, lines.size()).forEach(line -> text.append((INDENT + line).stripTrailing()).append('\n'));
        return text.toString();
    }

    /**
     * The modules {@code modules} names, which are a node's in the CLI, and the plugins of {@code dir}, none when it is empty;
     * each with the fallbacks of its settings, as the CLI reads none.
     *
     * @throws Refused modules or plugins a node would refuse
     */
    static Plugins plugins(ClassLoader modules, Optional<Path> dir) {
        try {
            return Plugins.load(modules, dir, Map.of());
        } catch (IllegalArgumentException refused) {
            throw new Refused(refused.getMessage());
        }
    }

    /**
     * Ends the adapters {@code plugins} began over {@code vertx}, waiting at most {@link Main#ADAPTERS_END} as a stopping node
     * does, then closes {@code vertx}: an adapter's end may still use it.
     */
    static void close(Vertx vertx, Plugins plugins) {
        try {
            plugins.end(new VertxTimer(vertx), Main.ADAPTERS_END).await();
        } finally {
            vertx.close().await();
        }
    }

    /** Modules or plugins a node would refuse: one line on stderr, exit 2, nothing done. */
    static final class Refused extends RuntimeException {
        Refused(String message) {
            super(message, null, false, false);
        }
    }

    /** A usage error: exit 2, nothing done; printed with the usage unless the arguments are right and a directory they name is missing. */
    static final class Usage extends RuntimeException {
        final boolean printsUsage;

        Usage(String message) {
            this(message, true);
        }

        private Usage(String message, boolean printsUsage) {
            super(message, null, false, false);
            this.printsUsage = printsUsage;
        }

        /** A directory the arguments name is missing: printed without the usage, which the arguments follow. */
        static Usage missing(String message) {
            return new Usage(message, false);
        }
    }

    /**
     * A command's arguments: one directory, and each option at most once with a value that is not blank. From {@link #options}
     * the directory is a package directory that exists, and {@code --deps} and {@code --plugins} name a directory.
     *
     * @param dir the directory; null from {@link #parse} when none was given
     * @param values the options given, by name ({@code --env}, ...)
     */
    record Options(Path dir, Map<String, String> values) {
        Optional<String> value(String option) {
            return Optional.ofNullable(values.get(option));
        }
    }

    /** The arguments of {@code command} after its name ({@code args[0]}), each option one of {@code allowed}; a {@link Usage} otherwise. */
    static Options options(String command, String[] args, Set<String> allowed) {
        Options options = parse(command, args, allowed);
        Path dir = options.dir();
        if (dir == null) throw new Usage(command + ": the package directory is missing");
        if (!Files.isDirectory(dir)) throw Usage.missing(command + ": no package directory at " + dir);
        for (String option : List.of("--deps", "--plugins")) {
            String value = options.values().get(option);
            if (value != null && !Files.isDirectory(Path.of(value))) throw Usage.missing(command + ": " + option + " names no directory: " + value);
        }
        return options;
    }

    /**
     * The arguments of {@code command} after its name ({@code args[0]}): at most one directory, null when none is given, and each
     * option one of {@code allowed}, at most once, with a value that is not blank; a {@link Usage} otherwise.
     */
    static Options parse(String command, String[] args, Set<String> allowed) {
        Path dir = null;
        Map<String, String> values = new HashMap<>();
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if (arg.startsWith("--")) {
                if (!allowed.contains(arg)) throw new Usage(command + ": unknown option " + arg);
                if (i + 1 == args.length || args[i + 1].isBlank()) throw new Usage(command + ": " + arg + " needs a value");
                if (values.putIfAbsent(arg, args[++i]) != null) throw new Usage(command + ": " + arg + " is given twice");
            } else if (dir == null) {
                dir = Path.of(arg);
            } else {
                throw new Usage(command + ": one directory, not also '" + arg + "'");
            }
        }
        return new Options(dir, Map.copyOf(values));
    }

    /** {@code text} on one line: a parser's multi-line message makes one output line. */
    static String oneLine(String text) {
        return String.valueOf(text).replaceAll("\\s*\\R\\s*", " ");
    }
}
