package dev.rail8.xslt;

import dev.rail8.xslt.xpath.XPathParser;
import org.junit.jupiter.api.Test;

import javax.xml.namespace.QName;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class EngineTest {

    private static final String ERR = "http://www.w3.org/2005/xqt-errors";

    private final Engine engine = new Engine(Host.sandboxed(), Limits.defaults());

    private Program compile(String text) {
        return engine.compile(Source.xpath(text, Map.of(), Files.none(), Options.defaults()));
    }

    private BuildError error(String text) {
        return catchThrowableOfType(BuildError.class, () -> compile(text));
    }

    @Test
    void whereIsAClauseOfXQueryNotOfXPath() {
        BuildError e = error("for $x in (1, 2)\n  where $x = 1 return $x");
        assertThat(e.code()).isEqualTo(new QName(ERR, "XPST0003"));
        assertThat(e.where()).contains(new Where("expression", 2, 3));
        assertThat(e.getMessage()).contains("XQuery");
    }

    @Test
    void aForExpressionWithoutWhereCompiles() {
        assertThat(compile("for $x in (1, 2), $y in $x return $x + $y")).isNotNull();
    }

    @Test
    void anUnboundPrefixIsXpst0081AtThePrefix() {
        BuildError e = error("1 + p:f()");
        assertThat(e.code().getLocalPart()).isEqualTo("XPST0081");
        assertThat(e.where()).contains(new Where("expression", 1, 5));
    }

    @Test
    void theSourcesNamespacesBindPrefixesAndTheDefaultElementNamespace() {
        assertThat(engine.compile(Source.xpath("p:a/b", Map.of("p", "urn:p", "", "urn:d"), Files.none(), Options.defaults())))
                .isNotNull();
    }

    @Test
    void aSourceOverTheLimitIsABuildErrorThatNamesTheLimit() {
        Options options = Options.defaults().limits(Limits.defaults().sourceBytes(4));
        BuildError e = catchThrowableOfType(BuildError.class,
                () -> engine.compile(Source.xpath("1 + 2", Map.of(), Files.none(), options)));
        assertThat(e.code()).isEqualTo(new QName("urn:rail8:xslt", "LIMIT-SOURCE"));
        assertThat(e.where()).contains(new Where("expression", 1, 1));
        assertThat(engine.compile(Source.xpath("1+2", Map.of(), Files.none(), options))).isNotNull();
    }

    @Test
    void theSourceLimitCountsUtf8Bytes() {
        Engine small = new Engine(Host.sandboxed(), Limits.defaults().sourceBytes(4));
        assertThat(small.compile(Source.xpath("'é'", Map.of(), Files.none(), Options.defaults()))).isNotNull();
        assertThatThrownBy(() -> small.compile(Source.xpath("'éé'", Map.of(), Files.none(), Options.defaults())))
                .isInstanceOf(BuildError.class);
    }

    @Test
    void aLimitCanOnlyBeLowered() {
        assertThatThrownBy(() -> Limits.defaults().sourceBytes(Limits.defaults().sourceBytes() + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void listedDocumentsAreRefusedUntilTheyAreRead() {
        Files one = Files.of(Map.of("a.xml", new byte[] {'<', 'a', '/', '>'}));
        assertThatThrownBy(() -> engine.compile(Source.xpath("1", Map.of(), one, Options.defaults())))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void anExpressionNestedTooDeepIsALimitNotAStackOverflow() throws InterruptedException {
        String deep = "(".repeat(5_000) + "1" + ")".repeat(5_000);
        BuildError[] out = new BuildError[1];
        Thread t = Thread.ofPlatform().stackSize(1L << 20).start(() -> out[0] = error(deep));
        t.join();
        assertThat(out[0].code()).isEqualTo(new QName("urn:rail8:xslt", "LIMIT-DEPTH"));
    }

    @Test
    void sequenceTypesNestedTooDeepAreALimit() throws InterruptedException {
        String deep = "() instance of " + "array(".repeat(5_000) + "item()" + ")".repeat(5_000);
        BuildError[] out = new BuildError[1];
        Thread t = Thread.ofPlatform().stackSize(1L << 20).start(() -> out[0] = error(deep));
        t.join();
        assertThat(out[0].code()).isEqualTo(new QName("urn:rail8:xslt", "LIMIT-DEPTH"));
    }

    @Test
    void anExpressionAtTheDepthLimitCompilesOnASmallStack() throws InterruptedException {
        String deep = "(".repeat(XPathParser.MAX_DEPTH - 1) + "1" + ")".repeat(XPathParser.MAX_DEPTH - 1);
        Program[] out = new Program[1];
        Thread t = Thread.ofPlatform().stackSize(1L << 20).start(() -> out[0] = compile(deep));
        t.join();
        assertThat(out[0]).isNotNull();
    }

    @Test
    void aCallThatNeedsTheImplicitTimezoneIsLeftToTheRunNotFoldedWithoutIt() {
        Engine plusFive = new Engine(new Host(java.time.Clock.systemUTC(), java.time.ZoneOffset.ofHours(5), Diagnostics.discard()),
                Limits.defaults());
        String twoForms = "count(distinct-values((xs:dateTime('2000-01-01T05:00:00'), xs:dateTime('2000-01-01T00:00:00Z'))))";
        Program p = plusFive.compile(Source.xpath(twoForms, Map.of(), Files.none(), Options.defaults()));
        assertThat(p.run(Input.absent(), Want.strings(2), Bindings.none())).containsExactly("1");
    }

    @Test
    void aTypeErrorIsXptyAndAnErrorOfAFunctionIsDynamic() {
        RunError type = catchThrowableOfType(RunError.class,
                () -> compile("let $x := (1, 2) return $x + 1").run(Input.absent(), Want.strings(2), Bindings.none()));
        assertThat(type.kind()).isEqualTo(RunError.Kind.TYPE);
        RunError function = catchThrowableOfType(RunError.class,
                () -> compile("let $f := function() { 1 } return data($f)").run(Input.absent(), Want.strings(2), Bindings.none()));
        assertThat(function.code()).isEqualTo(new QName(ERR, "FOTY0013"));
        assertThat(function.kind()).isEqualTo(RunError.Kind.DYNAMIC);
    }

    @Test
    void anErrorInABindingsExpressionIsPlacedInThatExpressionNotInTheProgram() {
        Program p = Raw.compile(engine, "1 +\n  $x", Map.of(), List.of("x"));
        RunError parse = catchThrowableOfType(RunError.class, () -> p.run(Input.absent(), Want.strings(2),
                Bindings.builder().param("x", "(1,\n 2 +)").build()));
        assertThat(parse.code()).isEqualTo(new QName(ERR, "XPST0003"));
        assertThat(parse.where()).contains(new Where("binding:x", 2, 5));
        RunError division = catchThrowableOfType(RunError.class, () -> p.run(Input.absent(), Want.strings(2),
                Bindings.builder().param("x", "1 div 0").build()));
        assertThat(division.code()).isEqualTo(new QName(ERR, "FOAR0001"));
        assertThat(division.where()).contains(new Where("binding:x", 1, 3));
        assertThat(p.run(Input.absent(), Want.strings(2), Bindings.builder().param("x", "2").build())).containsExactly("3");
    }
}
