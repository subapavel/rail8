package dev.rail8.api.text;

import dev.rail8.api.PlatformPhraseFromApi;
import dev.rail8.api.settings.PlatformPhraseFromSettings;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The namespace a phrase gets is fixed by who makes it, never by who catches it. */
class PhraseNamespaceTest {

    @Test
    void aComponentsPhraseIsAComponentsOne() {
        assertEquals("component", Phrase.of("busy", "busy").namespace());
    }

    @Test
    void theSettingsPackageMakesCheckPhrases() {
        assertEquals("check", PlatformPhraseFromSettings.make().namespace());
    }

    @Test
    void theApisOwnPackageMakesPlatformPhrases() {
        assertEquals("platform", PlatformPhraseFromApi.make().namespace());
    }

    @Test
    void aClassOutsideThePlatformsPackagesMakesAComponentsPhrase() {
        assertEquals("component", Phrase.platform("busy", "busy").namespace(), "dev.rail8.api.text is none of them");
    }

    @Test
    void theSettingsPackageThroughAnotherLoaderMakesAComponentsPhrase() throws ReflectiveOperationException {
        assertEquals("component", OwnLoader.makeThroughOwnLoader(PlatformPhraseFromSettings.class).namespace());
    }
}
