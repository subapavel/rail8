package dev.rail8.api.settings;

import dev.rail8.api.text.Phrase;

/** A class of the settings package that makes a platform phrase, for the tests of the namespace a caller gets. */
public final class PlatformPhraseFromSettings {

    private PlatformPhraseFromSettings() {}

    /** A phrase made here. */
    public static Phrase make() {
        return Phrase.platform("required", "is required");
    }
}
