package dev.rail8.api;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-05 done-when: every public type of the api carries {@code @since} (public types are expensive to
 * reverse) — top-level types and the nested ones that are public or, inside an interface, implicitly so.
 */
class PublicTypesHaveSinceTest {

    static final Pattern TOP_LEVEL = Pattern.compile("^public (final |sealed |abstract )*(class|interface|record|enum) (\\w+)", Pattern.MULTILINE);
    /** Indented member types: {@code public …} anywhere, or any member type of an interface (implicitly public). */
    static final Pattern NESTED = Pattern.compile("^[ \\t]+((public |static |final |sealed |abstract )*)(class|interface|record|enum) (\\w+)", Pattern.MULTILINE);

    record Found(String name, int publicCount, List<String> missing) {}

    static Found scan(String text) {
        List<String> missing = new ArrayList<>();
        int count = 0;
        var top = TOP_LEVEL.matcher(text);
        if (!top.find()) return new Found(null, 0, missing);
        count++;
        if (!sinceBefore(text, top.start())) missing.add(top.group(3));
        boolean topIsInterface = top.group(2).equals("interface");
        var nested = NESTED.matcher(text);
        while (nested.find()) {
            boolean isPublic = nested.group(1).contains("public ") || topIsInterface;
            if (!isPublic) continue;
            count++;
            if (!sinceBefore(text, nested.start())) missing.add(top.group(3) + "." + nested.group(4));
        }
        return new Found(top.group(3), count, missing);
    }

    /** Only whitespace and annotations may sit between a type's own Javadoc block and its declaration. */
    private static final Pattern ANNOTATIONS_ONLY = Pattern.compile("(\\s|@\\w+(\\([^)]*\\))?)*");

    private static boolean sinceBefore(String text, int declarationStart) {
        String before = text.substring(0, declarationStart);
        int doc = before.lastIndexOf("/**");
        int end = before.lastIndexOf("*/");
        if (doc < 0 || end < doc) return false;
        boolean ownBlock = ANNOTATIONS_ONLY.matcher(before.substring(end + 2)).matches();
        return ownBlock && before.substring(doc, end).contains("@since");
    }

    @Test
    void scannerSeesNestedPublicTypesAndIgnoresPrivateOnes() {
        String src = """
                /** @since 0.1 */
                public interface Outer {
                    /** nested without since */
                    record Inner(int x) {}
                    /** @since 0.1 */
                    enum Kind { A }
                    @FunctionalInterface
                    interface Undocumented { void run(); }
                    /**
                     * @since 0.1
                     */
                    @Deprecated(since = "0.1")
                    record Annotated(int y) {}
                }
                """;
        Found f = scan(src);
        assertEquals(5, f.publicCount(), "Outer, Inner, Kind, Undocumented, Annotated");
        assertEquals(List.of("Outer.Inner", "Outer.Undocumented"), f.missing(),
                "a nested type without any Javadoc must not inherit the preceding member's block");
        assertEquals(List.of("Plain"), scan("public final class Plain {}").missing(), "no Javadoc at all");
        String cls = """
                /** @since 0.1 */
                public final class Holder {
                    private static final class Hidden {}
                    static final class PackagePrivate {}
                }
                """;
        assertEquals(1, scan(cls).publicCount(), "non-public member types are not api");
    }

    @Test
    void everyPublicTypeDeclaresSince() throws IOException {
        Path src = Path.of("src/main/java/dev/rail8/api");
        assertTrue(Files.isDirectory(src), "runs from the module directory: " + src.toAbsolutePath());
        List<String> missing = new ArrayList<>();
        int publicTypes = 0;
        try (Stream<Path> files = Files.walk(src)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java") && !p.endsWith("package-info.java")).toList()) {
                Found found = scan(Files.readString(f));
                publicTypes += found.publicCount();
                missing.addAll(found.missing());
            }
        }
        assertEquals(List.of(), missing, "public types without @since");
        assertEquals(113, publicTypes, "87 top-level + 26 nested public types, the API for custom code's Secret with its Kind, Credentials and KeyPair, Services, Cache and its Loader and Entry, "
                + "then the settings description's Direction, Tab, Field, Settings and its Problem, then the plugin's settings, then the node's HTTP port "
                + "(HttpIngress) and its Mount, then the admin service with its request and its reply, then the command of the command line and its "
                + "context, then an adapter's Connection, Inbound, Outbound and Call, and its Forms with their Reach, Choice and Escape, "
                + "then the entry of a caller: the CredentialKind an adapter reads, what was Presented with its Basic, ApiKey, Certificate, Bearer, "
                + "Nothing and Via, the Entry, and Refused with its Reason, then the adapter contract: Adapter, Receives, Sends, Description and its Builder, Exchange, Mode, Login, ReceiveSide, SendSide, Receive, the scopes AdapterScope, InputScope, ConnectionScope and MessageScope, Arrival, BodyNotTaken, Send, Use and Dispatch; "
                + "then the phrases: Phrase with its Quote, Ref, Phrased and PhrasedException; then the Label of a step's settings; then the RetryCondition a send side offers and its Met; update this number with every api change");
    }
}
