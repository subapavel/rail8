package dev.rail8.xslt;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code fn:serialize} over the case table: every output method and parameter, both forms of the parameters and their
 * errors. Each row's output is Saxon-HE's but where the row says why the engine differs.
 */
class SerializeCasesTest {

    private static final Engine ENGINE = new Engine(new Host(InstantSource.system(), ZoneOffset.UTC, Diagnostics.discard()),
            Limits.defaults());
    private static final Map<String, String> NAMESPACES = Map.of(
            "map", "http://www.w3.org/2005/xpath-functions/map",
            "math", "http://www.w3.org/2005/xpath-functions/math",
            "array", "http://www.w3.org/2005/xpath-functions/array");

    /** A row of the table. */
    record Case(String document, String expression, String expected, String deviation) {
        @Override public String toString() { return expression; }
    }

    /** The rows of the case table. */
    static List<Case> cases() throws IOException {
        List<Case> out = new ArrayList<>();
        try (InputStream in = SerializeCasesTest.class.getResourceAsStream("/dev/rail8/xslt/ser/cases.tsv")) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] f = line.split("\t", -1);
                out.add(new Case(f[0], f[1], unescape(f[2]), f.length > 3 ? f[3] : ""));
            }
        }
        return out;
    }

    /** The table's escapes undone: {@code \n \r \t \" \\ \}{@code uXXXX}. */
    static String unescape(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\') {
                b.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'n' -> b.append('\n');
                case 'r' -> b.append('\r');
                case 't' -> b.append('\t');
                case 'u' -> {
                    b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                    i += 4;
                }
                default -> b.append(n);
            }
        }
        return b.toString();
    }

    static Stream<Arguments> rows() throws IOException {
        return cases().stream().map(Arguments::of);
    }

    @ParameterizedTest
    @MethodSource("rows")
    void eachCaseGivesItsOutputOrError(Case c) {
        assertThat(run(c.document(), c.expression())).isEqualTo(c.expected());
    }

    /** The output of {@code expression} run on {@code document}, or {@code ERROR <code>}. */
    static String run(String document, String expression) {
        try {
            Program p = ENGINE.compile(Source.xpath(expression, NAMESPACES, Files.none(), Options.defaults()));
            byte[] b = document.getBytes(StandardCharsets.UTF_8);
            Input in = document.isEmpty() ? Input.absent() : Input.of(() -> new ByteArrayInputStream(b), b.length, b.length);
            return String.join("", p.run(in, Want.strings(10), Bindings.none()));
        } catch (XmlError e) {
            return "ERROR " + e.code().getLocalPart();
        }
    }
}
