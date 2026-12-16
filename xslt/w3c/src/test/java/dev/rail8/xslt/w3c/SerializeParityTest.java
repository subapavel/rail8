package dev.rail8.xslt.w3c;

import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.XPathCompiler;
import net.sf.saxon.s9api.XPathSelector;
import net.sf.saxon.s9api.XdmItem;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.xml.transform.stream.StreamSource;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The engine's table of {@code fn:serialize} cases against Saxon-HE: a row's output is Saxon's, and a row that says why
 * the engine differs is one where Saxon's output is another. So the table holds Saxon's layout but where it is noted.
 */
class SerializeParityTest {

    private static final Processor SAXON = new Processor(false);

    /** A row of the table. */
    record Row(String document, String expression, String expected, String deviation) {
        @Override public String toString() { return expression; }
    }

    static List<Row> rows() throws IOException {
        Path file = Path.of(System.getProperty("xslt.root"), "engine/src/test/resources/dev/rail8/xslt/ser/cases.tsv");
        List<Row> out = new ArrayList<>();
        for (String line : Files.readString(file).split("\n")) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] f = line.split("\t", -1);
            out.add(new Row(f[0], f[1], unescape(f[2]), f.length > 3 ? f[3] : ""));
        }
        return out;
    }

    private static String unescape(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\') {
                b.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'n' -> b.append('\n');
                case 'r' -> b.append('\r');
                case 't' -> b.append('\t');
                case 'u' -> {
                    b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                    i += 4;
                }
                default -> b.append(n);
            }
        }
        return b.toString();
    }

    @ParameterizedTest
    @MethodSource("rows")
    void saxonGivesEachRowsOutputButWhereTheRowSaysOtherwise(Row r) {
        String saxon = saxon(r.document(), r.expression());
        if (r.deviation().isEmpty()) assertThat(saxon).isEqualTo(r.expected());
        else assertThat(saxon).as(r.deviation()).isNotEqualTo(r.expected());
    }

    private static String saxon(String document, String expression) {
        try {
            XPathCompiler c = SAXON.newXPathCompiler();
            c.declareNamespace("map", "http://www.w3.org/2005/xpath-functions/map");
            c.declareNamespace("math", "http://www.w3.org/2005/xpath-functions/math");
            c.declareNamespace("array", "http://www.w3.org/2005/xpath-functions/array");
            XPathSelector s = c.compile(expression).load();
            if (!document.isEmpty()) s.setContextItem(SAXON.newDocumentBuilder().build(new StreamSource(new StringReader(document))));
            StringBuilder b = new StringBuilder();
            for (XdmItem i : s.evaluate()) b.append(i.getStringValue());
            return b.toString();
        } catch (SaxonApiException e) {
            return "ERROR " + e.getErrorCode().getLocalName();
        }
    }
}
