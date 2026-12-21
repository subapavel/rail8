package dev.rail8.xslt;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The main class of a JVM that logs each class it initializes: it makes an engine, compiles {@link #PROGRAMS}, marks
 * the log by initializing {@link Marker}, then runs each program and prints its strings.
 */
public final class ClassInitProbe {

    private ClassInitProbe() { }

    static final String XML = "<a xmlns:p='urn:p'><b n='1'>xÅ</b><b n='2' p:q='y'>z<!--c--><?pi d?></b></a>";

    /**
     * The last program: at the bottom of calls nested to two frames short of the limit, it serializes its input in a
     * charset it computes; its input's declaration names another. Neither charset is named before the runs.
     */
    static final String LAST = "let $f := function($n, $f, $d) { if ($n = 0) then serialize($d, map { 'encoding': "
            + "'ISO-8859-' || ($d//b[2]/@n + 3) }) => string-length() else 0 + $f($n - 1, $f, $d) } return $f("
            + (Limits.defaults().frames() - 2) + ", $f, .)";

    /**
     * Programs that use the engine's features, each first at the bottom of 20 nested calls, and a last one that names two
     * charsets first ({@link #LAST}).
     */
    static final String[] PROGRAMS = withLast(deep(
        "count(//b), sum(//b/@n), string-join(//b ! name(), ','), //b[2]/@*:q/string(), //comment() ! string(), //processing-instruction()/name()",
        "normalize-unicode(string(//b[1]), 'NFKD') => string-length(), upper-case('ß'), codepoints-to-string(65 to 70), substring-before('a-b', '-')",
        "map { 'a': [1, 2.5, 3e0] }?a?2 * 2, array:size([1, (2, 3)]), map:keys(map { 1: 2 }), (1 to 5) => reverse() => sum(), sort((3, 1, 2))",
        "xs:date('2024-01-02') + xs:dayTimeDuration('P1D'), current-dateTime(), xs:decimal('1.50') div 3, xs:integer('12') idiv 5, xs:double('1e3') + 1.5, parse-ietf-date('Wed, 06 Jun 1994 07:29:35 GMT'), xs:dayTimeDuration('PT1S') div xs:dayTimeDuration('PT3S')",
        "fold-left(1 to 10, (), function($a, $b) { ($b, $a) }), for-each((1, 2), function($x) { $x * 2 }), distinct-values((1, 1.0, 'a', 'a')), deep-equal((1, 2), (1, 2))",
        "xs:hexBinary('0aff'), xs:base64Binary('AQID') => string(), resolve-uri('d', 'http://a.example/b/c'), QName('urn:p', 'p:x') instance of xs:QName, (//b)[1] is (//b)[1]",
        "serialize(., map { 'indent': true(), 'encoding': 'ISO-8859-2', 'normalization-form': 'NFC' }) => string-length(), serialize(., map { 'method': 'html' }) => string-length(), serialize(map { 'a': [1, 'x'] }, map { 'method': 'json' }), serialize((1, 'a', 1.5e0), map { 'method': 'adaptive' })",
        "let $n := xs:integer(//b[2]/@n) return (format-dateTime(xs:dateTime('2002-12-31T10:00:00.5+01:00') + xs:dayTimeDuration('PT' || $n || 'S'), '[MNn] [FNn] [EN] [PN] [ZN] [W] [w] [f001] [Dwo]', 'de', (), 'Europe/Berlin'), format-number($n * 617.25, '#,##0.00'), format-integer($n * 61, 'w', 'fr'), compare(string(//b[2]/@*:q), 'Y', 'http://www.w3.org/2005/xpath-functions/collation/html-ascii-case-insensitive'))",
        "let $p := concat('[a-c]\\p{Lu}?\\p{IsBasicLatin}', //b[1]/@n) return (count((1 to 300)[matches('xxaB1' || ., $p, 'i')]), replace('aXbY', '(\\p{Lu})', '[$1]'), tokenize('a b  c', '\\s+'), string-join(analyze-string('a1b22', '([a-z])(\\d+)')//*:group, '|'), matches('abab', '^(ab)\\1$'), matches(string-join((1 to 2000) ! 'ab'), concat('(a|b)*', //b[2]/@n)))"));

    private static String[] withLast(String[] programs) {
        String[] out = java.util.Arrays.copyOf(programs, programs.length + 1);
        out[programs.length] = LAST;
        return out;
    }

    /** The input of the last program: declared, and written, in a charset nothing before the runs names. */
    static final String DECLARED = "windows-1257";

    private static String[] deep(String... bodies) {
        String[] out = new String[bodies.length];
        for (int i = 0; i < out.length; i++) {
            out[i] = "let $f := function($n, $f, $d) { if ($n = 0) then $d ! (" + bodies[i] + ") else $f($n - 1, $f, $d) }"
                    + " return $f(20, $f, .)";
        }
        return out;
    }

    /** A stylesheet that spells two encodings literally: in its output declaration and in a serialization parameter. */
    static final String SHEET = """
            <xsl:stylesheet version="3.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform"
                xmlns:output="http://www.w3.org/2010/xslt-xquery-serialization">
              <xsl:output encoding="ISO-8859-3"/>
              <xsl:variable name="p">
                <output:serialization-parameters><output:encoding value="ISO-8859-4"/></output:serialization-parameters>
              </xsl:variable>
              <xsl:template match="/"><r><xsl:value-of select="string-length(serialize(., $p/*))"/></r></xsl:template>
            </xsl:stylesheet>
            """;

    /** Initialized only to mark, in the log, where the runs start. */
    static final class Marker {
        static final long AT = System.nanoTime();
    }

    public static void main(String[] args) {
        Engine engine = new Engine(new Host(InstantSource.fixed(Instant.parse("2024-05-06T07:08:09Z")), ZoneId.of("Europe/Prague"),
                Diagnostics.discard()), Limits.defaults());
        List<Program> programs = new ArrayList<>();
        for (String p : PROGRAMS) programs.add(engine.compile(Source.xpath(p, Map.of(), Files.none(), Options.defaults())));
        byte[] xml = XML.getBytes(StandardCharsets.UTF_8);
        List<Input> inputs = new ArrayList<>();
        for (int i = 0; i < programs.size() - 1; i++) inputs.add(Input.of(() -> new ByteArrayInputStream(xml), xml.length, xml.length));
        // its one letter past ASCII is the same byte in ISO-8859-1, which the engine has ready before the runs
        byte[] declared = ("<?xml version='1.0' encoding='" + DECLARED + "'?>" + XML).getBytes(StandardCharsets.ISO_8859_1);
        inputs.add(Input.of(() -> new ByteArrayInputStream(declared), declared.length, declared.length));
        Want<List<String>> want = Want.strings(100);
        Bindings none = Bindings.none();
        Program sheet = engine.compile(Source.stylesheet("file:///p.xsl", Files.of(Map.of("file:///p.xsl",
                SHEET.getBytes(StandardCharsets.UTF_8))), Files.none(), Options.defaults()));
        Input sheetInput = Input.of(() -> new ByteArrayInputStream(xml), xml.length, xml.length);
        java.io.ByteArrayOutputStream written = new java.io.ByteArrayOutputStream();
        if (Marker.AT == 0) throw new IllegalStateException();
        for (int i = 0; i < programs.size(); i++) System.out.println(programs.get(i).run(inputs.get(i), want, none));
        sheet.run(sheetInput, Want.serialized(written, 1 << 20), none);
        System.out.println(written.toString(java.nio.charset.Charset.forName("ISO-8859-3")));
    }
}
