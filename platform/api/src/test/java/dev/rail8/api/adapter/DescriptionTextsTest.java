package dev.rail8.api.adapter;

import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Ref;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An adapter's own texts beside its forms: the title people read, and the phrases it says, each a code and its English
 * template. {@code build()} refuses a title or a phrase a screen could not show or a translation could not say, naming every
 * problem at once; {@code say} makes the declared phrase.
 */
class DescriptionTextsTest {

    static Description.Builder webhook() {
        return DescriptionTest.webhook();
    }

    static String problems(Description.Builder builder) {
        return assertThrows(IllegalArgumentException.class, builder::build).getMessage();
    }

    @Test
    void aDescriptionWithoutTextsHasNoTitleAndNoPhrases() {
        Description d = webhook().build();
        assertEquals(Optional.empty(), d.title());
        assertEquals(Map.of(), d.phrases());
    }

    @Test
    void theTitleAndThePhrasesAreKeptInTheOrderDeclared() {
        Description d = webhook().title("Webhook").phrase("status-from", "HTTP {status} from {connection}").phrase("cut", "the call was cut")
                .phrase("address-taken", "the address '{address}' is served already").build();
        assertEquals(Optional.of("Webhook"), d.title());
        assertEquals(List.of("status-from", "cut", "address-taken"), List.copyOf(d.phrases().keySet()));
        assertEquals("the address '{address}' is served already", d.phrases().get("address-taken"));
        assertThrows(UnsupportedOperationException.class, () -> d.phrases().put("more", "text"));
    }

    @Test
    void sayMakesTheDeclaredPhraseOfTheComponent() {
        Description d = webhook().phrase("status-from", "HTTP {status} from {connection}").build();
        Phrase said = d.say("status-from", "status", 503, "connection", Ref.connection("partner"));
        assertEquals(Phrase.of("status-from", "HTTP {status} from {connection}", "status", 503, "connection", Ref.connection("partner")), said);
        assertEquals(Phrase.COMPONENT, said.namespace());
        assertEquals("HTTP 503 from partner", said.english());
        assertFalse(said.malformed());
    }

    @Test
    void sayOfAnUndeclaredCodeIsAMalformedPhraseAndNeverThrows() {
        Description d = webhook().phrase("cut", "the call was cut").build();
        Phrase said = d.say("nowhere", "status", 503);
        assertTrue(said.malformed());
        assertEquals("nowhere", said.code());
        assertTrue(d.say(null).malformed());
        assertTrue(d.say("cut", (Object[]) null).english().contains("cut"));
    }

    @Test
    void aTitleIsPlainTextOfAtMost64Characters() {
        assertEquals(Optional.of("x".repeat(64)), webhook().title("x".repeat(64)).build().title());
        assertTrue(problems(webhook().title("x".repeat(65))).contains("the title is over 64 characters"));
        assertTrue(problems(webhook().title("  \t")).contains("the title is blank"));
        assertTrue(problems(webhook().title("Web\nhook")).contains("the title holds a control character"));
        assertTrue(problems(webhook().title("Web{hook}")).contains("the title holds a brace"));
        assertTrue(problems(webhook().title("Web}")).contains("the title holds a brace"));
        assertTrue(problems(webhook().title("One").title("Two")).contains("the title is given twice"));
    }

    @Test
    void aCodeIsKebabCaseOfAtMost64CharactersAndDeclaredOnce() {
        for (String code : List.of("Cut", "1cut", "cut-", "-cut", "cut--off", "cut_off", "cut.off", "", "a".repeat(65))) {
            assertTrue(problems(webhook().phrase(code, "the call was cut")).contains("the phrase code '" + code + "'"), code);
        }
        assertEquals(2, webhook().phrase("a".repeat(64), "text").phrase("x2-y3", "text").build().phrases().size());
        assertTrue(problems(webhook().phrase("cut", "one").phrase("cut", "two")).contains("the phrase 'cut' is declared twice"));
    }

    @Test
    void aTemplateHasAtMost512CharactersAnd16PlaceholdersAndNoStrayBrace() {
        assertTrue(problems(webhook().phrase("blank", " ")).contains("the template of phrase 'blank' is blank"));
        assertEquals(512, webhook().phrase("long", "x".repeat(512)).build().phrases().get("long").length());
        assertTrue(problems(webhook().phrase("long", "x".repeat(513))).contains("the template of phrase 'long' is over 512 characters"));
        String sixteen = IntStream.range(0, 16).mapToObj(i -> "{a" + i + "}").collect(Collectors.joining(" "));
        assertEquals(sixteen + " {a0}", webhook().phrase("many", sixteen + " {a0}").build().phrases().get("many"), "a name used twice counts once");
        assertTrue(problems(webhook().phrase("many", sixteen + " {a16}")).contains("the template of phrase 'many' has more than 16 placeholders"));
        for (String stray : List.of("a { b", "a } b", "{1}", "{a b}", "{}", "{{a}}", "'{a'")) {
            assertTrue(problems(webhook().phrase("stray", stray)).contains("the template of phrase 'stray' holds a brace that is no placeholder"), stray);
        }
        assertEquals("'{connection}' and {a1b2}", webhook().phrase("ok", "'{connection}' and {a1b2}").build().phrases().get("ok"));
    }

    @Test
    void aDescriptionHasAtMost256Phrases() {
        Description.Builder most = webhook();
        for (int i = 0; i < 256; i++) most.phrase("p" + i, "text");
        assertEquals(256, most.build().phrases().size());
        most.phrase("p256", "text");
        assertTrue(problems(most).contains("more than 256 phrases"));
    }

    @Test
    void everyProblemOfTheTextsIsNamedAtOnceBesideTheOthers() {
        String all = problems(Description.of("Bad", Adapter.API).title("").phrase("Cut", "{").phrase("ok", ""));
        for (String part : List.of("the type 'Bad'", "the title is blank", "the phrase code 'Cut'", "the template of phrase 'Cut' holds a brace",
                "the template of phrase 'ok' is blank")) {
            assertTrue(all.contains(part), part + " in " + all);
        }
    }

    @Test
    void aNullTitleCodeOrTemplateIsRefusedWhereItIsGiven() {
        assertThrows(NullPointerException.class, () -> webhook().title(null));
        assertThrows(NullPointerException.class, () -> webhook().phrase(null, "text"));
        assertThrows(NullPointerException.class, () -> webhook().phrase("code", null));
    }

    @Test
    void theOrderOfPhrasesSurvivesManyDeclarations() {
        Description.Builder b = webhook();
        Map<String, String> declared = new LinkedHashMap<>();
        for (int i = 40; i > 0; i--) {
            b.phrase("c" + i, "text " + i);
            declared.put("c" + i, "text " + i);
        }
        assertEquals(List.copyOf(declared.entrySet()), List.copyOf(b.build().phrases().entrySet()));
    }
}
