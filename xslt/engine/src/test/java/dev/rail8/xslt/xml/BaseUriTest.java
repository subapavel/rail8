package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.tree.Tree;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/** The base URI a tree parsed from text is given, as {@code fn:parse-xml} gives it the static base URI. */
class BaseUriTest {

    @Test
    void textParsedWithABaseUriHasItAndNoSystemIdentifier() {
        byte[] b = "<a/>".getBytes(StandardCharsets.UTF_8);
        Tree t = Xml.parseText(b, 0, b.length, Shape.DOCUMENT, Docs.env(), "http://example.com/dir/");
        assertThat(t.baseUri).isEqualTo("http://example.com/dir/");
        assertThat(t.systemId).isNull();
        Tree plain = Xml.parseText(b, 0, b.length, Shape.FRAGMENT, Docs.env());
        assertThat(plain.baseUri).isNull();
    }
}
