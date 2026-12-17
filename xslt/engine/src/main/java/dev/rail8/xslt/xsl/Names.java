package dev.rail8.xslt.xsl;

import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xdm.XmlChars;
import java.util.Map;

import dev.rail8.xslt.xdm.QName;

/** The namespaces and names the XSLT front end reads. */
final class Names {

    private Names() { }

    static final String XSL = "http://www.w3.org/1999/XSL/Transform";
    static final String XML_NS = "http://www.w3.org/XML/1998/namespace";
    static final String XS = "http://www.w3.org/2001/XMLSchema";
    static final String FN = "http://www.w3.org/2005/xpath-functions";
    static final String ERR = "http://www.w3.org/2005/xqt-errors";
    static final String XMLNS = "http://www.w3.org/2000/xmlns/";

    /** The name of the unnamed mode. */
    static final QName UNNAMED = QName.of("http://rail8.dev/ns/unnamed-mode", "unnamed");
    /** {@code xsl:initial-template}. */
    static final QName INITIAL_TEMPLATE = QName.of(XSL, "initial-template");

    static QName xsl(String local) { return QName.of(XSL, local); }

    /**
     * The name an {@code xsl:element} or {@code xsl:attribute} computes: {@code lexical}, a QName, in {@code namespace}
     * when that is given, else in the namespace its prefix has in {@code scope}; an unprefixed attribute is in no
     * namespace, an unprefixed element in the default namespace. A lexical form that is no QName is {@code badName}; a
     * prefix with no binding is {@code badPrefix}.
     */
    static QName computed(String lexical, String namespace, Map<String, String> scope, boolean element, String badName,
                          String badPrefix, int at) {
        if (lexical.startsWith("Q{") && namespace == null) {
            int close = lexical.indexOf('}');
            if (close > 0 && XmlChars.isNCName(lexical.substring(close + 1))) {
                String uri = lexical.substring(2, close);
                return new QName(uri, lexical.substring(close + 1), "");
            }
        }
        if (!XmlChars.isQName(lexical)) throw XdmError.at(badName, "\"" + lexical + "\" is not a QName", at);
        int colon = lexical.indexOf(':');
        String prefix = colon < 0 ? "" : lexical.substring(0, colon);
        String local = colon < 0 ? lexical : lexical.substring(colon + 1);
        if (namespace != null) {
            if (!namespace.isEmpty() && !validUri(namespace)) throw XdmError.at(element ? "XTDE0835" : "XTDE0865", "\"" + namespace + "\" is not a URI", at);
            if (namespace.equals("http://www.w3.org/2000/xmlns/")) {
                throw XdmError.at(element ? "XTDE0835" : "XTDE0865", "no node is in the namespace " + namespace, at);
            }
            if (prefix.equals("xmlns")) prefix = "";
            if (namespace.isEmpty()) prefix = "";
            if (namespace.equals(XML_NS)) prefix = "xml";
            else if (prefix.equals("xml")) prefix = "";
            return new QName(namespace, local, prefix);
        }
        String uri;
        if (prefix.isEmpty()) uri = element ? scope.getOrDefault("", "") : "";
        else if (prefix.equals("xml")) uri = XML_NS;
        else {
            uri = scope.get(prefix);
            if (uri == null) throw XdmError.at(badPrefix, "the prefix \"" + prefix + "\" is not declared", at);
        }
        return new QName(uri, local, prefix);
    }

    /** Whether {@code s} may be a namespace URI: a URI reference, loosely. */
    static boolean validUri(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == ' ' || ch == '{' || ch == '}') return false;
        }
        return true;
    }

    /**
     * The expanded name of {@code lexical}, an EQName or a QName whose prefix {@code scope} binds; unprefixed, in no
     * namespace. Anything else is {@code code}.
     */
    static QName eqName(String lexical, Map<String, String> scope, int at, String code) {
        return eqName(lexical, scope, at, code, code);
    }

    /** As {@link #eqName(String, Map, int, String)}, with error {@code badName} for a name that is no EQName. */
    static QName eqName(String lexical, Map<String, String> scope, int at, String badName, String code) {
        String s = lexical.strip();
        if (s.startsWith("Q{")) {
            int close = s.indexOf('}');
            if (close > 0 && XmlChars.isNCName(s.substring(close + 1))) return QName.of(s.substring(2, close), s.substring(close + 1));
            throw XdmError.at(badName, "\"" + lexical + "\" is not an EQName", at);
        }
        if (!XmlChars.isQName(s)) throw XdmError.at(badName, "\"" + lexical + "\" is not a QName", at);
        int colon = s.indexOf(':');
        if (colon < 0) return QName.of("", s);
        String prefix = s.substring(0, colon);
        String uri = prefix.equals("xml") ? XML_NS : scope.get(prefix);
        if (uri == null) throw XdmError.at(code, "the prefix \"" + prefix + "\" is not declared", at);
        return new QName(uri, s.substring(colon + 1), prefix);
    }
}
