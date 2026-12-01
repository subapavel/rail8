package dev.rail8.steps.xslt;

import net.sf.saxon.lib.NamespaceConstant;
import net.sf.saxon.s9api.Processor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.xml.transform.stream.StreamSource;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each module is checked as the compiler receives it, the principal one, an included and an imported one and what an
 * entity brings in alike: its outermost element is an XSLT element, its XSLT elements are on the list, it holds no
 * refused attribute and nothing of a namespace of the vendor, and the branch {@code use-when} discards names no
 * function off the list. Such a module does not build, with Rail8's error naming the module and what it used.
 */
class ModuleCheckTest {

    static final String XSL = "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0'>";

    /** A refused element or attribute: the body of a template that uses it, and what the error names. */
    record Refused(String body, String named, String toplevel) { }

    static final List<Refused> REFUSED = List.of(
            new Refused("<xsl:source-document href='inside.xml'><xsl:value-of select='.'/></xsl:source-document>",
                    "uses the element xsl:source-document", null),
            new Refused("<xsl:result-document href='out.xml'><a/></xsl:result-document>", "uses the element xsl:result-document", null),
            new Refused("<xsl:evaluate xpath=\"'1 + 1'\"/>", "uses the element xsl:evaluate", null),
            new Refused(null, "uses the element xsl:use-package", "<xsl:use-package name='urn:p'/>"),
            new Refused(null, "uses the element xsl:import-schema", "<xsl:import-schema namespace='urn:s' schema-location='s.xsd'/>"),
            new Refused("<xsl:merge><xsl:merge-source for-each-source=\"'inside.xml'\" select='*'><xsl:merge-key select='.'/></xsl:merge-source>"
                    + "<xsl:merge-action><xsl:sequence select='current-merge-group()'/></xsl:merge-action></xsl:merge>",
                    "uses the attribute for-each-source of xsl:merge-source", null),
            new Refused("<xsl:merge><xsl:merge-source _for-each-source=\"{&quot;'inside.xml'&quot;}\" select='*'><xsl:merge-key select='.'/>"
                    + "</xsl:merge-source><xsl:merge-action><xsl:sequence select='current-merge-group()'/></xsl:merge-action></xsl:merge>",
                    "uses the attribute _for-each-source of xsl:merge-source", null),
            new Refused(null, "uses the attribute parameter-document of xsl:output", "<xsl:output parameter-document='params.xml'/>"),
            new Refused(null, "uses the attribute _parameter-document of xsl:output", "<xsl:output _parameter-document='params.xml'/>"));

    static final String NOT_AVAILABLE = ", which is not available";

    /** Every namespace of the vendor that the pinned processor names. */
    static final List<String> VENDOR = List.of(NamespaceConstant.SAXON, NamespaceConstant.SAXON_XSLT_EXPORT, NamespaceConstant.SQL,
            NamespaceConstant.JAVA_TYPE, NamespaceConstant.DOT_NET_TYPE, NamespaceConstant.ANONYMOUS, NamespaceConstant.SCM,
            NamespaceConstant.OBJECT_MODEL_SAXON, NamespaceConstant.OBJECT_MODEL_DOT_NET_DOM, NamespaceConstant.OBJECT_MODEL_DOMINO,
            NamespaceConstant.SAXON_CONFIGURATION, NamespaceConstant.GLOBAL_JS, NamespaceConstant.IXSL);

    @TempDir Path tmp;
    Flow flow;

    @BeforeEach
    void flow() {
        flow = new Flow(tmp);
        flow.module("params.xml", "<serialization-parameters xmlns='http://www.w3.org/2010/xslt-xquery-serialization'><indent value='yes'/>"
                + "</serialization-parameters>");
    }

    @AfterEach
    void close() throws IOException { flow.close(); }

    static String template(String body) { return "<xsl:template match='/'>" + body + "</xsl:template>"; }

    /** {@code r} in a template, or at the top level. */
    static String placed(Refused r) { return r.body() != null ? template(r.body()) : r.toplevel(); }

    /** {@code r} in a branch that {@code use-when} discards. */
    static String discarded(Refused r) {
        return r.body() != null ? "<xsl:template match='/' use-when='false()'>" + r.body() + "</xsl:template>"
                : r.toplevel().replaceFirst("/>$", " use-when='false()'/>");
    }

    List<String> wrong = new ArrayList<>();

    void expect(String path, String module, String diagnostic) {
        String m;
        try {
            m = flow.buildError(path);
        } catch (AssertionError built) {
            wrong.add(path + " -> " + built.getMessage());
            return;
        }
        if (!m.contains(module + " " + diagnostic) || !m.contains(Flow.step(path).toString())) wrong.add(path + " -> " + m);
    }

    void done() {
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
    }

    @Test
    void aRefusedElementOrAttributeDoesNotBuildWhereverTheCompilerReceivesIt() {
        for (int i = 0; i < REFUSED.size(); i++) {
            Refused r = REFUSED.get(i);
            String diagnostic = r.named() + NOT_AVAILABLE;
            flow.module("p" + i + ".xsl", XSL + placed(r) + "</xsl:stylesheet>");
            expect("p" + i + ".xsl", "rail8:///p" + i + ".xsl", diagnostic);
            flow.module("inc" + i + ".xsl", XSL + placed(r) + "</xsl:stylesheet>");
            flow.module("i" + i + ".xsl", XSL + "<xsl:include href='inc" + i + ".xsl'/></xsl:stylesheet>");
            expect("i" + i + ".xsl", "rail8:///inc" + i + ".xsl", diagnostic);
            flow.module("m" + i + ".xsl", XSL + "<xsl:import href='inc" + i + ".xsl'/></xsl:stylesheet>");
            expect("m" + i + ".xsl", "rail8:///inc" + i + ".xsl", diagnostic);
            flow.module("frag" + i + ".ent", placed(r));
            flow.module("e" + i + ".xsl", "<!DOCTYPE xsl:stylesheet [<!ENTITY e SYSTEM 'frag" + i + ".ent'>]>" + XSL + "&e;</xsl:stylesheet>");
            expect("e" + i + ".xsl", "rail8:///frag" + i + ".ent", diagnostic);
            flow.module("u" + i + ".xsl", XSL + discarded(r) + "</xsl:stylesheet>");
            expect("u" + i + ".xsl", "rail8:///u" + i + ".xsl", diagnostic);
        }
        done();
    }

    /**
     * A module of a version above 3.0, where the processor passes over an attribute it does not know, holds no attribute
     * its XSLT element does not have either, written or as a shadow attribute, in the module or in one it includes.
     */
    @Test
    void aModuleOfAVersionAboveThreeHoldsNoAttributeItsElementDoesNotHave() throws Exception {
        String xsl = XSL.replace("'3.0'", "'4.0'");
        String written = xsl + "<xsl:template match='/' review-unused='yes'>ok</xsl:template></xsl:stylesheet>";
        String shadow = xsl + "<xsl:template match='/' _review-unused=\"{'yes'}\">ok</xsl:template></xsl:stylesheet>";
        String inXslt = xsl + "<xsl:template match='/'><xsl:value-of select='1 + 1' xsl:unused='example'/></xsl:template></xsl:stylesheet>";
        String inXsltShadow = xsl + "<xsl:template match='/'><xsl:value-of select='1 + 1' xsl:_unused=\"{'example'}\"/></xsl:template></xsl:stylesheet>";
        String onLiteral = xsl + "<xsl:template match='/'><out xsl:unused='example'>ok</out></xsl:template></xsl:stylesheet>";
        String onLiteralShadow = xsl + "<xsl:template match='/'><out xsl:_unused=\"{'example'}\">ok</out></xsl:template></xsl:stylesheet>";
        Processor plain = new Processor(false);
        for (String module : List.of(written, shadow, inXslt, inXsltShadow, onLiteral, onLiteralShadow)) {
            plain.newXsltCompiler().compile(new StreamSource(new StringReader(module), flow.dir.resolve("x.xsl").toUri().toString()));
        }
        flow.module("v4.xsl", written);
        expect("v4.xsl", "rail8:///v4.xsl", "uses the attribute review-unused of xsl:template" + NOT_AVAILABLE);
        flow.module("v4s.xsl", shadow);
        expect("v4s.xsl", "rail8:///v4s.xsl", "uses the attribute _review-unused of xsl:template" + NOT_AVAILABLE);
        flow.module("v4i.xsl", xsl + "<xsl:include href='v4s.xsl'/></xsl:stylesheet>");
        expect("v4i.xsl", "rail8:///v4s.xsl", "uses the attribute _review-unused of xsl:template" + NOT_AVAILABLE);
        flow.module("v4x.xsl", inXslt);
        expect("v4x.xsl", "rail8:///v4x.xsl", "uses the attribute xsl:unused of xsl:value-of" + NOT_AVAILABLE);
        flow.module("v4xs.xsl", inXsltShadow);
        expect("v4xs.xsl", "rail8:///v4xs.xsl", "uses the attribute xsl:_unused of xsl:value-of" + NOT_AVAILABLE);
        flow.module("v4l.xsl", onLiteral);
        expect("v4l.xsl", "rail8:///v4l.xsl", "uses the attribute xsl:unused of out" + NOT_AVAILABLE);
        flow.module("v4ls.xsl", onLiteralShadow);
        expect("v4ls.xsl", "rail8:///v4ls.xsl", "uses the attribute xsl:_unused of out" + NOT_AVAILABLE);
        flow.module("v3x.xsl", inXslt.replace("'4.0'", "'3.0'"));
        expect("v3x.xsl", "rail8:///v3x.xsl", "uses the attribute xsl:unused of xsl:value-of" + NOT_AVAILABLE);
        flow.module("v4ok.xsl", xsl + "<xsl:output method='text'/><xsl:template match='/' _mode=\"{'#default'}\" expand-text='yes'>{1 + 1}"
                + "<out xsl:expand-text='no' xsl:_use-when=\"{'true()'}\" xsl:exclude-result-prefixes='#all'/></xsl:template></xsl:stylesheet>");
        assertEquals("2", flow.run(flow.build("v4ok.xsl")));
        done();
    }

    @Test
    void aModuleWhoseOutermostElementIsNotAnXsltElementDoesNotBuild() {
        String outermost = "has an outermost element that is not an XSLT element";
        String simplified = "<out xsl:version='3.0' xmlns:xsl='" + Flow.XSLT + "'><xsl:value-of select='/Invoice/Id'/></out>";
        String exported = "<package xmlns='http://ns.saxonica.com/xslt/export' version='30' packageVersion='1' saxonVersion='12.4'"
                + " target='HE' targetVersion='1' name='' relocatable='false' implicit='true' dmk=''/>";
        int i = 0;
        for (String module : new String[] {simplified, exported}) {
            flow.module("o" + i + ".xsl", module);
            expect("o" + i + ".xsl", "rail8:///o" + i + ".xsl", outermost);
            flow.module("oi" + i + ".xsl", XSL + "<xsl:include href='o" + i + ".xsl'/></xsl:stylesheet>");
            expect("oi" + i + ".xsl", "rail8:///o" + i + ".xsl", outermost);
            i++;
        }
        done();
    }

    @Test
    void anElementOrAnAttributeOfEachNamespaceOfTheVendorDoesNotBuild() {
        int i = 0;
        for (String ns : VENDOR) {
            flow.module("v" + i + ".xsl", XSL + template("<v:x xmlns:v='" + ns + "'/>") + "</xsl:stylesheet>");
            expect("v" + i + ".xsl", "rail8:///v" + i + ".xsl", "uses the element v:x" + NOT_AVAILABLE);
            flow.module("a" + i + ".xsl", XSL + template("<out v:a='1' xmlns:v='" + ns + "'/>") + "</xsl:stylesheet>");
            expect("a" + i + ".xsl", "rail8:///a" + i + ".xsl", "uses the attribute v:a of out" + NOT_AVAILABLE);
            flow.module("x" + i + ".xsl", XSL + template("<xsl:value-of select='1' v:a='1' xmlns:v='" + ns + "'/>") + "</xsl:stylesheet>");
            expect("x" + i + ".xsl", "rail8:///x" + i + ".xsl", "uses the attribute v:a of xsl:value-of" + NOT_AVAILABLE);
            flow.module("t" + i + ".xsl", "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0' v:a='1' xmlns:v='" + ns + "'/>");
            expect("t" + i + ".xsl", "rail8:///t" + i + ".xsl", "uses the attribute v:a of xsl:stylesheet" + NOT_AVAILABLE);
            i++;
        }
        done();
    }

    @Test
    void aFunctionNameOffTheListInABranchThatUseWhenDiscardsDoesNotBuild() {
        String[] branches = {
                "<xsl:template match='/' use-when='false()'><xsl:value-of select=\"doc('inside.xml')\"/></xsl:template>",
                "<xsl:template match='/' use-when='false()'><xsl:value-of select=\"'a string that says doc(x)'\"/></xsl:template>",
                "<xsl:template match='/' use-when='false()'><out a=\"{unparsed-text('inside.xml')}\"/></xsl:template>",
                "<xsl:template match='/' use-when='false()'>{environment-variable('PATH')}</xsl:template>",
                "<xsl:template match='/' use-when='false()'><xsl:sequence select=\"fn:doc#1\" xmlns:fn='" + FunctionsNotThereTest.FN + "'/></xsl:template>",
                "<xsl:template match='/' use-when='false()'><xsl:sequence select=\"Q{" + FunctionsNotThereTest.FN + "}document('x')\"/></xsl:template>",
                "<xsl:template match='/' use-when='false()'><xsl:sequence select=\"v:eval('1')\" xmlns:v='http://saxon.sf.net/'/></xsl:template>",
                "<xsl:template match='/'><out xsl:use-when='false()'><xsl:value-of select=\"json-doc('inside.json')\"/></out></xsl:template>",
                "<xsl:template match='/' _use-when=\"{'false()'}\"><xsl:value-of select=\"doc('inside.xml')\"/></xsl:template>",
                "<xsl:template match='/'><xsl:sequence use-when='false()' select='concat#1'/>ok</xsl:template>",
                "<xsl:template match='/' use-when='false()'><xsl:sequence select='current-dateTime#1'/></xsl:template>",
                "<xsl:template match='/'><xsl:sequence use-when='false()' select='concat # 1'/>ok</xsl:template>",
                "<xsl:template match='/' use-when='false()'>{concat\n#\t1}</xsl:template>",
                "<xsl:template match='/' use-when='false()'><xsl:sequence select='concat (: a comment :) # (: another :) 1'/></xsl:template>",
                "<xsl:template match='/' use-when='false()'><xsl:sequence select='concat(: a (: nested :) comment :)#1'/></xsl:template>",
                "<xsl:template match='/' use-when='false()'><xsl:value-of select=\"doc (: a comment :) ('inside.xml')\"/></xsl:template>",
                "<xsl:template match='/' use-when='false()'><xsl:sequence select='Q{" + FunctionsNotThereTest.FN + "}concat # 1'/></xsl:template>",
                "<xsl:template match='/' use-when='false()'><xsl:sequence select='doc#99999999999'/></xsl:template>",
                "<xsl:template match='/' use-when='false()'><xsl:value-of select=\"1 -doc('inside.xml')\"/></xsl:template>",
                "<xsl:template match='/' use-when='false()'><xsl:value-of select=\"-doc('inside.xml')\"/></xsl:template>",
                "<xsl:template match='/' use-when='false()'>{2-doc('inside.xml')}</xsl:template>"};
        String[] named = {"doc", "doc", "unparsed-text", "environment-variable", "fn:doc#1", "Q{" + FunctionsNotThereTest.FN + "}document", "v:eval", "json-doc",
                "doc", "concat#1", "current-dateTime#1", "concat#1", "concat#1", "concat#1", "concat#1", "doc", "Q{" + FunctionsNotThereTest.FN + "}concat#1",
                "doc#99999999999", "doc", "doc", "doc"};
        for (int i = 0; i < branches.length; i++) {
            flow.module("b" + i + ".xsl", "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0' expand-text='yes'>" + branches[i] + "</xsl:stylesheet>");
            expect("b" + i + ".xsl", "rail8:///b" + i + ".xsl", "uses the function " + named[i] + NOT_AVAILABLE);
        }
        done();
        flow.module("words.xsl", "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0' expand-text='yes'><xsl:output method='text'/>"
                + "<xsl:template match='/' use-when=\"if (true()) then true() else false()\">"
                + "<xsl:sequence select=\"if (exists(node())) then string(element()[1]) else (1 to 2) ! (. + 1)\"/>|{count(//text())}"
                + "<xsl:sequence use-when='true()' select=\"concat # 2 ('', '') || (let $x-doc := concat#2 return $x-doc('', '') || $ x-doc('', ''))\"/>"
                + "</xsl:template></xsl:stylesheet>");
        assertEquals("4711CZKA-12100B-71350.5|8", flow.run(flow.build("words.xsl")),
                "XPath's own words with a parenthesis and functions on the list pass the check of a branch under use-when");
    }

    @Test
    void elementAvailableAndFunctionAvailableAnswerFalseForWhatIsRefused() {
        flow.module("q.xsl", XSL + "<xsl:output method='text'/>" + template("<xsl:value-of select=\""
                + "element-available('xsl:source-document'), element-available('xsl:result-document'), element-available('xsl:evaluate'),"
                + " element-available('xsl:use-package'), element-available('xsl:import-schema'), element-available('xsl:template'),"
                + " function-available('doc'), function-available('doc', 1), function-available('document'), function-available('Q{http://saxon.sf.net/}eval', 1),"
                + " function-available('environment-variable'), function-available('concat', 3)\"/>") + "</xsl:stylesheet>");
        assertEquals("false false false false false true false false false false false true", flow.run(flow.build("q.xsl")));
        flow.module("s.xsl", XSL + "<xsl:output method='text'/>"
                + "<xsl:template match='/' use-when=\"element-available('xsl:evaluate') or function-available('doc')\">refused answered true</xsl:template>"
                + "<xsl:template match='/' use-when=\"not(element-available('xsl:evaluate') or function-available('doc'))\">ok</xsl:template>"
                + "</xsl:stylesheet>");
        assertEquals("ok", flow.run(flow.build("s.xsl")), "in a static expression too");
    }

    /** The fixtures compile on a plain Saxon-HE, but for the two that need what Saxon-HE lacks: a package, a schema. */
    @Test
    void theFixturesCompileOnThePlainProcessor() {
        Processor plain = new Processor(false);
        String base = flow.dir.resolve("x.xsl").toUri().toString();
        List<String> failed = new ArrayList<>();
        for (Refused r : REFUSED) {
            try {
                plain.newXsltCompiler().compile(new StreamSource(new StringReader(XSL + placed(r) + "</xsl:stylesheet>"), base));
            } catch (Exception x) {
                if (!r.named().contains("use-package") && !r.named().contains("import-schema")) failed.add(r.named() + ": " + x.getMessage());
            }
        }
        assertTrue(failed.isEmpty(), String.join("\n", failed));
    }
}
