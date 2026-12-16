package dev.rail8.xslt.types;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.regex.RegexLimits;
import dev.rail8.xslt.regex.RegexRun;
import dev.rail8.xslt.schema.XsdVersion;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xpath.Ast;
import dev.rail8.xslt.xpath.StaticContext;
import dev.rail8.xslt.xpath.XPathParser;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * The QT3 set {@code prod-CastExpr.derived}: the cases whose expression is a cast of a literal (by {@code cast as},
 * {@code castable as} or a constructor function, nested or negated) to a type of the value's own primitive, or of a
 * string to any type, are run through the parser and {@link SimpleTypes#cast}; each must meet its expected result. A case
 * that needs more of XPath (a variable, a function other than a constructor, a cast from one primitive to another, an
 * imported schema, an assertion written in XPath) is counted and left to the evaluator. A case that depends on one
 * version of XML Schema runs with the built-in types of that version.
 */
class CastSuiteIT {

    private static final String QT3 = "http://www.w3.org/2010/09/qt-fots-catalog";
    private static final RegexRun RUN = new RegexRun(RegexLimits.defaults(), units -> { });

    private final Path root = Path.of(System.getProperty("xslt.root", ".."));
    private final Path suite = Path.of(System.getProperty("w3c.suites", root.resolve("w3c/target/w3c").toString())).resolve("qt3");

    /** A construct the cast library does not run; the evaluator does. */
    private static final class NotHere extends RuntimeException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        NotHere(String what) { super(what, null, false, false); }
    }

    @Test
    void derivedCastsMeetTheirExpectedResults() throws Exception {
        Path file = suite.resolve("prod/CastExpr.derived.xml");
        assertThat(file).as("the QT3 suite, fetched at its pinned commit").exists();
        var factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        Element set = factory.newDocumentBuilder().parse(file.toFile()).getDocumentElement();
        Map<String, String> failures = new TreeMap<>();
        List<String> passed = new ArrayList<>();
        Map<String, String> elsewhere = new TreeMap<>();
        for (Element c : children(set, "test-case")) {
            String name = c.getAttribute("name");
            XsdVersion version = XsdVersion.V1_1;
            String why = null;
            for (Element d : children(c, "dependency")) {
                if ("xsd-version".equals(d.getAttribute("type"))) version = "1.0".equals(d.getAttribute("value").trim()) ? XsdVersion.V1_0 : XsdVersion.V1_1;
                else if (!"spec".equals(d.getAttribute("type"))) why = "needs " + d.getAttribute("type") + " " + d.getAttribute("value");
            }
            if (!children(c, "environment").isEmpty()) why = "needs an environment";
            Object result;
            try {
                if (why != null) throw new NotHere(why);
                result = run(children(c, "test").getFirst().getTextContent(), version);
            } catch (NotHere e) {
                elsewhere.put(name, e.getMessage());
                continue;
            }
            Element expected = firstChild(children(c, "result").getFirst());
            try {
                String broken = meets(expected, result, version);
                if (broken == null) passed.add(name);
                else failures.put(name, broken);
            } catch (NotHere e) {
                elsewhere.put(name, e.getMessage());
            }
        }
        System.out.printf("prod-CastExpr.derived: %d cases run here, %d passed; %d left to the evaluator%n",
                passed.size() + failures.size(), passed.size(), elsewhere.size());
        assertThat(failures).isEmpty();
        assertThat(passed).hasSizeGreaterThanOrEqualTo(76);
    }

    /** The value of the expression, or the error it raises. */
    private static Object run(String text, XsdVersion version) {
        Ast ast;
        try {
            ast = XPathParser.parse(text, StaticContext.xpath(Map.of()));
        } catch (XdmError e) {
            throw new NotHere("does not parse: " + e.getMessage());
        }
        try {
            return eval(ast, version);
        } catch (XdmError e) {
            return e;
        }
    }

    private static Object eval(Ast ast, XsdVersion version) {
        return switch (ast) {
            case Ast.Literal l -> l.value();
            case Ast.Unary u when u.operand() instanceof Ast.Literal l -> u.minus() ? negate(l.value()) : l.value();
            case Ast.Call c when Namespaces.XS.equals(c.name().uri()) && c.args().size() == 1 -> {
                BuiltInType t = BuiltInType.named(c.name());
                if (t == null) throw new NotHere("constructor " + c.name());
                yield cast(t, eval(c.args().getFirst(), version), version);
            }
            case Ast.CastAs c -> cast(c.type(), eval(c.operand(), version), version);
            case Ast.CastableAs c -> {
                try {
                    cast(c.type(), eval(c.operand(), version), version);
                    yield true;
                } catch (XdmError e) {
                    yield false;
                }
            }
            default -> throw new NotHere(ast.getClass().getSimpleName());
        };
    }

    private static Object negate(AtomicValue v) {
        return switch (v) {
            case IntegerValue i -> IntegerValue.of(i.bigValue().negate());
            case DecimalValue d -> DecimalValue.of(d.value().negate());
            case DoubleValue d -> DoubleValue.of(-d.value());
            default -> throw new NotHere("negation of " + v.type());
        };
    }

    private static Object cast(BuiltInType t, Object value, XsdVersion version) {
        if (!(value instanceof AtomicValue v)) throw new NotHere("a cast of " + value);
        BuiltInType from = v.type().primitive();
        boolean literal = from == BuiltInType.STRING || from == BuiltInType.UNTYPED_ATOMIC;
        if (!literal && from != t.primitive()) throw new NotHere("a cast from " + from + " to " + t.primitive());
        return SimpleTypes.cast(SimpleTypes.builtIn(t, version), v, null, RUN);
    }

    /** Why {@code result} does not meet {@code expected}; null when it does. */
    private static String meets(Element expected, Object result, XsdVersion version) {
        String what = expected.getLocalName();
        return switch (what) {
            case "error" -> result instanceof XdmError e && e.code().local().equals(expected.getAttribute("code"))
                    ? null : "expected " + expected.getAttribute("code") + ", got " + shown(result);
            case "assert-string-value" -> result instanceof AtomicValue v && v.stringValue().equals(expected.getTextContent())
                    ? null : "expected the string '" + expected.getTextContent() + "', got " + shown(result);
            case "assert-true" -> Boolean.TRUE.equals(result) ? null : "expected true, got " + shown(result);
            case "assert-false" -> Boolean.FALSE.equals(result) ? null : "expected false, got " + shown(result);
            case "assert-eq", "assert-deep-eq" -> {
                Object want = run(expected.getTextContent(), version);
                yield result instanceof AtomicValue v && want instanceof AtomicValue w && Values.equal(v, w)
                        ? null : "expected " + shown(want) + ", got " + shown(result);
            }
            case "any-of" -> {
                List<String> reasons = new ArrayList<>();
                for (Element e : elements(expected)) {
                    String reason;
                    try {
                        reason = meets(e, result, version);
                    } catch (NotHere n) {
                        reason = n.getMessage();
                    }
                    if (reason == null) yield null;
                    reasons.add(reason);
                }
                yield String.join("; ", reasons);
            }
            default -> throw new NotHere("the assertion " + what);
        };
    }

    private static String shown(Object result) {
        return result instanceof XdmError e ? "the error " + e.code().local() : String.valueOf(result);
    }

    private static List<Element> children(Element parent, String local) {
        List<Element> found = new ArrayList<>();
        for (Element e : elements(parent)) if (QT3.equals(e.getNamespaceURI()) && local.equals(e.getLocalName())) found.add(e);
        return found;
    }

    private static List<Element> elements(Element parent) {
        List<Element> found = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) if (n instanceof Element e) found.add(e);
        return found;
    }

    private static Element firstChild(Element parent) { return elements(parent).getFirst(); }
}
