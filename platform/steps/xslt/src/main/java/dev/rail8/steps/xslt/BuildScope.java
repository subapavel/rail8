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
import java.util.regex.Pattern;

/**
 * One compilation of a flow's code on the calling thread: a stylesheet with every module it includes or imports and
 * every entity they name, or an expression, which reads nothing. It is the only place a module or an entity is read:
 * {@link #read} turns a request into a file of the flow's package or of a dependency, confined by
 * {@link StepResources#resolve}, reads its bytes and hands them on under the file's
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
    /** Each module reference read in this compilation, as its module wrote it, by the token the processor is given for it. */
    private final Map<String, String> references = new HashMap<>();

    /** Each shadow {@code _href} read in this compilation, as its module wrote it, by the token the processor is given for it. */
    private final Map<String, String> shadows = new HashMap<>();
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

    /** Keeps {@code reference}, as its module wrote it, under the token the processor is given for it. */
    void written(String token, String reference) { references.put(token, reference); }

    /** Keeps the shadow {@code _href} {@code shadow}, as its module wrote it, under the token the processor is given for it. */
    void shadow(String token, String shadow) { shadows.put(token, shadow); }

    /** The shadow {@code _href} kept under {@code token}, kept no longer, so that it is given once; {@code null} when there is none. */
    String shadowed(String token) { return shadows.remove(token); }

    /**
     * The module reference as its module wrote it, or as its shadow computed it, from the token the processor asks for;
     * {@code null} when nothing is kept under it.
     */
    String reference(String requested) {
        return requested == null ? null : references.get(requested);
    }

    /** What this compilation read, in the order it read it. */
    CompiledFiles.Recorder reads() { return reads; }

    /** A module or an entity read: its spelling and its bytes. */
    record Read(String spelling, byte[] bytes) { }

    /**
     * The file {@code reference}, as written, names from the module or entity {@code asking}, read. Refused when
     * {@code asking} is not the spelling of a file this compilation read (a base that {@code xml:base} changed, say),
     * when the reference is written in Rail8's own scheme, and when {@link StepResources#resolve} refuses it; a refused
     * request is recorded, never reported as read. The refusal of a relative reference names it as written
     * ({@link #written}) and why; that of an absolute one (a scheme, or a leading {@code /} or {@code \}) names its kind only.
     *
     * @throws XPathException the refusal; or, for a file of the package that cannot be read, a text naming it by its
     *                        spelling
     */
    Read read(String asking, String reference) throws XPathException {
        if (reference == null) throw Refusals.refuse(Refusals.Kind.READ);
        Path base = asking == null ? null : files.get(asking);
        if (base == null) throw refused(asking, reference, "its base is not a module this build read");
        if (reference.strip().toLowerCase(Locale.ROOT).startsWith(SCHEME + ":")) throw refused(asking, reference, "it is written in Rail8's own scheme");
        Path file;
        try {
            file = resources.resolve(base.toUri().toString(), reference);
        } catch (IllegalArgumentException outside) {
            throw refused(asking, reference, uri(reference) ? "it leaves " + holder(asking) : "it is not a URI");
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

    /**
     * Refuses the module reference {@code reference} that the module or entity {@code asking} writes, under
     * {@code base}, when {@code base} is not the spelling of {@code asking} itself as this compilation read it (a base
     * that {@code xml:base} changed, also to the spelling of another module, say); does nothing otherwise.
     */
    void under(String asking, String base, String reference) throws XPathException {
        if (base == null || !base.equals(asking) || !files.containsKey(base)) {
            throw refused(asking, reference, "its base is not a module this build read");
        }
    }

    /** A reference with a scheme (a drive letter included), or a leading {@code /} or {@code \}. */
    private static final Pattern ABSOLUTE = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*:|[/\\\\]");

    /** The most characters of a reference a refusal names. */
    static final int WRITTEN = 200;

    /**
     * {@code reference} as a refusal names it: in quotes, its first {@value #WRITTEN} characters followed by {@code …}
     * when it is longer, every control character as {@code ?}.
     */
    static String written(String reference) {
        int cut = reference.codePointCount(0, reference.length()) > WRITTEN ? reference.offsetByCodePoints(0, WRITTEN) : reference.length();
        StringBuilder text = new StringBuilder("'");
        reference.substring(0, cut).codePoints().forEach(c -> text.appendCodePoint(Character.isISOControl(c) ? '?' : c));
        return text.append(cut < reference.length() ? "\u2026'" : "'").toString();
    }

    /**
     * Records the refusal of {@code reference}, asked from the module {@code asking} names, and answers the exception that
     * carries it: a relative reference as written and {@code why}, an absolute one by its kind.
     */
    private static XPathException refused(String asking, String reference, String why) {
        String what = ABSOLUTE.matcher(reference.strip()).lookingAt() ? "an absolute reference was refused"
                : "the reference " + written(reference) + " was refused: " + why;
        Refusals.record(asking, what);
        return new XPathException(what);
    }

    private static boolean uri(String reference) {
        try {
            new URI(reference);
            return true;
        } catch (URISyntaxException x) {
            return false;
        }
    }

    /** The holder of the module {@code spelling}, in words: the package, or the dependency by its name. */
    private static String holder(String spelling) {
        int from = (SCHEME + "://").length();
        String name = spelling.substring(from, spelling.indexOf('/', from));
        return name.isEmpty() ? "the package" : "the dependency " + name;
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
