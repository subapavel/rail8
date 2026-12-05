package dev.rail8.api.text;

import dev.rail8.api.Fault;
import dev.rail8.api.NackException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A phrase: its English text, its parts, what makes one malformed, its cause, and its cuts. */
class PhraseTest {

    @Test
    void theEnglishFillsTheTemplateWithRawKeysAndValues() {
        Phrase p = Phrase.of("too-large", "the setting {field} of {connection} allows {max} bytes, {big}; {rest} {choice}",
                "field", Ref.setting("maxBodyBytes"), "connection", Ref.connection("acme/erp/rest"), "max", 1024L,
                "big", true, "rest", Ref.settings(List.of("a", "b")), "choice", Ref.choice("tls", true));
        assertEquals("the setting maxBodyBytes of acme/erp/rest allows 1024 bytes, true; a, b true", p.english());
        assertEquals(p.english(), p.toString());
        assertEquals("component", p.namespace());
        assertEquals("too-large", p.code());
        assertFalse(p.malformed());
        assertEquals(List.of("field", "connection", "max", "big", "rest", "choice"), List.copyOf(p.values().keySet()));
        assertEquals("acme/erp/rest", p.values().get("connection"), "a ref's value is its key");
        assertEquals(List.of("a", "b"), p.values().get("rest"), "a list ref's value is its keys");
        assertEquals(List.of("field", "connection", "rest", "choice"), List.copyOf(p.refs().keySet()));
        assertEquals(new Ref("choice", List.of("true"), java.util.Optional.of("tls")), p.refs().get("choice"));
        assertTrue(p.cause().isEmpty());
    }

    @Test
    void aQuoteIsShownAsItIsAndCarriedAsAQuote() {
        Phrase p = Phrase.of("answered", "the partner answered {status}: {quote}", "status", 503, "quote", Phrase.quote("Service {busy}"));
        assertEquals("the partner answered 503: Service {busy}", p.english());
        assertEquals(new Phrase.Quote("Service {busy}"), p.values().get("quote"));
        assertEquals(Map.of("quote", "Service {busy}"), ((Map<?, ?>) p.toJson().get("values")).get("quote"));
    }

    @Test
    void aFiniteNumberOfEveryKindIsAValue() {
        Phrase p = Phrase.of("c", "{a} {b} {c} {d} {e} {f}", "a", (byte) 1, "b", (short) 2, "c", 3, "d", 4L, "e", 5.5, "f", 6.5f);
        assertFalse(p.malformed());
        assertEquals("1 2 3 4 5.5 6.5", p.english());
    }

    @Test
    void aBraceThatNamesNoPlaceholderIsText() {
        Phrase p = Phrase.of("odd", "a {} and { x } and {1a} stay, {v} goes", "v", "here");
        assertFalse(p.malformed());
        assertEquals("a {} and { x } and {1a} stay, here goes", p.english());
    }

    @Test
    void phrasesAreValues() {
        Phrase a = Phrase.of("c", "x {v}", "v", Ref.flow("orders/in"));
        assertEquals(a, Phrase.of("c", "x {v}", "v", Ref.flow("orders/in")));
        assertEquals(a.hashCode(), Phrase.of("c", "x {v}", "v", Ref.flow("orders/in")).hashCode());
        assertNotEquals(a, Phrase.of("c", "x {v}", "v", Ref.pkg("orders/in")));
        assertNotEquals(a, Phrase.of("d", "x {v}", "v", Ref.flow("orders/in")));
    }

    /** Each malformed phrase is no phrase: it keeps its English and never throws. */
    @Test
    void aMalformedPhraseIsNoPhraseAndNeverThrows() {
        Object[] seventeen = new Object[34];
        StringBuilder t = new StringBuilder();
        for (int i = 0; i < 17; i++) {
            seventeen[2 * i] = "v" + i;
            seventeen[2 * i + 1] = i;
            t.append('{').append("v").append(i).append('}');
        }
        List<Phrase> bad = List.of(
                Phrase.of("c", "a {missing} placeholder"),
                Phrase.of("c", "no placeholder", "extra", 1),
                Phrase.of("c", t.toString(), seventeen),
                Phrase.of("c", "an {odd}", "odd", new Object()),
                Phrase.of("c", "an {odd}", "odd", Double.NaN),
                Phrase.of("c", "an {odd}", "odd", Float.POSITIVE_INFINITY),
                Phrase.of("c", "an {odd}", "odd", new java.util.concurrent.atomic.AtomicLong(1)),
                Phrase.of("c", "an {odd}", "odd", new java.math.BigDecimal("1.5")),
                Phrase.of("c", "an {odd}", "odd", null),
                Phrase.of("c", "an {odd}", "odd"),
                Phrase.of("c", "an {odd}", 1, 2),
                Phrase.of("c", "twice {a}", "a", 1, "a", 2),
                Phrase.of("c", "an empty key {k}", "k", Ref.setting(null)),
                Phrase.of("c", "a list with a null {k}", "k", Ref.settings(Collections.singletonList(null))),
                Phrase.of("c", "an odd choice {k}", "k", Ref.choice("f", 3)),
                Phrase.of("c", "a choice of no field {k}", "k", Ref.choice(null, "x")),
                Phrase.of(null, "no code"),
                Phrase.of("", "no code"),
                Phrase.of("c", null));
        for (Phrase p : bad) {
            assertTrue(p.malformed(), p::english);
            assertTrue(p.values().isEmpty());
            assertTrue(p.refs().isEmpty());
            assertEquals(Map.of(), p.toJson());
        }
        assertFalse(Phrase.of("c", "no arguments", (Object[]) null).malformed(), "no array is no arguments");
        assertEquals("a {missing} placeholder", bad.get(0).english());
        assertEquals("no placeholder", bad.get(1).english());
        assertEquals("twice 1", bad.get(11).english(), "what fits is filled in");
        assertEquals("no code", bad.get(16).english());
        assertEquals("c", bad.get(18).english(), "with no template, the code");
    }

    @Test
    void aThrowableMadeWithAMalformedPhraseKeepsItsTextAndHasNoPhrase() {
        NackException nack = new NackException(Phrase.of("busy", "busy for {s}"), true);
        assertTrue(nack.retryable());
        assertEquals("busy for {s}", nack.reason());
        assertEquals("not accepted (retryable): busy for {s}", nack.getMessage());
        assertNull(nack.phrase());
        PhrasedException e = new PhrasedException(Phrase.of("busy", "busy for {s}"), Fault.Kind.DOWNSTREAM);
        assertEquals("busy for {s}", e.getMessage());
        assertNull(e.phrase());
        assertEquals(Fault.Kind.DOWNSTREAM, e.kind());
    }

    @Test
    void aThrowableCarriesItsPhrase() {
        Phrase p = Phrase.of("busy", "busy for {s} seconds", "s", 30);
        NackException nack = new NackException(p, false);
        assertSame(p, nack.phrase());
        assertEquals("busy for 30 seconds", nack.reason());
        assertEquals("not accepted (final): busy for 30 seconds", nack.getMessage());
        assertNull(new NackException("busy", true).phrase(), "a reason in words alone has no phrase");
        PhrasedException e = new PhrasedException(p, Fault.Kind.INVALID);
        assertSame(p, e.phrase());
        assertEquals("busy for 30 seconds", e.getMessage());
        assertEquals(Fault.Kind.INVALID, e.kind());
    }

    @Test
    void aCauseIsOneLevelDeep() {
        Phrase inner = Phrase.of("inner", "inner {v}", "v", 1);
        Phrase middle = Phrase.of("middle", "middle").because(inner);
        assertEquals(inner, middle.cause().orElseThrow());
        Phrase outer = Phrase.of("outer", "outer").because(middle);
        assertEquals(Phrase.of("middle", "middle"), outer.cause().orElseThrow(), "the cause's own cause is dropped");
        assertTrue(outer.cause().orElseThrow().cause().isEmpty());
        assertEquals("outer", outer.english(), "a cause is not part of the English");
        assertEquals(Phrase.of("outer", "outer"), Phrase.of("outer", "outer").because(null));
        assertEquals(Phrase.of("outer", "outer"), Phrase.of("outer", "outer").because(Phrase.of("bad", "{x}")), "a malformed cause is none");
        assertTrue(Phrase.of("bad", "{x}").because(inner).malformed());
        assertEquals(Map.of("namespace", "component", "code", "inner", "template", "inner {v}", "values", Map.of("v", 1), "refs", Map.of()),
                middle.toJson().get("cause"));
    }

    @Test
    void theJsonCarriesTheParts() {
        Phrase p = Phrase.of("c", "{a} {b} {c} {d}", "a", Ref.choices("afterSuccess", List.of("delete", "move")),
                "b", Ref.connection("acme/erp"), "c", Phrase.quote("words"), "d", "text");
        assertEquals(Map.of("namespace", "component", "code", "c", "template", "{a} {b} {c} {d}",
                "values", Map.of("a", List.of("delete", "move"), "b", "acme/erp", "c", Map.of("quote", "words"), "d", "text"),
                "refs", Map.of("a", Map.of("kind", "choices", "keys", List.of("delete", "move"), "field", "afterSuccess"),
                        "b", Map.of("kind", "connection", "key", "acme/erp"))), p.toJson());
    }

    @Test
    void aLongQuoteAndALongListAreCut() {
        String three = "x".repeat(3 * 1024);
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 300; i++) many.add("f" + i);
        Phrase p = Phrase.of("c", "{q} {l} {k} {t}", "q", Phrase.quote(three), "l", Ref.settings(many), "k", Ref.flow("y".repeat(300)),
                "t", three).scrubbed(UnaryOperator.identity());
        assertFalse(p.malformed());
        Phrase.Quote q = (Phrase.Quote) p.values().get("q");
        assertEquals(2048, q.text().length());
        assertTrue(q.text().endsWith("…"));
        List<String> keys = p.refs().get("l").keys();
        assertEquals(256, keys.size());
        assertEquals("…", keys.get(255));
        assertEquals(many.subList(0, 255), keys.subList(0, 255));
        assertEquals(256, p.refs().get("k").keys().get(0).length());
        assertTrue(p.refs().get("k").keys().get(0).endsWith("…"));
        assertEquals(p.refs().get("l").keys(), p.values().get("l"), "a ref's value is its cut keys");
        assertEquals(2048, ((String) p.values().get("t")).length());
    }

    @Test
    void theScrubbedEnglishIsNeverCut() {
        String long3 = "x".repeat(3 * 1024) + "TOPSECRET";
        Phrase p = Phrase.of("c", "said {t}", "t", long3).because(Phrase.of("inner", "{q}", "q", Phrase.quote(long3)))
                .scrubbed(s -> s.replace("TOPSECRET", "secret://k"));
        assertEquals("said " + "x".repeat(3 * 1024) + "secret://k", p.english(), "what the original said, scrubbed");
        assertEquals("x".repeat(3 * 1024) + "secret://k", p.cause().orElseThrow().english());
        assertEquals(2048, ((String) p.values().get("t")).length(), "while the value is cut");
        assertEquals("not accepted (final): said " + "x".repeat(3 * 1024) + "secret://k", new NackException(p, false).getMessage());
    }

    @Test
    void refsTooLongForEightKibMakeAMalformedPhraseWithItsScrubbedText() {
        Object[] pairs = new Object[8];
        StringBuilder t = new StringBuilder("SECRET");
        for (int i = 0; i < 4; i++) {
            List<String> keys = new ArrayList<>();
            for (int k = 0; k < 256; k++) keys.add("k".repeat(40) + k);
            pairs[2 * i] = "v" + i;
            pairs[2 * i + 1] = Ref.settings(keys);
            t.append(" {v").append(i).append('}');
        }
        Phrase p = Phrase.of("c", t.toString(), pairs).scrubbed(s -> s.replace("SECRET", "***"));
        assertTrue(p.malformed());
        assertTrue(p.english().startsWith("*** kkkk"), () -> p.english().substring(0, 20));
    }

    @Test
    void aLongTemplateIsCut() {
        Phrase p = Phrase.of("c", "x".repeat(600)).scrubbed(UnaryOperator.identity());
        assertEquals(512, p.template().length());
        assertTrue(p.template().endsWith("…"));
    }

    @Test
    void aCutNeverSplitsACharacter() {
        String smiles = "😀".repeat(1500);
        Phrase p = Phrase.of("c", "{t}", "t", smiles).scrubbed(UnaryOperator.identity());
        String t = (String) p.values().get("t");
        assertTrue(t.endsWith("…"));
        assertFalse(Character.isHighSurrogate(t.charAt(t.length() - 2)), "no half of a pair before the mark");
    }

    @Test
    void aPhraseOverEightKibIsCutToEightKibLongestTextsFirst() {
        Object[] pairs = new Object[16];
        StringBuilder t = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            pairs[2 * i] = "v" + i;
            pairs[2 * i + 1] = (i == 0 ? "s" : "ž").repeat(i == 0 ? 100 : 2000);
            t.append("{v").append(i).append("} ");
        }
        Phrase inner = Phrase.of("inner", "{q}", "q", Phrase.quote("ř".repeat(2000)));
        Phrase p = Phrase.of("c", t.toString(), pairs).because(inner).scrubbed(UnaryOperator.identity());
        assertFalse(p.malformed());
        assertTrue(Phrase.size(p.toJson()) <= 8 * 1024, () -> "the phrase is " + Phrase.size(p.toJson()) + " bytes");
        assertEquals("s".repeat(100), p.values().get("v0"), "the shortest text is kept whole");
        assertTrue(p.cause().isPresent(), "the cause is kept");
    }

    @Test
    void theSizeCountsTheJsonInUtf8() {
        assertEquals("{\"a\":\"ž\\\"\",\"b\":[1,true]}".getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
                Phrase.size(new java.util.LinkedHashMap<>(Map.of("a", "ž\"", "b", List.of(1, true)))));
    }

    @Test
    void aSecretIsScrubbedBeforeTheCutEvenAtItsEdge() {
        String secret = "TOPSECRETVALUE";
        String text = "a".repeat(2040) + secret + "b".repeat(1000);
        UnaryOperator<String> scrub = s -> s.replace(secret, "secret://k");
        Phrase p = Phrase.of("c", "{t} {q} " + secret, "t", text, "q", Phrase.quote(text))
                .because(Phrase.of("inner", "{t}", "t", secret)).scrubbed(scrub);
        String t = (String) p.values().get("t");
        assertEquals("a".repeat(2040) + "secret:…", t, "the reference is cut, never the secret");
        assertFalse(t.contains("TOPSEC"));
        assertFalse(((Phrase.Quote) p.values().get("q")).text().contains("TOPSEC"));
        assertFalse(p.template().contains("TOPSEC"));
        assertEquals("secret://k", p.cause().orElseThrow().values().get("t"));
        assertFalse(p.english().contains("TOPSEC"));
    }

    @Test
    void aScrubberThatThrowsGivesNoPhrase() {
        Phrase p = Phrase.of("c", "{t}", "t", "x").scrubbed(s -> { throw new IllegalStateException("broken"); });
        assertTrue(p.malformed());
        assertEquals("c", p.english(), "nothing unscrubbed is kept");
    }

    @Test
    void aMalformedPhraseScrubbedStaysMalformed() {
        Phrase p = Phrase.of("c", "{x} secret").scrubbed(s -> s.replace("secret", "***"));
        assertTrue(p.malformed());
        assertEquals("{x} ***", p.english());
    }
}
