package dev.rail8.api;

import dev.rail8.api.text.Phrase;

/** A class of the api's own package that makes a platform phrase, for the tests of the namespace a caller gets. */
public final class PlatformPhraseFromApi {

    private PlatformPhraseFromApi() {}

    /** A phrase made here. */
    public static Phrase make() {
        return Phrase.platform("key-long", "a key's value is at most 256");
    }
}
