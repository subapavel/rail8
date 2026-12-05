package dev.rail8.cli;

import dev.rail8.api.Component;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.runtime.git.FirstCommit;
import dev.rail8.runtime.plugin.Plugins;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Vertx;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.lang.model.SourceVersion;

/**
 * {@code rail8 new-adapter <dir> --scheme <scheme> [--package <package>] [--language java|kotlin|groovy]}: writes the skeleton of
 * a new adapter into {@code <dir>}, which must not exist or be empty. The skeleton is the sample adapter, the webhook adapter, in
 * the language of {@code --language}, else Java, under the new names:
 * its Maven build, the adapter with its description, forms and their translations, the service file that names it, the
 * contract tests of the adapter and of its mock, the adapter's own tests, the recorded connection form, and a package that uses it ({@code package/}). It
 * builds and passes the contract suite as written; its HTTP code is what the developer replaces with their protocol. {@code <dir>} is made a git
 * repository on {@code main} whose first commit holds every file written, with a {@code .gitattributes} of {@code * -text}, so git
 * keeps every file's bytes as written, and a {@code .gitignore} of the build's {@code target/}: a node deploys its package from
 * a commit ({@code RAIL8_GIT_PATH=package}). The commit's author is the user's git identity, as git reads it.
 *
 * <p>The scheme is a lower-case letter, then lower-case letters and digits, at most {@value #SCHEME_MAX} characters, not a Java
 * keyword, not {@code rail8} (the skeleton's HTTP prefix is {@code /<scheme>}, and {@code /rail8} is the platform's), not
 * {@code step} (the text keys of the steps start with it), and not the
 * scheme of an adapter or component the node ships or of the platform's mock. The class names start with the scheme,
 * its first letter upper-cased ({@code acme}: {@code AcmeAdapter}, {@code AcmeAdapterTest}). The package, also the Maven group,
 * is {@code --package}, else {@code com.example.<scheme>}. The Java sample has tests of its own besides the contract tests; the
 * Kotlin and Groovy samples have the contract tests, and their jar carries their language's runtime, which the node does not
 * have. A wrong scheme, package, language or directory is a usage error, exit 2, nothing written; done, it prints what it wrote
 * and the next commands, exit 0.
 */
final class NewAdapter {

    /** Where the sample adapter's files are on the class path, by language: the build copies them there. */
    static final Map<String, String> TEMPLATES = Map.of(
            "java", "/adapter-template",
            "kotlin", "/adapter-template-kotlin",
            "groovy", "/adapter-template-groovy");
    /**
     * The keywords of each language that a package name may not hold beside Java's, which {@link SourceVersion#isName} refuses:
     * Kotlin's hard keywords and Groovy's reserved words.
     */
    private static final Map<String, Set<String>> KEYWORDS = Map.of(
            "java", Set.of(),
            "kotlin", Set.of("as", "fun", "in", "is", "object", "typealias", "typeof", "val", "var", "when"),
            "groovy", Set.of("as", "def", "in", "trait", "var"));
    /** The longest scheme taken. */
    static final int SCHEME_MAX = 32;
    /** The longest Java package taken. */
    static final int PACKAGE_MAX = 200;

    private static final Pattern SCHEME = Pattern.compile("[a-z][a-z0-9]*");
    /** The scheme no adapter takes: the text keys of the steps start with it. */
    private static final String STEPS = "step";
    /** The sample's names, longest first: each is replaced in one pass, so a new name that contains an old one stays as given. */
    private static final Pattern NAMES = Pattern.compile("dev\\.rail8\\.examples\\.webhook|dev/rail8/examples/webhook|dev\\.rail8\\.examples|Webhook|webhook");
    /** The files of the adapter's repository beside the template's, by path: git keeps the bytes as written, and leaves the build's output out. */
    private static final Map<String, String> REPOSITORY_FILES = Map.of(".gitattributes", "* -text\n", ".gitignore", "target/\n");

    private NewAdapter() {}

    /** Writes the adapter; {@code modules} is the class loader whose service files name the node's modules, the CLI's own. */
    static int run(Cli.Options options, ClassLoader modules, PrintStream out) throws IOException {
        Path dir = options.dir();
        String scheme = options.value("--scheme").orElseThrow(() -> new Cli.Usage("new-adapter: --scheme is missing"));
        checkScheme(scheme, modules);
        String language = options.value("--language").orElse("java");
        String template = TEMPLATES.get(language);
        if (template == null) throw new Cli.Usage("new-adapter: --language '" + language + "' is not one of " + new TreeSet<>(TEMPLATES.keySet()));
        String pkg = options.value("--package").orElse("com.example." + scheme);
        if (pkg.length() > PACKAGE_MAX || !SourceVersion.isName(pkg)
                || Stream.of(pkg.split("\\.")).anyMatch(KEYWORDS.get(language)::contains)) {
            throw new Cli.Usage("new-adapter: --package '" + pkg + "' is not a " + language + " package name of at most " + PACKAGE_MAX + " characters");
        }
        if (Files.exists(dir) && !emptyDirectory(dir)) throw new Cli.Usage("new-adapter: " + dir + " is not an empty directory");

        String name = Character.toUpperCase(scheme.charAt(0)) + scheme.substring(1);
        Map<String, String> names = Map.of(
                "dev.rail8.examples.webhook", pkg,
                "dev/rail8/examples/webhook", pkg.replace('.', '/'),
                "dev.rail8.examples", pkg,
                "Webhook", name,
                "webhook", scheme);
        List<String> written = new ArrayList<>(copy(template, names, dir));
        for (Map.Entry<String, String> file : REPOSITORY_FILES.entrySet()) {
            Files.writeString(dir.resolve(file.getKey()), file.getValue(), StandardCharsets.UTF_8);
            written.add(file.getKey());
        }
        written.sort(null);
        String commit = FirstCommit.write(dir, "The adapter as rail8 new-adapter wrote it\n");
        out.println("wrote the adapter '" + scheme + "' in " + language + " (package " + pkg + ") into " + dir + ", a git repository with the first commit " + commit + ":");
        written.forEach(file -> out.println("  " + file));
        out.println("next: mvn -f " + dir.resolve("pom.xml") + " verify   # its build and contract tests");
        out.println("      bin/run-adapter " + dir + "   # a node with the adapter, and the UI");
        return 0;
    }

    /**
     * Refuses a scheme that is not a lower-case name, is a Java keyword, would make the skeleton's HTTP prefix ({@code /<scheme>})
     * the one the platform keeps for itself, or is held by a shipped component or the mock.
     */
    private static void checkScheme(String scheme, ClassLoader modules) {
        if (scheme.length() > SCHEME_MAX || !SCHEME.matcher(scheme).matches() || SourceVersion.isKeyword(scheme)) {
            throw new Cli.Usage("new-adapter: --scheme '" + scheme + "' is not a lower-case letter followed by lower-case letters and digits, "
                    + "at most " + SCHEME_MAX + " characters and no Java keyword");
        }
        if (("/" + scheme).equals(HttpIngress.RESERVED_PREFIX)) {
            throw new Cli.Usage("new-adapter: the scheme '" + scheme + "' is taken: its HTTP prefix " + HttpIngress.RESERVED_PREFIX
                    + " is kept for the platform itself");
        }
        if (STEPS.equals(scheme)) throw new Cli.Usage("new-adapter: the scheme '" + scheme + "' is taken: the texts of the steps are keyed under it");
        Set<String> taken = shippedSchemes(modules);
        if (taken.contains(scheme)) throw new Cli.Usage("new-adapter: the scheme '" + scheme + "' is taken: the node has " + taken);
    }

    /**
     * The schemes a node has without a plugin: its modules' components, built over a Vert.x of the run's own and fakes (building
     * opens nothing), and the platform's mock.
     */
    static Set<String> shippedSchemes(ClassLoader modules) {
        FakeRuntime rt = FakeRuntime.create();
        try (Plugins loaded = Cli.plugins(modules, Optional.empty())) {
            Vertx vertx = Vertx.vertx();
            try {
                List<Component> shipped = loaded.components(new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE));
                Set<String> schemes = shipped.stream().map(Component::scheme).collect(Collectors.toCollection(TreeSet::new));
                schemes.add("mock");
                return schemes;
            } finally {
                Cli.close(vertx, loaded);
            }
        }
    }

    private static boolean emptyDirectory(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return false;
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.findAny().isEmpty();
        }
    }

    /**
     * Copies every file of the template at {@code template} on the class path into {@code dir}, each path and text with the
     * sample's names replaced by {@code names}; returns the written paths relative to {@code dir}, sorted.
     */
    private static List<String> copy(String template, Map<String, String> names, Path dir) throws IOException {
        URL marker = NewAdapter.class.getResource(template + "/pom.xml");
        if (marker == null) throw new IOException("the adapter template is missing from the cli's class path at " + template);
        URI uri;
        try {
            uri = marker.toURI();
        } catch (URISyntaxException wrong) {
            throw new IOException("the adapter template's location " + marker + " is no URI", wrong);
        }
        if ("jar".equals(uri.getScheme())) {
            try (FileSystem jar = FileSystems.newFileSystem(uri, Map.of())) {
                return copy(jar.getPath(template), names, dir);
            }
        }
        return copy(Path.of(uri).getParent(), names, dir);
    }

    private static List<String> copy(Path template, Map<String, String> names, Path dir) throws IOException {
        List<Path> files;
        try (Stream<Path> walk = Files.walk(template)) {
            files = walk.filter(Files::isRegularFile).sorted().toList();
        }
        List<String> written = new ArrayList<>();
        for (Path file : files) {
            String relative = rename(template.relativize(file).toString().replace('\\', '/'), names);
            Path target = dir.resolve(relative);
            Files.createDirectories(target.getParent());
            Files.writeString(target, rename(Files.readString(file, StandardCharsets.UTF_8), names), StandardCharsets.UTF_8);
            written.add(relative);
        }
        return written;
    }

    /** {@code text} with each of the sample's names replaced by its new one, in one pass. */
    static String rename(String text, Map<String, String> names) {
        Matcher m = NAMES.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(names.get(m.group())));
        m.appendTail(out);
        return out.toString();
    }
}
