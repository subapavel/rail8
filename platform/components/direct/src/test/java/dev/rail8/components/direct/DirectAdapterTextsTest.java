package dev.rail8.components.direct;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The direct adapter's own texts: its title, and every phrase it says with its English as it has always been. */
class DirectAdapterTextsTest {

    @Test
    void itDeclaresItsTitleAndEveryPhraseItSays() {
        assertEquals(Optional.of("Direct call"), DirectAdapter.DESCRIPTION.title());
        assertEquals(Map.ofEntries(
                Map.entry("address-taken", "the direct address {address} is served by the flow {flow} already"),
                Map.entry("address-form", "flow '{flow}', step '{step}': the setting '{setting}' must be a path such as /orders, of at most 256 characters, was {address}"),
                Map.entry("depth-unreadable", "message {message}: the prop {prop} is not a whole number of calls from 0 to {max}, was {depth}"),
                Map.entry("too-deep", "message {message} would call {address} {depth} calls deep, more than the {max} a chain of calls may go"),
                Map.entry("deadline-passed", "deadline passed: message {message} not sent"),
                Map.entry("not-served", "no flow serves the direct address {address}"),
                Map.entry("call-cut", "deadline passed: the call was cut"),
                Map.entry("body-too-large", "a body of {size} bytes is above the {max} the flow {flow} takes"),
                Map.entry("callee-nacked", "message {message} of the called flow: {reason}"),
                Map.entry("callee-failed", "message {message} of the called flow failed: {failure}")), DirectAdapter.DESCRIPTION.phrases());
    }
}
