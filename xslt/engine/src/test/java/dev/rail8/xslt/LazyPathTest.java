package dev.rail8.xslt;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A path from the context item whose nodes are in document order without duplicates is read item by item, holding none:
 * reading its first item evaluates nothing past the first node, so the error at the second is never raised.
 */
class LazyPathTest {

    private static final Engine ENGINE = new Engine(new Host(InstantSource.fixed(Instant.parse("2026-01-01T00:00:00Z")),
            ZoneOffset.UTC, Diagnostics.discard()), Limits.defaults());
    private static final byte[] XML = "<r><a><b x='1'/><b x='2'/></a></r>".getBytes(StandardCharsets.UTF_8);

    private static List<String> first(String path) {
        Program p = ENGINE.compile((XPathSource) Source.xpath("(" + path + ")[1]", Map.of(), Files.none(), Options.defaults()),
                List.of());
        return p.run(Input.of(() -> new ByteArrayInputStream(XML), XML.length, XML.length), Want.strings(10), Bindings.none());
    }

    @Test
    void aPathWhoseLastStepGivesAtomicValuesIsNotSortedWhole() {
        // 1 div 0 at the second b is FOAR0001
        assertThat(first("r/a/b/(1 div (2 - xs:integer(@x)))")).containsExactly("1");
    }

    @Test
    void theNodesOfAPathFromTheContextItemAreNotHeldBeforeItsLastStep() {
        assertThat(first("r/a/b[if (@x = '1') then true() else error()]/(@x || '')")).containsExactly("1");
    }

    @Test
    void aLastStepThatGivesNodesIsStillSortedIntoDocumentOrder() {
        assertThat(ENGINE.compile((XPathSource) Source.xpath("string-join(r/a/b/(../b[2], .)/@x)", Map.of(), Files.none(),
                Options.defaults()), List.of()).run(Input.of(() -> new ByteArrayInputStream(XML), XML.length, XML.length),
                Want.strings(10), Bindings.none())).containsExactly("12");
    }
}
