package dev.rail8.core.key;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NamesTest {

    @Test
    void aNameIsTrimmedAndInNfc() {
        assertEquals("ACME ERP", Names.name("  ACME ERP\t"));
        assertEquals("Café", Names.name("Cafe\u0301"), "the combining accent is composed");
        assertEquals("x".repeat(100), Names.name("x".repeat(100)));
        assertEquals("😀".repeat(100), Names.name("😀".repeat(100)), "a character is a code point");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "a\u0000b", "a\u0007b", "a\nb", "a\u200Bb", "a\u00ADb", "a\uD800b"})
    void aNameThatIsEmptyOrHoldsAHiddenCharacterIsRefused(String name) {
        assertThrows(IllegalArgumentException.class, () -> Names.name(name));
    }

    @Test
    void aNameOver100CharactersIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> Names.name("x".repeat(101)));
    }

    @Test
    void aDescriptionIsOptionalTrimmedAndKeepsItsLineFeeds() {
        assertEquals(Optional.empty(), Names.description(null));
        assertEquals(Optional.empty(), Names.description("  \n "));
        assertEquals(Optional.of("first\nsecond"), Names.description(" first\nsecond "));
        assertEquals(Optional.of("x".repeat(1000)), Names.description("x".repeat(1000)));
        assertThrows(IllegalArgumentException.class, () -> Names.description("x".repeat(1001)));
        assertThrows(IllegalArgumentException.class, () -> Names.description("a\u0000b"));
        assertThrows(IllegalArgumentException.class, () -> Names.description("a\u200Bb"));
    }

    @Test
    void theFoldTellsTheSameNameWrittenOtherwise() {
        assertEquals(Names.fold("ACME ERP"), Names.fold("acme  erp"));
        assertEquals(Names.fold("ACME ERP"), Names.fold("ACME\u00A0ERP"), "a no-break space is a space");
        assertEquals(Names.fold("ACME ERP"), Names.fold("ＡＣＭＥ ＥＲＰ"), "the full-width letters are the same by NFKC");
        assertEquals("acme erp", Names.fold("ACME ERP"));
        assertNotEquals(Names.fold("ACME ERP"), Names.fold("ACME-ERP"));
    }

    @Test
    void theSlugIsAKeySegment() {
        assertEquals("acme-erp", Names.slug("ACME ERP", true));
        assertEquals("zluty-kun", Names.slug("Žlutý kůň", true));
        assertEquals("x-1st-line", Names.slug("1st line", true), "a slug starts with a letter");
        assertEquals("x", Names.slug("!!!", true));
        assertEquals("x-rail8", Names.slug("Rail8", true), "a reserved first word");
        assertEquals("rail8", Names.slug("Rail8", false), "a later segment may be the word");
        assertEquals("a".repeat(40), Names.slug("a".repeat(60), false));
        assertEquals("a".repeat(39), Names.slug("a".repeat(39) + " b", false), "no dash at the end once cut");
        for (String name : new String[] {"ACME ERP", "Žlutý kůň", "1st line", "!!!", "Rail8", "a".repeat(60)}) {
            Keys.partner(Names.slug(name, true));
        }
    }
}
