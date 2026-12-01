package dev.rail8.steps.xslt;

import dev.rail8.api.StepResources;
import io.vertx.core.buffer.Buffer;
import net.sf.saxon.trans.XPathException;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * One compilation of a flow's code on the calling thread: a stylesheet with every module it includes or imports and
 * every entity they name, or an expression, which reads nothing. It is the only place a module or an entity is read:
 * {@link #read} turns a request into a file of the flow's package or of a dependency, confined by
 * {@link StepResources#resolve} as the build always confined it, reads its bytes and hands them on under the file's
 * spelling. The processor is told no path of the node.
 *
 * <p>A file's spelling is its place in its holder, in a URI of Rail8's own: {@code rail8:///flows/enrich.xsl} for a
 * file of the package, {@code rail8://common/xslt/lib.xsl} for a file of the dependency {@code common}. It is made from
 * the file {@link StepResources} answered, never from the text of a reference or of a base.
 */
final class BuildScope extends Refusals.Scope {

    /** The scheme of a spelling. */
    static final String SCHEME = "rail8";

    private final StepResources resources;
    /** The spelling of the principal module; {@code null} for an expression. */
    private final String principal;
    /** Every module and entity read in this compilation, by spelling. */
    private final Map<String, Path> files = new HashMap<>();
    /** The modules being parsed on this thread, the innermost first. */
    private final Deque<String> parsing = new ArrayDeque<>();
    private final CompiledFiles.Recorder reads;

    /** A compilation of a stylesheet whose principal module is {@code file}, read as {@code bytes}. */
    BuildScope(StepResources resources, Path file, byte[] bytes) {
        this.resources = resources;
        this.principal = spelling(file, resources);
        this.reads = new CompiledFiles.Recorder(principal, resources.hasher().hashOf(Buffer.buffer(bytes)));
        files.put(principal, file);
    }

    /** A compilation of an expression. */
    BuildScope(StepResources resources) {
        this.resources = resources;
        this.principal = null;
        this.reads = null;
    }

    String principal() { return principal; }

    /** What this compilation read, in the order it read it. */
    CompiledFiles.Recorder reads() { return reads; }

    /** A module or an entity read: its spelling and its bytes. */
    record Read(String spelling, byte[] bytes) { }

    /**
     * The file {@code reference}, as written, names from the module or entity {@code asking}, read. Refused when
     * {@code asking} is not the spelling of a file this compilation read (a base that {@code xml:base} changed, say),
     * when the reference is written in Rail8's own scheme, and when {@link StepResources#resolve} refuses it; a refused
     * request is recorded, never reported as read.
     *
     * @throws XPathException the refusal, in its fixed sentence; or, for a file of the package that cannot be read, a text
     *                        naming it by its spelling
     */
    Read read(String asking, String reference) throws XPathException {
        Path base = asking == null ? null : files.get(asking);
        if (base == null || reference == null || reference.strip().toLowerCase(Locale.ROOT).startsWith(SCHEME + ":")) {
            throw Refusals.refuse(Refusals.Kind.READ);
        }
        Path file;
        try {
            file = resources.resolve(base.toUri().toString(), reference);
        } catch (IllegalArgumentException outside) {
            throw Refusals.refuse(Refusals.Kind.READ);
        }
        String spelling = spelling(file, resources);
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException x) {
            throw new XPathException(spelling + " cannot be read");
        }
        files.put(spelling, file);
        reads.read(asking, reference, spelling, resources.hasher().hashOf(Buffer.buffer(bytes)));
        return new Read(spelling, bytes);
    }

    /** The module {@code spelling} is being parsed on this thread until {@link #parsed}. */
    void parsing(String spelling) { parsing.push(spelling); }

    void parsed() { parsing.pop(); }

    /** The module a refusal is placed in: the one named when this compilation read it, else the one being parsed, else the principal. */
    @Override
    String module(String named) {
        if (named != null && files.containsKey(named)) return named;
        String inner = parsing.peek();
        return inner != null ? inner : principal;
    }

    /**
     * The spelling of {@code file}, which {@code resources} answered: in the holder whose folder holds it, the package or
     * a dependency. When several folders hold it, the innermost decides; of equal folders the package, then the first
     * dependency by name.
     *
     * @throws IllegalArgumentException when no holder holds it
     */
    static String spelling(Path file, StepResources resources) {
        String holder = null;
        Path folder = resources.baseDir().toAbsolutePath().normalize();
        if (file.startsWith(folder)) holder = "";
        for (Map.Entry<String, Path> dependency : new TreeMap<>(resources.dependencies()).entrySet()) {
            Path root = dependency.getValue().toAbsolutePath().normalize();
            if (file.startsWith(root) && (holder == null || root.getNameCount() > folder.getNameCount())) {
                holder = dependency.getKey();
                folder = root;
            }
        }
        if (holder == null) throw new IllegalArgumentException("a file outside the package and its dependencies has no spelling");
        return spelling(holder, folder.relativize(file));
    }

    private static String spelling(String holder, Path inside) {
        StringBuilder path = new StringBuilder();
        for (Path name : inside) path.append('/').append(name);
        try {
            return SCHEME + "://" + holder + new URI(null, null, path.toString(), null).getRawPath();
        } catch (URISyntaxException x) {
            throw new IllegalArgumentException("a file whose name makes no URI path has no spelling", x);
        }
    }
}
