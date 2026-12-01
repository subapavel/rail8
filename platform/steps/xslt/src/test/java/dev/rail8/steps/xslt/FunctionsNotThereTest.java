package dev.rail8.steps.xslt;

import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.XPathCompiler;
import net.sf.saxon.s9api.XdmNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.xml.transform.stream.StreamSource;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A function off the list does not build, in whatever way it is named and wherever it stands: in a template, a global
 * variable, a pattern, an attribute value template, {@code use-when}, a static variable and a shadow attribute, in a
 * module of every version, and in every kind of expression. The build error is Rail8's own and names the function;
 * nothing was opened. A permitted function taken as an item answers what its call answers.
 */
class FunctionsNotThereTest {

    static final String FN = "http://www.w3.org/2005/xpath-functions";

    /**
     * A function off the list, its arguments, and what kind of file it reads when it reads one: {@code null} when it
     * takes no address. {@code %s} in an argument stands for the address of the file, as a string literal.
     */
    record Off(String name, String kind, boolean stylesheetOnly, String... args) {
        int arity() { return args.length; }
    }

    static final List<Off> OFF = List.of(
            new Off("doc", "xml", false, "%s"),
            new Off("doc-available", "xml", false, "%s"),
            new Off("document", "xml", true, "%s"),
            new Off("collection", "dir", false, "%s"),
            new Off("uri-collection", "dir", false, "%s"),
            new Off("unparsed-text", "xml", false, "%s"),
            new Off("unparsed-text-lines", "xml", false, "%s"),
            new Off("unparsed-text-available", "xml", false, "%s"),
            new Off("json-doc", "json", false, "%s"),
            new Off("transform", "xsl", false,
                    "map{'stylesheet-location':%s,'initial-template':QName('http://www.w3.org/1999/XSL/Transform','initial-template')}"),
            new Off("load-xquery-module", "xq", false, "'urn:m'", "map{'location-hints':%s}"),
            new Off("function-lookup", null, false, "QName('" + FN + "','true')", "0"),
            new Off("parse-xml-fragment", null, false, "'<a/>'"),
            new Off("environment-variable", null, false, "'PATH'"),
            new Off("available-environment-variables", null, false),
            new Off("unparsed-entity-uri", null, true, "'e'"),
            new Off("unparsed-entity-uri", null, true, "'e'", "parse-xml('<a/>')"));

    /** Off the list in an expression only. */
    static final List<Off> OFF_IN_AN_EXPRESSION = List.of(
            new Off("static-base-uri", null, false),
            new Off("system-property", null, true, "'Q{http://www.w3.org/1999/XSL/Transform}version'"),
            new Off("available-system-properties", null, true));

    /** The ways of naming a function, each an expression of the items the function answers. */
    static final List<Function<String[], String>> WAYS = List.of(
            n -> n[0] + "(" + args(n, 0) + ")",
            n -> n[0] + "#" + (n.length - 1) + "(" + args(n, 0) + ")",
            n -> n.length < 2 ? null : n[1] + " => " + n[0] + "(" + args(n, 1) + ")",
            n -> n.length < 2 ? null : n[0] + "(?" + (n.length > 2 ? ", " + args(n, 1) : "") + ")(" + n[1] + ")",
            n -> "Q{" + FN + "}" + n[0] + "(" + args(n, 0) + ")");

    /** {@code named}'s arguments from the {@code from}th on, separated by commas. */
    private static String args(String[] named, int from) {
        return String.join(", ", List.of(named).subList(1 + from, named.length));
    }

    /** The places of a stylesheet, each a stylesheet's body around an expression of items. */
    static final List<Function<String, String>> PLACES = List.of(
            call -> "<xsl:template match='/'><xsl:value-of select=\"" + shown(call) + "\"/></xsl:template>",
            call -> "<xsl:variable name='g' select=\"" + shown(call) + "\"/><xsl:template match='/'><xsl:value-of select='$g'/></xsl:template>",
            call -> "<xsl:template match='/'><xsl:apply-templates/></xsl:template><xsl:template match=\"*[exists(" + call + ")]\">hit</xsl:template>",
            call -> "<xsl:template match='/'><out a=\"{" + shown(call) + "}\"/></xsl:template>",
            call -> "<xsl:template match='/' use-when=\"exists(" + call + ")\">yes</xsl:template>"
                    + "<xsl:template match='/' use-when=\"not(exists(" + call + "))\">no</xsl:template>",
            call -> "<xsl:variable name='s' static='yes' select=\"" + shown(call) + "\"/><xsl:template match='/'><xsl:value-of select='$s'/></xsl:template>",
            call -> "<xsl:template match='/'><xsl:sequence _select=\"{if (exists(" + call + ")) then '1' else '2'}\"/></xsl:template>");

    /** The first of the places that are static expressions. */
    static final int STATIC = 4;

    static final String[] VERSIONS = {"1.0", "3.0", "4.0"};

    private static String shown(String call) { return "serialize(" + call + ", map{'method':'adaptive'})"; }

    static String stylesheet(String version, String body) {
        return "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='" + version + "'>" + body.replace("<a/>", "&lt;a/>") + "</xsl:stylesheet>";
    }

    @TempDir Path tmp;
    Flow flow;

    Flow flow() {
        if (flow == null) flow = new Flow(tmp);
        return flow;
    }

    @AfterEach
    void close() throws IOException {
        if (flow != null) flow.close();
    }

    /** The addresses a function that reads is given: the outside file, the inside file, a URL at the socket. */
    List<String> targets(Off off, boolean inAnExpression) {
        if (off.kind() == null) return java.util.Collections.singletonList(null);
        String file = off.kind().equals("dir") ? "inside-dir/" : "inside." + off.kind();
        String outside = off.kind().equals("dir") ? "outside-dir/" : "outside." + off.kind();
        String inside = inAnExpression ? flow().dir.resolve(file).toUri().toString() : file;
        return List.of(flow().root.resolve(outside).toUri().toString(), inside, flow().socketUrl(outside));
    }

    /** {@code off}'s name and arguments, the target put in. */
    static String[] named(Off off, String name, String target) {
        String[] named = new String[off.arity() + 1];
        named[0] = name;
        for (int i = 0; i < off.arity(); i++) named[i + 1] = target == null ? off.args()[i] : off.args()[i].replace("%s", "'" + target + "'");
        return named;
    }

    /** Every stylesheet of the matrix, as {@code [description, text, function display name, arity]}. */
    List<String[]> stylesheets() {
        List<String[]> all = new ArrayList<>();
        for (Off off : OFF) {
            for (String target : targets(off, false)) {
                for (Function<String[], String> way : WAYS) {
                    String call = way.apply(named(off, off.name(), target));
                    if (call == null) continue;
                    for (int p = 0; p < PLACES.size(); p++) {
                        if (off.stylesheetOnly() && p >= STATIC) continue;   // a static expression has the functions of XPath only
                        for (String version : VERSIONS) {
                            all.add(new String[] {"version " + version + ", place " + p + ": " + call,
                                    stylesheet(version, PLACES.get(p).apply(call)), off.name(), String.valueOf(off.arity())});
                        }
                    }
                }
            }
        }
        return all;
    }

    /** The first test: a module of version 1.0 that calls a function off the list does not build. */
    @Test
    void aModuleOfVersionOneThatCallsAFunctionOffTheListDoesNotBuild() {
        Flow f = flow();
        f.module("x.xsl", stylesheet("1.0", "<xsl:template match='/'><xsl:value-of select=\"doc('" + f.root.resolve("outside.xml").toUri() + "')\"/></xsl:template>"));
        String m = f.buildError("x.xsl");
        assertTrue(m.contains("rail8:///x.xsl " + Flow.function("doc", 1)), m);
        f.nothingOpened("version 1.0");
    }

    @Test
    void everyFunctionOffTheListInEveryWayAndPlaceDoesNotBuildAndOpensNothing() {
        Flow f = flow();
        List<String> wrong = new ArrayList<>();
        for (String[] s : stylesheets()) {
            f.module("x.xsl", s[1]);
            String m;
            try {
                m = f.buildError("x.xsl");
            } catch (AssertionError built) {
                wrong.add(s[0] + " -> " + built.getMessage());
                continue;
            }
            String expected = "rail8:///x.xsl " + Flow.function(s[2], Integer.parseInt(s[3]));
            if (!m.contains(expected) || !m.contains(Flow.step("x.xsl").toString())) wrong.add(s[0] + " -> not Rail8's error naming it: " + m);
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases, first: " + String.join("\n", wrong.subList(0, Math.min(10, wrong.size()))));
        f.nothingOpened("every function off the list");
    }

    @Test
    void everyFunctionOffTheListOfAnExpressionDoesNotBuildInAnyKindOfExpression() {
        Flow f = flow();
        List<Off> off = new ArrayList<>(OFF.stream().filter(o -> !o.stylesheetOnly()).toList());
        off.addAll(OFF_IN_AN_EXPRESSION);
        List<String> wrong = new ArrayList<>();
        for (Off o : off) {
            for (String target : targets(o, true)) {
                for (Function<String[], String> way : WAYS) {
                    String call = way.apply(named(o, o.name(), target));
                    if (call == null) continue;
                    List<Runnable> kinds = List.of(
                            () -> f.xpath.predicate("exists(" + call + ")", f.resources()),
                            () -> f.xpath.value(shown(call), f.resources()),
                            () -> f.xpath.parts("if (exists(" + call + ")) then /* else /*", f.resources()));
                    for (int k = 0; k < kinds.size(); k++) {
                        try {
                            kinds.get(k).run();
                            wrong.add("kind " + k + ": " + call + " -> built");
                        } catch (IllegalArgumentException x) {
                            if (!x.getMessage().contains(Flow.function(o.name(), o.arity()))) wrong.add("kind " + k + ": " + call + " -> not Rail8's error: " + x.getMessage());
                        }
                    }
                }
            }
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases, first: " + String.join("\n", wrong.subList(0, Math.min(10, wrong.size()))));
        f.nothingOpened("every function off the list of an expression");
    }

    /**
     * The clock, its time zone and the default language are not in a static expression, nor a function that takes one
     * of them when it is given no value for it; in a template they answer.
     */
    @Test
    void theClockTheTimeZoneAndTheDefaultLanguageDoNotBuildInAStaticExpression() {
        Flow f = flow();
        Map<String, String> clock = new java.util.TreeMap<>(Map.of("current-dateTime", "current-dateTime()", "current-date", "current-date()",
                "current-time", "current-time()", "implicit-timezone", "implicit-timezone()", "default-language", "default-language()",
                "adjust-dateTime-to-timezone", "adjust-dateTime-to-timezone(())", "adjust-date-to-timezone", "adjust-date-to-timezone(())",
                "adjust-time-to-timezone", "adjust-time-to-timezone(())", "random-number-generator", "random-number-generator()"));
        List<String> wrong = new ArrayList<>();
        for (String name : clock.keySet()) {
            String call = clock.get(name);
            int arity = call.endsWith("()") && !call.endsWith("(())") ? 0 : 1;
            for (int p = 4; p <= 6; p++) {
                f.module("x.xsl", stylesheet("3.0", PLACES.get(p).apply(call)));
                String m;
                try {
                    m = f.buildError("x.xsl");
                } catch (AssertionError built) {
                    wrong.add(name + " in place " + p + " built");
                    continue;
                }
                if (!m.contains("rail8:///x.xsl " + Flow.function(name, arity))) wrong.add(name + "#" + arity + " in place " + p + ": " + m);
            }
        }
        f.module("x.xsl", stylesheet("3.0", "<xsl:template match='/' use-when=\"exists(random-number-generator(()))\"/>"));
        String seed = f.buildError("x.xsl");
        if (!seed.contains(Flow.function("random-number-generator", 1))) wrong.add("random-number-generator#1 in use-when: " + seed);
        f.module("x.xsl", stylesheet("3.0", "<xsl:variable name='s' static='yes' select=\"string(current-date#0())\"/>"
                + "<xsl:template match='/'><xsl:value-of select='$s'/></xsl:template>"));
        String m = f.buildError("x.xsl");
        if (!m.contains(Flow.function("current-date", 0))) wrong.add("current-date#0 in a static variable: " + m);
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));

        f.module("t.xsl", stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>"
                + "<xsl:value-of select=\"current-dateTime() instance of xs:dateTime, current-date() instance of xs:date,"
                + " current-time() instance of xs:time, implicit-timezone() instance of xs:dayTimeDuration, default-language() instance of xs:language\""
                + " xmlns:xs='http://www.w3.org/2001/XMLSchema'/></xsl:template>"));
        assertEquals("true true true true true", f.run(f.build("t.xsl")), "in a template the five answer at the message");
    }

    /** A key whose {@code use} reads a document does not build, naming the function. */
    @Test
    void aKeyThatReadsDoesNotBuild() {
        Flow f = flow();
        f.module("k.xsl", stylesheet("3.0", "<xsl:key name='k' match='*' use=\"doc('inside.xml')\"/><xsl:template match='/'>"
                + "<xsl:value-of select=\"count(key('k', 'a'))\"/></xsl:template>"));
        String m = f.buildError("k.xsl");
        assertTrue(m.contains("rail8:///k.xsl " + Flow.function("doc", 1)), m);
    }

    /**
     * A static expression is evaluated at one fixed instant in UTC, whatever the node's time zone: a comparison of a
     * date and time without a zone with one that has a zone answers the same in {@code use-when}, in a static variable
     * and in a shadow attribute under two time zones of the JVM.
     */
    @Test
    void aStaticExpressionAnswersTheSameUnderEveryTimeZoneOfTheNode() {
        Flow f = flow();
        String compare = "xs:dateTime('2020-01-01T00:00:00') lt xs:dateTime('2020-01-01T00:00:00Z')";
        String module = "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' xmlns:xs='http://www.w3.org/2001/XMLSchema' version='3.0'>"
                + "<xsl:variable name='v' static='yes' select=\"" + compare + "\"/><xsl:output method='text'/>"
                + "<xsl:template match='/' use-when=\"" + compare + "\">before|<xsl:value-of select='$v' _separator=\"{" + compare + "}\"/></xsl:template>"
                + "<xsl:template match='/' use-when=\"not(" + compare + ")\">same|<xsl:value-of select='$v, $v' _separator=\"{" + compare + "}\"/></xsl:template>"
                + "</xsl:stylesheet>";
        java.util.TimeZone node = java.util.TimeZone.getDefault();
        List<String> answers = new ArrayList<>();
        try {
            for (String zone : List.of("UTC", "Asia/Tokyo", "America/Los_Angeles")) {
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(zone));
                f.module(zone.replace('/', '-') + ".xsl", module);
                answers.add(zone + " " + f.run(f.build(zone.replace('/', '-') + ".xsl")));
            }
        } finally {
            java.util.TimeZone.setDefault(node);
        }
        assertEquals(List.of("UTC same|falsefalsefalse", "Asia/Tokyo same|falsefalsefalse", "America/Los_Angeles same|falsefalsefalse"), answers);
    }

    /**
     * The processor's clock for static expressions is a field Rail8 fixes: where a module's parse feeds no filter whose
     * clock can be fixed, the parse fails and the build records why, in that module.
     */
    @Test
    void whereTheStaticClockCannotBeFixedTheBuildFails() throws Exception {
        Flow f = flow();
        String module = stylesheet("3.0", "<xsl:template match='/'>ok</xsl:template>");
        f.module("clock.xsl", module);
        byte[] bytes = module.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (BuildScope scope = new BuildScope(f.resources(), f.dir.resolve("clock.xsl"), bytes)) {
            ModuleReader reader = new ModuleReader();
            reader.setContentHandler(new org.xml.sax.helpers.DefaultHandler());
            org.xml.sax.InputSource source = new org.xml.sax.InputSource(new java.io.ByteArrayInputStream(bytes));
            source.setSystemId(scope.principal());
            try {
                reader.parse(source);
                throw new AssertionError("a module was parsed with a clock that is not fixed");
            } catch (org.xml.sax.SAXException refused) {
                assertEquals(ModuleReader.NO_STATIC_CLOCK, refused.getMessage());
            }
            assertEquals(new Refusals.Refusal("rail8:///clock.xsl", ModuleReader.NO_STATIC_CLOCK), scope.first());
        }
    }

    @Test
    void aPermittedFunctionTakenAsAnItemAnswersWhatItsCallAnswers() {
        Flow f = flow();
        f.module("items.xsl", stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>"
                + "<xsl:value-of select=\"string(static-base-uri#0()), string(static-base-uri()), string(position#0()),"
                + " current-dateTime#0() eq current-dateTime(), upper-case#1(/Invoice/Currency) eq upper-case(/Invoice/Currency)\"/>"
                + "</xsl:template>"));
        assertEquals("rail8:///items.xsl rail8:///items.xsl 1 true true", f.run(f.build("items.xsl")));
        String key = f.xpath.value("string-join((concat#2('a', /Invoice/Id), string(current-dateTime#0() eq current-dateTime())), ' ')", f.resources())
                .apply(f.message()).orElseThrow();
        assertEquals("a4711 true", key, "in an expression too");
    }

    /**
     * The fixtures are well-typed and do what they say on the processor without the lists: each stylesheet of the
     * matrix compiles on a plain Saxon-HE, and one that reads the outside file reads it.
     */
    @Test
    void theFixturesCompileOnThePlainProcessorAndTheOutsideReadsRead() throws Exception {
        Processor plain = new Processor(false);
        String base = flow().dir.resolve("x.xsl").toUri().toString();
        XdmNode invoice = plain.newDocumentBuilder().build(new StreamSource(new StringReader(Flow.INVOICE)));
        List<String> wrong = new ArrayList<>();
        int read = 0;
        for (String[] s : stylesheets()) {
            if (s[0].contains("http://127.0.0.1")) continue;   // the same text as the outside file's, but for the address
            try {
                var t = plain.newXsltCompiler().compile(new StreamSource(new StringReader(s[1]), base)).load30();
                if (!s[2].equals("load-xquery-module")) {
                    StringWriter out = new StringWriter();
                    t.setGlobalContextItem(invoice);
                    t.applyTemplates(invoice, plain.newSerializer(out));
                    if (out.toString().contains(Flow.SECRET)) read++;
                }
            } catch (Exception x) {
                // the processor binds and calls these and then fails by itself: Saxon-HE has no query library, and
                // its static collection() fails inside the processor before it lists anything
                boolean calledAndFailed = s[2].equals("load-xquery-module") && x.getMessage().contains("requires Saxon-EE")
                        || s[2].equals("collection") && x instanceof ClassCastException;
                if (!calledAndFailed) wrong.add(s[0] + " -> " + x.getMessage());
            }
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " fixtures fail on the plain processor, first: " + String.join("\n", wrong.subList(0, Math.min(10, wrong.size()))));
        assertTrue(read > 100, "the fixtures that show what they read showed the outside file " + read + " times");
        XPathCompiler expressions = plain.newXPathCompiler();
        List<Off> inExpressions = new ArrayList<>(OFF.stream().filter(o -> !o.stylesheetOnly()).toList());
        inExpressions.add(OFF_IN_AN_EXPRESSION.get(0));
        for (Off o : inExpressions) {
            for (String target : targets(o, true)) {
                for (Function<String[], String> way : WAYS) {
                    String call = way.apply(named(o, o.name(), target));
                    if (call != null) expressions.compile(shown(call));
                }
            }
        }
    }
}
