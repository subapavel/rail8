package dev.rail8.xslt.oracle;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Cases for numbering, {@code fn:format-integer} and {@code xsl:number}: each picture or format with a run of numbers,
 * in English and in the languages the engine has words for, cardinal and ordinal. One case writes all the numbers of a
 * picture, joined by {@code |}. Each id starts with {@code numbering }.
 */
final class NumberingCases {

    private NumberingCases() { }

    private static final byte[] NONE = "<a/>".getBytes(StandardCharsets.UTF_8);

    /** The numbers each picture writes: the first ones, where words and letters change, and some large ones. */
    private static final String NUMBERS = "0 to 30, 35, 50, 99, 100, 101, 110, 121, 999, 1000, 1001, 1999, 2021, 12345, 100000,"
            + " 1234567";

    /** Pictures of fn:format-integer that are the same in every language. */
    private static final List<String> PICTURES = List.of(
            "1", "01", "001", "0001", "#,##0", "#,##,##0", "9", "a", "A", "i", "I", "\u03b1", "\u0391",
            "\u2460", "\u2776", "\u2474", "\u2488", "\u24f5", "\u2780", "\u278a", "\u2160", "\u2170", "\u4e00",
            "\u0661", "\u0967", "\uff11");

    /** Pictures of fn:format-integer whose words or ordinal endings depend on the language. */
    private static final List<String> WORDED = List.of(
            "w", "W", "Ww", "w;o", "W;o", "Ww;o", "1;o", "w;o(-e)", "w;o(-er)", "w;o(-a)", "1;o(-e)", "1;o(-a)", "w;c");

    /** The languages the worded pictures run in: English, those the engine has words for, and one it has none for. */
    private static final List<String> LANGUAGES = List.of("en", "de", "fr", "it", "cs");

    /** Formats of xsl:number, each with the ordinal attribute or none. */
    private static final List<String[]> FORMATS = List.of(
            new String[] {"1", null}, new String[] {"01", null}, new String[] {"a", null}, new String[] {"I", null},
            new String[] {"w", null}, new String[] {"Ww", null}, new String[] {"W", "yes"}, new String[] {"1", "yes"},
            new String[] {"w", "-e"}, new String[] {"\u03b1", null}, new String[] {"\u2460", null},
            new String[] {"\u2776", null}, new String[] {"\u2474", null}, new String[] {"\u2488", null},
            new String[] {"(1) ", null}, new String[] {"[A.1.i]", null});

    /** The cases; the stylesheets of xsl:number are written in the folder {@code work}. */
    static List<Case> cases(Path work) {
        List<Case> cases = new ArrayList<>();
        for (String p : PICTURES) {
            cases.add(integers(p, null));
        }
        // every other character whose numeric value is one and that is not a decimal digit: one that counts on, or not
        for (int c = 0; c <= Character.MAX_CODE_POINT; c++) {
            String p = Character.toString(c);
            if (Character.getNumericValue(c) == 1 && Character.getType(c) != Character.DECIMAL_DIGIT_NUMBER
                    && !PICTURES.contains(p)) {
                cases.add(integers(p, null));
            }
        }
        for (String p : WORDED) {
            for (String l : LANGUAGES) cases.add(integers(p, l));
        }
        cases.add(Case.xpath("numbering format-integer negative", "string-join(for $n in (-1, -21, -1000) return"
                + " (format-integer($n, 'w'), format-integer($n, 'i'), format-integer($n, '01'), format-integer($n, '1;o')), '|')",
                java.util.Map.of(), NONE));
        for (String[] f : FORMATS) {
            for (String l : f[0].matches("[wW].*") || f[1] != null ? LANGUAGES : List.of("en")) {
                cases.add(number(work.resolve("number-" + cases.size() + ".xsl"), f[0], f[1], l));
            }
        }
        return cases;
    }

    private static Case integers(String picture, String language) {
        String call = "format-integer($n, '" + picture + "'" + (language == null ? "" : ", '" + language + "'") + ")";
        String id = "numbering format-integer '" + picture + "'" + (language == null ? "" : " " + language);
        return Case.xpath(id, "string-join(for $n in (" + NUMBERS + ") return " + call + ", '|')", java.util.Map.of(), NONE);
    }

    private static Case number(Path file, String format, String ordinal, String language) {
        String id = "numbering xsl:number '" + format + "'" + (ordinal == null ? "" : " ordinal " + ordinal) + " " + language;
        String stylesheet = """
                <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
                  <xsl:output method="text"/>
                  <xsl:template match="/">
                    <xsl:for-each select="%s">
                      <xsl:number value="." format="%s" lang="%s"%s/>|</xsl:for-each>
                    <xsl:number value="3, 1, 4, 1, 5" format="%s" lang="%s"%s/>
                  </xsl:template>
                </xsl:stylesheet>
                """.formatted(NUMBERS, format, language, ordinal == null ? "" : " ordinal=\"" + ordinal + "\"",
                format, language, ordinal == null ? "" : " ordinal=\"" + ordinal + "\"");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, stylesheet, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return Case.xslt(id, file, NONE);
    }
}
