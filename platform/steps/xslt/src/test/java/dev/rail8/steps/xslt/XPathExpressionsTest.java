package dev.rail8.steps.xslt;

import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.Fault;
import dev.rail8.api.Headers;
import dev.rail8.api.StepResources;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The xpath language: conditions and values over the document view, compiled at build time. */
class XPathExpressionsTest {

    final FakeRuntime rt = FakeRuntime.create();
    final SaxonXml xml = new SaxonXml();
    final Expressions xpath = xml.languages().get(0);
    final StepResources res = new StepResources(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), 4096, Path.of(""));
    final Envelope czk = rt.ingress("f", Headers.empty(), Buffer.buffer("<Invoice><Id>4711</Id><Currency>CZK</Currency></Invoice>"));

    @Test
    void conditionsAreEffectiveBooleanValuesAndValuesAreTheFirstItemsStringValue() {
        assertEquals("xpath", xpath.language());
        assertTrue(xpath.predicate("/Invoice/Currency = 'CZK'", res).test(czk));
        assertFalse(xpath.predicate("/Invoice/Currency = 'EUR'", res).test(czk));
        assertTrue(xpath.predicate("/Invoice/Id", res).test(czk), "a non-empty node set is true");
        assertFalse(xpath.predicate("/Invoice/Missing", res).test(czk));
        assertEquals(Optional.of("4711"), xpath.value("/Invoice/Id", res).apply(czk));
        assertEquals(Optional.of("4711CZK"), xpath.value("string-join(/Invoice/*, '')", res).apply(czk), "XPath 3.1 functions");
        assertEquals(Optional.empty(), xpath.value("/Invoice/Missing", res).apply(czk));
        assertEquals(Optional.of("4711"), xpath.value("/Invoice/*", res).apply(czk), "several items: the first");
    }

    @Test
    void valuesAreTheSelectedItemsInDocumentOrderAtMostMax() {
        Envelope three = rt.ingress("f", Headers.empty(), Buffer.buffer("<R><P>b</P><P>a</P><P>c</P></R>"));
        assertEquals(List.of("b", "a", "c"), xpath.values("/R/P", 5, res).apply(three), "document order, not sorted");
        assertEquals(List.of("b", "a"), xpath.values("/R/P", 2, res).apply(three), "at most max");
        assertEquals(List.of(), xpath.values("/R/Missing", 2, res).apply(three));
        assertEquals(List.of(""), xpath.values("/R/P[1]/@missing, ''", 2, res).apply(three), "an empty string is an item");
        assertThrows(IllegalArgumentException.class, () -> xpath.values("1 +", 2, res), "compiled at build");
    }

    @Test
    void valuesStopEvaluatingOneItemPastMax() {
        String third = "('x', 'y', error(QName('urn:t', 'X'), 'past max'))";
        assertEquals(List.of("x"), xpath.values(third, 1, res).apply(czk), "Saxon looks one item ahead, never two");
        XmlException failed = assertThrows(XmlException.class, () -> xpath.values(third, 2, res).apply(czk));
        assertTrue(failed.getMessage().contains("past max"), failed.getMessage());
    }

    @Test
    void aBadExpressionFailsAtBuildTimeAndABadBodyOrDynamicErrorFailsTheMessage() {
        IllegalArgumentException bad = assertThrows(IllegalArgumentException.class, () -> xpath.predicate("/Invoice/[", res));
        assertTrue(bad.getMessage().contains("/Invoice/["), bad.getMessage());
        assertThrows(IllegalArgumentException.class, () -> xpath.value("1 +", res));
        assertThrows(NullPointerException.class, () -> xpath.value(null, res));
        Envelope notXml = rt.ingress("f", Headers.empty(), Buffer.buffer("<open>"));
        XmlException parse = assertThrows(XmlException.class, () -> xpath.predicate("true()", res).test(notXml));
        assertEquals(notXml.id(), parse.messageId());
        XmlException dynamic = assertThrows(XmlException.class, () -> xpath.value("error(xs:QName('err:X'), 'dyn')", res).apply(czk));
        assertTrue(dynamic.getMessage().contains("dyn"), dynamic.getMessage());
        XmlException dynamicTest = assertThrows(XmlException.class, () -> xpath.predicate("error(xs:QName('err:X'), 'dyn2')", res).test(czk));
        assertTrue(dynamicTest.getMessage().contains("dyn2"), dynamicTest.getMessage());
    }

    @Test
    void aDynamicXPathErrorIsAnInternalFault() {
        XmlException test = assertThrows(XmlException.class, () -> xpath.predicate("error(xs:QName('err:X'), 'dyn')", res).test(czk));
        assertEquals(Fault.Kind.INTERNAL, assertInstanceOf(Fault.class, test).kind(), "a well-formed body the expression fails on is the flow's failure, 500");
        XmlException value = assertThrows(XmlException.class, () -> xpath.value("1 div 0", res).apply(czk));   // FOAR0001
        assertEquals(Fault.Kind.INTERNAL, value.kind());
        XmlException parts = assertThrows(XmlException.class, () -> xpath.parts("error(xs:QName('err:X'), 'dyn')", res).apply(czk));
        assertEquals(Fault.Kind.INTERNAL, parts.kind());
        XmlException notANode = assertThrows(XmlException.class, () -> xpath.parts("'text'", res).apply(czk));
        assertEquals(Fault.Kind.INTERNAL, notANode.kind(), "an expression that selects no nodes to split is the flow's failure too");
    }
}
