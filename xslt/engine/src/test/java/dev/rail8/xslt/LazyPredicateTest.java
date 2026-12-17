package dev.rail8.xslt;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.Sequence;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A filter that keeps the first item of a sequence reads no further: the item after it, an error, is never evaluated,
 * whether the filter's value is held whole or read item by item.
 */
class LazyPredicateTest {

    private static final Engine ENGINE = new Engine(new Host(InstantSource.fixed(Instant.parse("2026-01-01T00:00:00Z")),
            ZoneOffset.UTC, Diagnostics.discard()), Limits.defaults());

    private static Program compile(String text) {
        return ENGINE.compile((XPathSource) Source.xpath(text, Map.of(), Files.none(), Options.defaults()), List.of());
    }

    @Test
    void theValueHeldWholeStopsAtItsFirstItem() {
        Sequence v = compile("(1, error())[1]").value(Input.absent(), Bindings.none(), Map.of());
        assertThat(((AtomicValue) v).stringValue()).isEqualTo("1");
    }

    @Test
    void aVariableBoundToTheFilterStopsAtItsFirstItem() {
        assertThat(compile("let $x := (1, error())[1] return $x").run(Input.absent(), Want.strings(10), Bindings.none()))
                .containsExactly("1");
    }

    @Test
    void theItemsReadOneByOneStopAtTheFirst() {
        assertThat(compile("(1, error())[1]").run(Input.absent(), Want.strings(10), Bindings.none())).containsExactly("1");
    }
}
