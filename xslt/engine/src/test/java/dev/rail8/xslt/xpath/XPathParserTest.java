package dev.rail8.xslt.xpath;

import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.NodeTest;
import dev.rail8.xslt.xdm.Occurrence;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class XPathParserTest {

    private static Ast parse(String text) { return XPathParser.parse(text, StaticContext.xpath(Map.of("p", "urn:p"))); }

    private static XdmError error(String text) { return catchThrowableOfType(XdmError.class, () -> parse(text)); }

    @ParameterizedTest(name = "{0} is {1}")
    @CsvSource(delimiter = '|', value = {
            "for $x in 1 where $x return $x | XPST0003 | 12",
            "for $x in 1 order by $x return $x | XPST0003 | 12",
            "let $x := 1 group by $x return $x | XPST0003 | 12",
            "1 = 2 = 3 | XPST0003 | 6",
            "1 to 2 to 3 | XPST0003 | 7",
            "if(1) | XPST0003 | 5",
            "attribute#0 | XPST0003 | 0",
            "switch(1) | XPST0003 | 0",
            "1div 2 | XPST0003 | 1",
            "q:a | XPST0081 | 0",
            "q:* | XPST0081 | 0",
            "1 cast as xs:anyType | XPST0051 | 10",
            "1 cast as xs:NOTATION | XPST0080 | 10",
            "1 cast as xs:anyAtomicType | XPST0080 | 10",
            "1 instance of xs:none | XPST0051 | 14",
            "1 instance of document(*) | XPST0003 | 22",
            "function($a, $a) { $a } | XQST0039 | 13",
            "processing-instruction('a b') | XPTY0004 | 23",
            "element(a, xs:none) | XPST0008 | 11",
            "schema-element(a) | XPST0008 | 15",
            "concat#99999999999999999999 | FOAR0002 | 7",
            "child::local:b(:ada | XPST0003 | 14",
            "(: a (: nested :) comment :) 1 + | XPST0003 | 32",
            "/Q{ http://www.w3.org/2000/xmlns/}a | XQST0070 | 1",
    })
    void staticErrors(String text, String code, int offset) {
        XdmError e = error(text);
        assertThat(e).as(text).isNotNull();
        assertThat(e.code()).isEqualTo(QName.of(Namespaces.ERR, code));
        assertThat(e.offset()).isEqualTo(offset);
    }

    @Test
    void multiplicationBindsTighterThanAdditionAndBothAreLeftAssociative() {
        Ast.Binary plus = (Ast.Binary) parse("1 + 2 * 3 - 4");
        assertThat(plus.op()).isEqualTo(Op.MINUS);
        Ast.Binary left = (Ast.Binary) plus.left();
        assertThat(left.op()).isEqualTo(Op.PLUS);
        assertThat(((Ast.Binary) left.right()).op()).isEqualTo(Op.MULTIPLY);
    }

    @Test
    void operatorsByLevel() {
        assertThat(((Ast.Binary) parse("1 or 2 and 3")).op()).isEqualTo(Op.OR);
        assertThat(((Ast.Binary) parse("1 = 2 || 3")).op()).isEqualTo(Op.GENERAL_EQ);
        assertThat(((Ast.Binary) parse("1 || 2 to 3")).op()).isEqualTo(Op.CONCAT);
        assertThat(((Ast.Binary) parse("$a | $b intersect $c")).op()).isEqualTo(Op.UNION);
        assertThat(((Ast.Binary) parse("$a ! $b / $c")).op()).isEqualTo(Op.MAP);
    }

    @Test
    void aMinusAfterANameNeedsNoSpaceButIsPartOfIt() {
        assertThat(parse("a-b")).isInstanceOf(Ast.Step.class);
        assertThat(((Ast.Binary) parse("a -b")).op()).isEqualTo(Op.MINUS);
    }

    @Test
    void literals() {
        assertThat(((Ast.Literal) parse("12")).value()).isEqualTo(IntegerValue.of(12));
        assertThat(((Ast.Literal) parse("123456789012345678901234567890")).value().stringValue())
                .isEqualTo("123456789012345678901234567890");
        assertThat(((Ast.Literal) parse("1.50")).value()).isInstanceOf(DecimalValue.class);
        assertThat(((Ast.Literal) parse(".5e1")).value()).isInstanceOf(DoubleValue.class);
        assertThat(((Ast.Literal) parse("'it''s'")).value().stringValue()).isEqualTo("it's");
        assertThat(((Ast.Literal) parse("\"a\"\"b\"")).value()).isInstanceOf(StringValue.class);
    }

    @Test
    void doubleSlashIsTheDescendantOrSelfStep() {
        Ast.Binary path = (Ast.Binary) parse("//a");
        assertThat(path.right()).isEqualTo(new Ast.Step(2, Axis.CHILD, new NodeTest.NameTest("", "a"), List.of()));
        Ast.Binary rootAndAll = (Ast.Binary) path.left();
        assertThat(rootAndAll.left()).isInstanceOf(Ast.Root.class);
        assertThat(((Ast.Step) rootAndAll.right()).axis()).isEqualTo(Axis.DESCENDANT_OR_SELF);
    }

    @Test
    void stepsTakeTheirAxisAndPrincipalNamespace() {
        StaticContext withDefault = StaticContext.xpath(Map.of("", "urn:d"));
        Ast.Step element = (Ast.Step) XPathParser.parse("a", withDefault);
        assertThat(element.test()).isEqualTo(new NodeTest.NameTest("urn:d", "a"));
        Ast.Step attribute = (Ast.Step) XPathParser.parse("@a", withDefault);
        assertThat(attribute.axis()).isEqualTo(Axis.ATTRIBUTE);
        assertThat(attribute.test()).isEqualTo(new NodeTest.NameTest("", "a"));
        assertThat(((Ast.Step) parse("..")).axis()).isEqualTo(Axis.PARENT);
        assertThat(((Ast.Step) parse("ancestor-or-self::p:*")).test()).isEqualTo(new NodeTest.NameTest("urn:p", null));
        assertThat(((Ast.Step) parse("*:a")).test()).isEqualTo(new NodeTest.NameTest(null, "a"));
        assertThat(((Ast.Step) parse("Q{urn:q}a[1][2]")).predicates()).hasSize(2);
        assertThat(((Ast.Step) parse("attribute(*, xs:integer)")).axis()).isEqualTo(Axis.ATTRIBUTE);
        assertThat(((Ast.Step) parse("text()")).test()).isEqualTo(new ItemType.TextTest());
    }

    @Test
    void anArrowIsTheCallItStandsFor() {
        Ast.Call call = (Ast.Call) parse("$s => upper-case() => concat('!')");
        assertThat(call.name()).isEqualTo(QName.of(Namespaces.FN, "concat"));
        assertThat(((Ast.Call) call.args().get(0)).name()).isEqualTo(QName.of(Namespaces.FN, "upper-case"));
        assertThat(parse("$s => $f(1)")).isInstanceOf(Ast.DynamicCall.class);
    }

    @Test
    void lookupsMapsAndArrays() {
        Ast.Lookup lookup = (Ast.Lookup) parse("$m?name");
        assertThat(((Ast.Literal) lookup.key()).value().stringValue()).isEqualTo("name");
        assertThat(((Ast.Lookup) parse("?*")).key()).isNull();
        assertThat(((Ast.Lookup) parse("?*")).base()).isNull();
        assertThat(((Ast.MapConstructor) parse("map{1: 'a', 'b': (2, 3)}")).keys()).hasSize(2);
        assertThat(((Ast.ArrayConstructor) parse("[1, (2, 3)]")).members()).hasSize(2);
        assertThat(((Ast.ArrayConstructor) parse("array{1, 2}")).members()).hasSize(1);
        assertThat(((Ast.Call) parse("map:get(map{}, 1)")).name()).isEqualTo(QName.of(Namespaces.MAP, "get"));
    }

    @Test
    void functionsInlineReferencedAndPartiallyApplied() {
        Ast.InlineFunction f = (Ast.InlineFunction) parse("function($a as xs:integer*, $b) as item()? { $a }");
        assertThat(f.params().get(0).type().occurrence()).isEqualTo(Occurrence.ZERO_OR_MORE);
        assertThat(f.params().get(1).type()).isNull();
        assertThat(f.result().item()).isEqualTo(ItemType.AnyItem.INSTANCE);
        assertThat(((Ast.FunctionRef) parse("fn:concat#3")).arity()).isEqualTo(3);
        assertThat(((Ast.Call) parse("substring(?, 2)")).args().get(0)).isInstanceOf(Ast.Placeholder.class);
    }

    @Test
    void sequenceTypes() {
        Ast.InstanceOf i = (Ast.InstanceOf) parse("$x instance of map(xs:string, array(function(*))+)?");
        assertThat(i.type().occurrence()).isEqualTo(Occurrence.ZERO_OR_ONE);
        assertThat(((Ast.InstanceOf) parse("$x instance of empty-sequence()")).type().item()).isNull();
        assertThat(((Ast.InstanceOf) parse("$x instance of (function() as xs:int)?")).type().item())
                .isInstanceOf(ItemType.FunctionTest.class);
        assertThat(((Ast.CastAs) parse("'1' cast as xs:integer?")).optional()).isTrue();
        assertThat(((Ast.CastableAs) parse("'1' castable as xs:numeric")).type()).isEqualTo(BuiltInType.NUMERIC);
        assertThat(((Ast.InstanceOf) parse("$x instance of document-node(element(a))")).type().item())
                .isInstanceOf(ItemType.DocumentTest.class);
    }

    @Test
    void forLetSomeEveryIf() {
        Ast.Flwor f = (Ast.Flwor) parse("for $a in 1, $b in 2 return $a");
        assertThat(f.clauses()).hasSize(2);
        assertThat(((Ast.Flwor) parse("let $a := 1, $b := $a return $b")).clauses().get(1)).isInstanceOf(Ast.Let.class);
        assertThat(((Ast.Quantified) parse("every $a in 1 satisfies $a")).every()).isTrue();
        assertThat(parse("if (1) then 2 else 3")).isInstanceOf(Ast.If.class);
        assertThat(parse("for")).isInstanceOf(Ast.Step.class);
    }

    @Test
    void lineAndColumnCountEachKindOfLineEnd() {
        assertThat(XPathParser.lineAndColumn("a\nb\r\nc\rd", 7)).containsExactly(4, 1);
        assertThat(XPathParser.lineAndColumn("abc", 2)).containsExactly(1, 3);
        assertThat(XPathParser.lineAndColumn("'\uD83D\uDE00' +", 4)).as("a surrogate pair is one character").containsExactly(1, 4);
    }
}
