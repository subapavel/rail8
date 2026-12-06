package dev.rail8.runtime.deploy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ServingTest {

    @Test
    void aProblemOfNoOneFieldKeepsItsTextAndHasNoPhrase() {
        // one of two fields required, neither given: the settings check reports it at the empty path
        Reason reason = Serving.incomplete("in", List.of(Map.entry("", "exactlyOne")));
        assertEquals("incomplete for the in direction:  (exactlyOne)", reason.text());
        assertNull(reason.phrase("acme/files", "the send"), "no field to name: its English, no phrase");

        Reason beside = Serving.incomplete("in", List.of(Map.entry("host", "required"), Map.entry("", "exactlyOne")));
        assertEquals("incomplete for the in direction: host (required),  (exactlyOne)", beside.text());
        assertNull(beside.phrase("acme/files", "the send"));
    }
}
