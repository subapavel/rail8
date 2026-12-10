package dev.rail8.api;

import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A key's value is at most 256 code points, whichever way it is set; a longer one is refused with the platform's sentence, never cut. */
class KeysTest {

    @Test
    void aValueOf256CodePointsIsKept() {
        assertEquals("x".repeat(256), Keys.empty().with("invoiceId", "x".repeat(256)).get("invoiceId"));
        assertEquals("😀".repeat(256), new Keys(Map.of("invoiceId", "😀".repeat(256))).get("invoiceId"), "counted in code points, not chars");
    }

    @Test
    void aLongerValueIsRefusedWithTheSentenceOfKeyLong() {
        RuntimeException refused = assertThrows(RuntimeException.class, () -> Keys.empty().with("invoiceId", "x".repeat(257)));
        Phrase said = assertInstanceOf(Phrased.class, refused).phrase();
        assertNotNull(said, refused.toString());
        assertEquals("platform", said.namespace(), "the platform's own sentence");
        assertEquals("key-long", said.code());
        assertEquals("invoiceId would be 257 characters long; a key's value is at most 256", said.english());
        assertEquals(said.english(), refused.getMessage(), "its English is its text");
        assertEquals(Fault.Kind.INVALID, assertInstanceOf(Fault.class, refused).kind(), "the message broke a rule: the same bytes fail again");
    }

    @Test
    void everyWayIntoKeysIsRefused() {
        assertThrows(RuntimeException.class, () -> new Keys(Map.of("invoiceId", "😀".repeat(257))), "the constructor");
        Body body = new InMemoryBlobStore(1_000).write(BlobKey.body("m-1", 0), Buffer.buffer("<x/>"), 100).await();
        Envelope e = Envelope.ingress("m-1", "f", Headers.empty(), body);
        assertThrows(RuntimeException.class, () -> e.withKey("invoiceId", "x".repeat(257)), "the envelope");
    }
}
