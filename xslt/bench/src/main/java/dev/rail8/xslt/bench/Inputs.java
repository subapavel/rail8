package dev.rail8.xslt.bench;

import java.nio.charset.StandardCharsets;

/** The stylesheets and documents of the scenarios, generated the same way on every run. */
final class Inputs {

    private Inputs() { }

    /** S1: the invoice-to-partner stylesheet the node bench runs in its {@code xslt} step. */
    static final String INVOICE_TO_PARTNER = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <xsl:template match="/Invoice">
                <PartnerInvoice number="{Id}" currency="{Currency}">
                  <Total><xsl:value-of select="sum(Lines/Line/(Qty * Price))"/></Total>
                  <xsl:for-each select="Lines/Line"><Item sku="{Sku}" amount="{Qty * Price}"/></xsl:for-each>
                </PartnerInvoice>
              </xsl:template>
            </xsl:stylesheet>
            """;

    /** S2: the five routing conditions a flow evaluates before its step; the last one holds. */
    static final String[] CONDITIONS = {
        "/Invoice/Currency = 'USD'",
        "count(/Invoice/Lines/Line) > 100000",
        "exists(/Invoice/Lines/Line[Sku = 'SKU-none'])",
        "starts-with(/Invoice/Id, '9')",
        "/Invoice/Currency = 'EUR' and sum(/Invoice/Lines/Line/Qty) > 0",
    };

    /** S3a: an identity transform that changes one attribute in every line. */
    static final String IDENTITY_MODIFY = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <xsl:mode on-no-match="shallow-copy"/>
              <xsl:template match="Line/Price"><Price currency="EUR"><xsl:value-of select="."/></Price></xsl:template>
            </xsl:stylesheet>
            """;

    /** S3b: grouping, sorting, a key and format-number over every line. */
    static final String GROUP_SORT = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <xsl:key name="sku" match="Line" use="Sku"/>
              <xsl:template match="/Invoice">
                <Groups>
                  <xsl:for-each-group select="Lines/Line" group-by="Qty">
                    <xsl:sort select="current-grouping-key()" data-type="number" order="descending"/>
                    <Group qty="{current-grouping-key()}" lines="{count(current-group())}"
                           total="{format-number(sum(current-group()/Price), '#,##0.00')}"
                           first="{key('sku', current-group()[1]/Sku)[1]/Price}"/>
                  </xsl:for-each-group>
                </Groups>
              </xsl:template>
            </xsl:stylesheet>
            """;

    /** S5: analyze-string and format-dateTime over every row. */
    static final String FUNCTIONS = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <xsl:template match="/Rows">
                <Out>
                  <xsl:for-each select="Row">
                    <R at="{format-dateTime(xs:dateTime(@at), '[D01] [MNn] [Y0001] [H01]:[m01]')}"
                       xmlns:xs="http://www.w3.org/2001/XMLSchema">
                      <xsl:analyze-string select="." regex="([A-Z]+)-([0-9]+)">
                        <xsl:matching-substring><Code kind="{regex-group(1)}" n="{regex-group(2)}"/></xsl:matching-substring>
                      </xsl:analyze-string>
                    </R>
                  </xsl:for-each>
                </Out>
              </xsl:template>
            </xsl:stylesheet>
            """;

    /** S6a: parse-json of the JSON text the body's root holds, written back as JSON. */
    static final String PARSE_JSON = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <xsl:output method="json"/>
              <xsl:template match="/Json">
                <xsl:sequence select="map { 'lines': array:size(parse-json(.)?lines), 'first': parse-json(.)?lines?1 }"
                    xmlns:array="http://www.w3.org/2005/xpath-functions/array"/>
              </xsl:template>
            </xsl:stylesheet>
            """;

    /** S6b: xml-to-json of a body in the XPath JSON vocabulary. */
    static final String XML_TO_JSON = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <xsl:output method="text"/>
              <xsl:template match="/"><xsl:value-of select="xml-to-json(.)"/></xsl:template>
            </xsl:stylesheet>
            """;

    /** S8a: identity-modify with an accumulator: every line copied with the running total of the quantities so far. */
    static final String SHAPE_ACCUMULATOR = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" xmlns:xs="http://www.w3.org/2001/XMLSchema"
                            version="3.0">
              <xsl:accumulator name="qty" as="xs:integer" initial-value="0">
                <xsl:accumulator-rule match="Line/Qty/text()" select="$value + xs:integer(.)"/>
              </xsl:accumulator>
              <xsl:mode on-no-match="shallow-copy" use-accumulators="qty"/>
              <xsl:template match="Line">
                <Line running="{accumulator-after('qty')}"><xsl:apply-templates/></Line>
              </xsl:template>
            </xsl:stylesheet>
            """;

    /** S8b: totals of every line, carried through {@code xsl:iterate}. */
    static final String SHAPE_ITERATE = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" xmlns:xs="http://www.w3.org/2001/XMLSchema"
                            version="3.0">
              <xsl:template match="/Invoice">
                <xsl:iterate select="Lines/Line">
                  <xsl:param name="lines" as="xs:integer" select="0"/>
                  <xsl:param name="qty" as="xs:integer" select="0"/>
                  <xsl:param name="amount" as="xs:double" select="0"/>
                  <xsl:on-completion>
                    <Totals lines="{$lines}" qty="{$qty}" amount="{$amount}"/>
                  </xsl:on-completion>
                  <xsl:next-iteration>
                    <xsl:with-param name="lines" select="$lines + 1"/>
                    <xsl:with-param name="qty" select="$qty + xs:integer(Qty)"/>
                    <xsl:with-param name="amount" select="$amount + xs:integer(Qty) * xs:double(Price)"/>
                  </xsl:next-iteration>
                </xsl:iterate>
              </xsl:template>
            </xsl:stylesheet>
            """;

    /** S8c: two groupings of the same lines, by quantity and by price, in one {@code xsl:fork}. */
    static final String SHAPE_FORK = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <xsl:template match="/Invoice">
                <Groups>
                  <xsl:fork>
                    <xsl:sequence>
                      <xsl:for-each-group select="Lines/Line" group-by="Qty">
                        <ByQty qty="{current-grouping-key()}" lines="{count(current-group())}"/>
                      </xsl:for-each-group>
                    </xsl:sequence>
                    <xsl:sequence>
                      <xsl:for-each-group select="Lines/Line" group-by="Price">
                        <ByPrice price="{current-grouping-key()}" lines="{count(current-group())}"/>
                      </xsl:for-each-group>
                    </xsl:sequence>
                  </xsl:fork>
                </Groups>
              </xsl:template>
            </xsl:stylesheet>
            """;

    /**
     * An invoice of at least {@code atLeast} bytes, as the node bench builds it: lines of a sku, a quantity of 1 to 5 and a
     * price, until the document reaches the size.
     */
    static byte[] invoice(long atLeast) {
        String start = "<Invoice><Id>4711</Id><Currency>EUR</Currency><Lines>";
        String end = "</Lines></Invoice>";
        // the length first, then the bytes into one array of it: making a 10 MB input holds no more than the input
        long length = start.length() + end.length();
        int lines = 0;
        while (length < atLeast) length += line(lines++).length();
        byte[] b = new byte[Math.toIntExact(length)];
        int at = ascii(start, b, 0);
        for (int n = 0; n < lines; n++) at = ascii(line(n), b, at);
        ascii(end, b, at);
        return b;
    }

    /** The {@code n}th line of {@link #invoice}. */
    private static String line(int n) {
        return "<Line><Sku>SKU-" + n + "</Sku><Qty>" + (1 + n % 5) + "</Qty><Price>" + (10 + n % 90) + ".50</Price></Line>";
    }

    /** Writes the ASCII {@code s} into {@code b} at {@code at}; the index after it. */
    private static int ascii(String s, byte[] b, int at) {
        for (int i = 0; i < s.length(); i++) b[at++] = (byte) s.charAt(i);
        return at;
    }

    /**
     * An invoice of at least {@code atLeast} bytes in a namespace with a prefix on every element, three attributes on each
     * line, and two- and three-byte characters in its text and attribute values.
     */
    static byte[] prefixedInvoice(long atLeast) {
        StringBuilder xml = new StringBuilder("<inv:Invoice xmlns:inv='urn:example:invoice'><inv:Id>4711</inv:Id>"
                + "<inv:Currency>EUR \u20ac</inv:Currency><inv:Lines>");
        String end = "</inv:Lines></inv:Invoice>";
        for (int n = 0; xml.length() + end.length() < atLeast; n++) {
            xml.append("<inv:Line no='").append(n).append("' unit='St\u00fcck' tax='19 %'><inv:Sku>SKU-").append(n)
                    .append("</inv:Sku><inv:Name>Gr\u00f6\u00dfe \u00e9t\u00e9 \u2013 ").append(n % 7)
                    .append("</inv:Name><inv:Price>").append(10 + n % 90).append(",50 \u20ac</inv:Price></inv:Line>");
        }
        return xml.append(end).toString().getBytes(StandardCharsets.UTF_8);
    }

    /** An invoice of at least {@code atLeast} bytes whose lines each carry an attachment: base64 text in a run of 16 KB. */
    static byte[] attachments(long atLeast) {
        byte[] raw = new byte[12 * 1024];
        new java.util.Random(7).nextBytes(raw);
        String base64 = java.util.Base64.getEncoder().encodeToString(raw);
        StringBuilder xml = new StringBuilder("<Invoice><Id>4711</Id><Currency>EUR</Currency><Lines>");
        String end = "</Lines></Invoice>";
        for (int n = 0; xml.length() + end.length() < atLeast; n++) {
            xml.append("<Line><Sku>SKU-").append(n).append("</Sku><Qty>").append(1 + n % 5).append("</Qty><Attachment>")
                    .append(base64).append("</Attachment></Line>");
        }
        return xml.append(end).toString().getBytes(StandardCharsets.UTF_8);
    }

    /** S5: {@code count} rows, each a timestamp and a text with two codes in it. */
    static byte[] rows(int count) {
        StringBuilder xml = new StringBuilder("<Rows>");
        for (int n = 0; n < count; n++) {
            xml.append("<Row at=\"2026-").append(String.format("%02d-%02dT%02d:%02d:00", 1 + n % 12, 1 + n % 28, n % 24, n % 60))
                    .append("\">order ORD-").append(n).append(" shipped to DEPOT-").append(n % 97).append(" today</Row>");
        }
        return xml.append("</Rows>").toString().getBytes(StandardCharsets.UTF_8);
    }

    /** S6a: a JSON object of lines of at least {@code atLeast} bytes, inside an XML element. */
    static byte[] jsonInXml(long atLeast) {
        StringBuilder json = new StringBuilder("{\"id\":\"4711\",\"lines\":[");
        for (int n = 0; json.length() < atLeast; n++) {
            if (n > 0) json.append(',');
            json.append("{\"sku\":\"SKU-").append(n).append("\",\"qty\":").append(1 + n % 5).append(",\"price\":")
                    .append(10 + n % 90).append(".5}");
        }
        json.append("]}");
        return ("<Json>" + json + "</Json>").getBytes(StandardCharsets.UTF_8);
    }

    /** S6b: the same lines in the XPath JSON vocabulary, of at least {@code atLeast} bytes. */
    static byte[] jsonXml(long atLeast) {
        StringBuilder xml = new StringBuilder("<map xmlns=\"http://www.w3.org/2005/xpath-functions\"><string key=\"id\">4711</string>"
                + "<array key=\"lines\">");
        String end = "</array></map>";
        for (int n = 0; xml.length() + end.length() < atLeast; n++) {
            xml.append("<map><string key=\"sku\">SKU-").append(n).append("</string><number key=\"qty\">").append(1 + n % 5)
                    .append("</number><number key=\"price\">").append(10 + n % 90).append(".5</number></map>");
        }
        return xml.append(end).toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * S7: module {@code i} of {@code count}, of about {@code bytes} bytes: named templates and functions that call into the
     * module before it. Module 0 is the principal, which includes all the others.
     */
    static String module(int i, int count, int bytes) {
        StringBuilder xsl = new StringBuilder("<xsl:stylesheet xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\""
                + " xmlns:f=\"urn:rail8:bench\" xmlns:xs=\"http://www.w3.org/2001/XMLSchema\" version=\"3.0\">\n");
        if (i == 0) {
            for (int m = 1; m < count; m++) xsl.append("<xsl:include href=\"m").append(m).append(".xsl\"/>\n");
            xsl.append("<xsl:template match=\"/\"><Out><xsl:call-template name=\"t").append(count - 1).append("-0\"/></Out></xsl:template>\n");
        }
        for (int t = 0; xsl.length() < bytes; t++) {
            String callee = i > 1 ? "f:m" + (i - 1) + "-0(.)" : "string(.)";
            xsl.append("<xsl:function name=\"f:m").append(i).append('-').append(t).append("\" as=\"xs:string\">")
                    .append("<xsl:param name=\"v\" as=\"item()?\"/>")
                    .append("<xsl:sequence select=\"if (string-length(string($v)) gt ").append(t)
                    .append(") then upper-case(string($v)) else concat('m', ").append(i).append(", '-', ").append(callee)
                    .append(")\"/></xsl:function>\n");
            xsl.append("<xsl:template name=\"t").append(i).append('-').append(t).append("\">")
                    .append("<xsl:for-each select=\"//Line[Qty &gt; ").append(t % 5).append("]\">")
                    .append("<xsl:sort select=\"Price\" data-type=\"number\"/>")
                    .append("<L n=\"{position()}\" v=\"{f:m").append(i).append('-').append(t).append("(Sku)}\"/>")
                    .append("</xsl:for-each></xsl:template>\n");
        }
        return xsl.append("</xsl:stylesheet>\n").toString();
    }
}
