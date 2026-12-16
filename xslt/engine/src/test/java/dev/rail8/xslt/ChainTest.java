package dev.rail8.xslt;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every chain the XPath 3.1 grammar lets grow without parentheses, with 65 535 members, parses, compiles and runs on a
 * thread with a stack of 256 KiB: no part of the engine recurses over a chain's length.
 */
class ChainTest {

    private static final int MEMBERS = 65_535;
    private static final String DOCUMENT = "<a>x</a>";

    private static String chain(String first, String link, String member) {
        StringBuilder b = new StringBuilder(first);
        for (int i = 1; i < MEMBERS; i++) b.append(link).append(member);
        return b.toString();
    }

    static Stream<Arguments> chains() {
        return Stream.of(
                Arguments.of("additive", chain("1", " + ", "1"), "65535"),
                Arguments.of("subtractive", chain("65535", " - ", "1"), "1"),
                Arguments.of("multiplicative", chain("1", " * ", "1"), "1"),
                Arguments.of("path", chain("self::node()", "/", "self::node()"), "x"),
                Arguments.of("descendant path", "count(" + chain(".", "//", "self::node()") + ")", "3"),
                Arguments.of("simple map", chain("1", " ! ", "abs(.)"), "1"),
                Arguments.of("arrow", chain("-1", " => ", "abs()"), "1"),
                Arguments.of("comma", "count((" + chain("1", ", ", "1") + "))", "65535"),
                Arguments.of("or", chain("false()", " or ", "false()") + " or true()", "true"),
                Arguments.of("and", chain("true()", " and ", "true()"), "true"),
                Arguments.of("string concatenation", "string-length(" + chain("'a'", " || ", "'a'") + ")", "65535"),
                Arguments.of("union", "count(" + chain(".", " | ", ".") + ")", "1"),
                Arguments.of("intersect", "count(" + chain(".", " intersect ", ".") + ")", "1"),
                Arguments.of("except", "count(" + chain("(., *)", " except ", "()") + ")", "2"),
                Arguments.of("filter predicates", chain("(1, 2)", "", "[1]"), "1"),
                Arguments.of("step predicates", "name(" + chain("child::a", "", "[1]") + ")", "a"),
                Arguments.of("dynamic calls", "let $id := function($f) { $f } return count($id" + chain("", "", "($id)") + ")", "1"),
                Arguments.of("lookups", "count(()" + chain("", "", "?a") + ")", "0"),
                Arguments.of("signs", "-".repeat(MEMBERS) + "1", "-1"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("chains")
    void aChainOf65535MembersRunsOnASmallStack(String shape, String text, String expected) throws InterruptedException {
        AtomicReference<Object> result = new AtomicReference<>();
        Thread t = new Thread(null, () -> {
            try {
                Engine engine = new Engine(Host.sandboxed(), Limits.defaults());
                Program p = engine.compile(Source.xpath(text, Map.of(), Files.none(), Options.defaults()));
                byte[] doc = DOCUMENT.getBytes(StandardCharsets.UTF_8);
                result.set(p.run(Input.of(() -> new ByteArrayInputStream(doc), doc.length, doc.length), Want.strings(1),
                        Bindings.none()));
            } catch (Throwable e) {
                result.set(e);
            }
        }, "chain", 256 << 10);
        t.start();
        t.join();
        assertThat(result.get()).isEqualTo(List.of(expected));
    }
}
