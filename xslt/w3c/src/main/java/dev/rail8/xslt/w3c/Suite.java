package dev.rail8.xslt.w3c;

/** A W3C suite the runners read; {@link #id()} names it in {@code ratchet/suites.tsv}, the reports and the pass lists. */
public enum Suite {
    /** QT3, the XPath and XQuery suite: its XPath cases. */
    QT3("qt3"),
    /** The XSLT 3.0 suite. */
    XSLT30("xslt30"),
    /** The XSD 1.0 and 1.1 suite: its schema and instance tests. */
    XSD("xsd"),
    /** The XML Conformance Test Suite, read by its own runner, {@link XmlConf}. */
    XMLCONF("xmlconf");

    private final String id;

    Suite(String id) { this.id = id; }

    public String id() { return id; }

    public static Suite of(String id) {
        for (Suite s : values()) if (s.id.equals(id)) return s;
        throw new IllegalArgumentException("no suite " + id + ": qt3, xslt30, xsd or xmlconf");
    }
}
