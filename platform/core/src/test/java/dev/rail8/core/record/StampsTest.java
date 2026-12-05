package dev.rail8.core.record;

import dev.rail8.api.Fault;
import dev.rail8.api.NackException;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.PhrasedException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class StampsTest {

    @Test
    void aComponentPhraseIsStampedWithTheFirstSchemeAndLeftUnchanged() {
        NackException nack = new NackException(Phrase.of("refused", "refused"), true);
        assertSame(nack, Stamps.stamp(nack, "http"));
        Stamps.stamp(nack, "sftp");
        assertEquals("http", Stamps.scheme(nack));
        assertEquals("not accepted (retryable): refused", nack.getMessage());
    }

    @Test
    void aPlatformPhraseAFailureWithoutAPhraseAndAMalformedOneAreNotStamped() {
        PhrasedException platform = new PhrasedException(Phrase.platform("closed", "closed"), Fault.Kind.DOWNSTREAM);
        assertNull(Stamps.scheme(Stamps.stamp(platform, "http")));
        assertNull(Stamps.scheme(Stamps.stamp(new IllegalStateException("plain"), "http")));
        assertNull(Stamps.scheme(Stamps.stamp(new NackException(Phrase.of("odd", "{a}"), true), "http")));
        assertNull(Stamps.scheme(null));
    }
}
