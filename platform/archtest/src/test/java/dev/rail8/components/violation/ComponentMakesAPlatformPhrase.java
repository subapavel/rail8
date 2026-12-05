package dev.rail8.components.violation;

import dev.rail8.api.text.Phrase;

/** A deliberate violation: a component that makes a phrase in the platform's voice. */
public final class ComponentMakesAPlatformPhrase {

    private ComponentMakesAPlatformPhrase() {}

    static Phrase busy() {
        return Phrase.platform("busy", "the node is busy");
    }
}
