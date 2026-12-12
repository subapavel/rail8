package dev.rail8.core.record;

import dev.rail8.api.Headers;
import dev.rail8.api.Key;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FrozenSideTest {
    final FakeRuntime rt = FakeRuntime.create();

    @Test
    void nestedUnsupportedCyclesAndOversizedMetadataAreFlaggedAndCannotExpandTheSide() {
        var cycle = new ArrayList<>();
        cycle.add(cycle);
        var props = new LinkedHashMap<>();
        props.put("cycle", cycle);
        props.put("unsupported", new Object());
        props.put("large", "a".repeat(4097));
        for (int i = 0; i < 200; i++) props.put("k" + i, true);
        var in = rt.ingress("f", Headers.empty().with("content-type", "application/xml"), Buffer.buffer("x"))
                .with(new Key<>("map"), props);
        var side = FrozenSide.of(in, "input", RecordingPolicy.DEFAULT, 0);
        assertTrue(side.incomplete());
        var copied = (Map<?, ?>) side.properties().get("map");
        assertEquals(1, ((List<?>) copied.get("cycle")).size());
        assertNull(((List<?>) copied.get("cycle")).getFirst());
        assertNull(copied.get("unsupported"));
        assertNull(copied.get("large"));
        assertFalse(copied.containsKey("k199"));
        assertEquals("application/xml", side.mediaType());
        assertEquals("limit", side.availability());
        assertTrue(side.body().isEmpty());
    }

    @Test
    void metadataWithUnrepresentableTextStillHasAUsableDescriptor() {
        var in = rt.ingress("f", Headers.empty(), Buffer.buffer("")).with(new Key<>("note"), "a\0b");
        var side = FrozenSide.of(in, "input", RecordingPolicy.DEFAULT, 16);
        assertTrue(side.incomplete());
        assertEquals("a\uFFFDb", side.properties().get("note"));
        assertEquals(0, side.size());
        assertEquals("eligible", side.availability());
        assertTrue(side.body().isPresent());
    }
}
