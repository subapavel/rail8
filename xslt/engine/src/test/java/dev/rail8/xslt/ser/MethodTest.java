package dev.rail8.xslt.ser;

import dev.rail8.xslt.regex.RegexLimits;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xml.ByteSource;
import dev.rail8.xslt.xml.InputLimits;
import dev.rail8.xslt.xml.Meter;
import dev.rail8.xslt.xml.ParseEnv;
import dev.rail8.xslt.xml.Shape;
import dev.rail8.xslt.xml.Xml;
import dev.rail8.xslt.xml.XmlRuntime;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Without a method, the first item that decides chooses it: html, xhtml or xml. */
class MethodTest {

    private static Run run() {
        return new Run(InstantSource.fixed(Instant.EPOCH), 1_000_000_000L, 10_000_000_000L, 5000, 256L << 20,
                60_000_000_000L, new Regexes(RegexLimits.defaults()));
    }

    private static NodeItem document(String xml) {
        byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        Meter free = new Meter() {
            @Override public void charge(long bytes) { }

            @Override public void release(long bytes) { }
        };
        Tree t = Xml.parse(new ByteSource(() -> new ByteArrayInputStream(b), b.length, "urn:test"), Shape.DOCUMENT,
                new ParseEnv(XmlRuntime.create(), InputLimits.defaults(1L << 20, 1L << 20), free, () -> { }));
        return NodeItem.of(t, 0);
    }

    private static String method(Sequence value) {
        Params p = new Params.Builder(Params.DEFAULTS).set("method", null).set("omit-xml-declaration", true).build();
        return Serializer.write(value.iterate(), p, java.io.OutputStream.nullOutputStream(), Long.MAX_VALUE, run())
                .mediaType();
    }

    @Test
    void anHtmlElementInNoNamespaceChoosesHtmlWhateverItsCase() {
        assertThat(method(document("<HTML><p>x</p></HTML>"))).isEqualTo("text/html");
    }

    @Test
    void anHtmlElementInTheXhtmlNamespaceChoosesXhtml() {
        assertThat(method(document("<html xmlns='http://www.w3.org/1999/xhtml'/>"))).isEqualTo("application/xhtml+xml");
    }

    @Test
    void whitespaceBeforeTheElementDoesNotDecide() {
        Sequence seq = Items.of(List.of(StringValue.of("  "), document("<html/>")));
        assertThat(method(seq)).isEqualTo("text/html");
    }

    @Test
    void textOrAnotherElementChoosesXml() {
        assertThat(method(Items.of(List.of(StringValue.of("x"), document("<html/>"))))).isEqualTo("application/xml");
        assertThat(method(document("<a><html/></a>"))).isEqualTo("application/xml");
        assertThat(method(Items.EMPTY)).isEqualTo("application/xml");
    }
}
