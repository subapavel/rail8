package dev.rail8.runtime.refusal;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FailureCodeTest {

    /** Lower-case words of letters and digits joined by single hyphens. */
    private static final String KEBAB = "[a-z0-9]+(-[a-z0-9]+)*";

    /**
     * How the core, the runtime and the api's own package name a platform phrase's code in their sources, each with what it becomes: the code as
     * written, or a reason a connection cannot serve, said as {@code cannot-serve-<code>}.
     */
    private static final Map<Pattern, String> SAID = Map.of(
            Pattern.compile("Phrase\\.platform\\(\"(" + KEBAB + ")\""), "",
            Pattern.compile("Reason\\.of\\(\"(" + KEBAB + ")\""), "cannot-serve-",
            Pattern.compile("\\bsaid\\(\"(" + KEBAB + ")\""), "",
            Pattern.compile("Unrouted\\.of\\(step, \"(" + KEBAB + ")\""), "");

    @Test
    void everyCodeIsKebabCase() {
        for (FailureCode code : FailureCode.values()) {
            assertTrue(code.code().matches(KEBAB), code.name() + " is " + code.code());
        }
    }

    @Test
    void noTwoFailuresShareACode() {
        List<String> codes = Arrays.stream(FailureCode.values()).map(FailureCode::code).toList();
        Set<String> seen = new HashSet<>();
        assertEquals(List.of(), codes.stream().filter(code -> !seen.add(code)).toList());
    }

    @Test
    void theCodesThePlatformSaysAreTheListedOnes() throws IOException {
        Set<String> said = new TreeSet<>();
        Path api = Path.of("../api/src/main/java/dev/rail8/api");   // the api's own package says platform phrases, its subpackages do not
        for (Path root : List.of(Path.of("../core/src/main/java"), Path.of("src/main/java"), api)) {
            assertTrue(Files.isDirectory(root), "fixture: the sources at " + root.toAbsolutePath());
            try (Stream<Path> files = root == api ? Files.list(root) : Files.walk(root)) {
                for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                    String source = Files.readString(file);
                    SAID.forEach((pattern, prefix) -> {
                        Matcher m = pattern.matcher(source);
                        while (m.find()) said.add(prefix + m.group(1));
                    });
                }
            }
        }
        assertFalse(said.isEmpty(), "fixture: the sources say codes");
        Set<String> listed = Arrays.stream(FailureCode.values()).map(FailureCode::code).collect(Collectors.toCollection(TreeSet::new));
        assertEquals(listed, said);
    }

    @Test
    void aCodeIsWrittenAsItsText() {
        assertEquals("send-fenced", FailureCode.SEND_FENCED.toString());
    }
}
