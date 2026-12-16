package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.rail8.xslt.xdm.XmlChars;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import javax.xml.parsers.SAXParserFactory;
import org.junit.jupiter.api.Test;
import org.xml.sax.InputSource;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

/** The tables of Unicode against the JDK and the XML productions, over all code points. */
class UnicodeTablesTest {

    private static final Map<String, int[]> TYPES = Map.ofEntries(
            Map.entry("L", new int[] {Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER,
                Character.MODIFIER_LETTER, Character.OTHER_LETTER}),
            Map.entry("Lu", new int[] {Character.UPPERCASE_LETTER}),
            Map.entry("Ll", new int[] {Character.LOWERCASE_LETTER}),
            Map.entry("Lt", new int[] {Character.TITLECASE_LETTER}),
            Map.entry("Lm", new int[] {Character.MODIFIER_LETTER}),
            Map.entry("Lo", new int[] {Character.OTHER_LETTER}),
            Map.entry("M", new int[] {Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK,
                Character.ENCLOSING_MARK}),
            Map.entry("Mn", new int[] {Character.NON_SPACING_MARK}),
            Map.entry("Mc", new int[] {Character.COMBINING_SPACING_MARK}),
            Map.entry("Me", new int[] {Character.ENCLOSING_MARK}),
            Map.entry("N", new int[] {Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER}),
            Map.entry("Nd", new int[] {Character.DECIMAL_DIGIT_NUMBER}),
            Map.entry("Nl", new int[] {Character.LETTER_NUMBER}),
            Map.entry("No", new int[] {Character.OTHER_NUMBER}),
            Map.entry("P", new int[] {Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION,
                Character.START_PUNCTUATION, Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION,
                Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION}),
            Map.entry("Pc", new int[] {Character.CONNECTOR_PUNCTUATION}),
            Map.entry("Pd", new int[] {Character.DASH_PUNCTUATION}),
            Map.entry("Ps", new int[] {Character.START_PUNCTUATION}),
            Map.entry("Pe", new int[] {Character.END_PUNCTUATION}),
            Map.entry("Pi", new int[] {Character.INITIAL_QUOTE_PUNCTUATION}),
            Map.entry("Pf", new int[] {Character.FINAL_QUOTE_PUNCTUATION}),
            Map.entry("Po", new int[] {Character.OTHER_PUNCTUATION}),
            Map.entry("Z", new int[] {Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR}),
            Map.entry("Zs", new int[] {Character.SPACE_SEPARATOR}),
            Map.entry("Zl", new int[] {Character.LINE_SEPARATOR}),
            Map.entry("Zp", new int[] {Character.PARAGRAPH_SEPARATOR}),
            Map.entry("S", new int[] {Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL, Character.MODIFIER_SYMBOL,
                Character.OTHER_SYMBOL}),
            Map.entry("Sm", new int[] {Character.MATH_SYMBOL}),
            Map.entry("Sc", new int[] {Character.CURRENCY_SYMBOL}),
            Map.entry("Sk", new int[] {Character.MODIFIER_SYMBOL}),
            Map.entry("So", new int[] {Character.OTHER_SYMBOL}),
            Map.entry("C", new int[] {Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE, Character.UNASSIGNED}),
            Map.entry("Cc", new int[] {Character.CONTROL}),
            Map.entry("Cf", new int[] {Character.FORMAT}),
            Map.entry("Co", new int[] {Character.PRIVATE_USE}),
            Map.entry("Cn", new int[] {Character.UNASSIGNED}));

    @Test
    void everySetOfAnEscapeAndOfACategoryIsBuiltWhenItsClassIsInitializedAndNeverChangedAfter() {
        assertThat(new TreeSet<>(Parser.ESCAPES.keySet())).containsExactly("c2", "c2!", "c5", "c5!", "d", "d!", "dot",
                "dotall", "i2", "i2!", "i5", "i5!", "s", "s!", "w", "w!");
        assertThat(Unicode.Categories.SETS.keySet()).isEqualTo(TYPES.keySet());
        assertThatThrownBy(() -> Parser.ESCAPES.put("x", new int[0])).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> Unicode.Categories.SETS.put("x", new int[0]))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void everyCategoryAgainstTheJdk() throws RegexError {
        for (Map.Entry<String, int[]> e : TYPES.entrySet()) {
            CharSet set = new CharSet(Unicode.category(e.getKey()));
            for (int c = 0; c <= CharSet.MAX; c++) {
                int type = Character.getType(c);
                boolean expected = false;
                for (int t : e.getValue()) expected |= t == type;
                if (set.contains(c) != expected) {
                    throw new AssertionError("\\p{" + e.getKey() + "} at U+" + Integer.toHexString(c));
                }
            }
        }
        assertThat(Unicode.category("Cs")).isNull();
        assertThat(Probe.matches("\\p{Lu}\\P{Lu}", "", Dialect.XPATH, "Aé")).isTrue();
    }

    @Test
    void everyBlockAgainstTheJdk() throws RegexError {
        Map<Character.UnicodeBlock, CharSet> table = new HashMap<>();
        long members = 0;
        for (String name : BlockNames.NAMES.split(" ")) {
            if (name.equals("PrivateUse")) continue;
            Character.UnicodeBlock block;
            try {
                block = Character.UnicodeBlock.forName(name);
            } catch (IllegalArgumentException unknown) {
                assertThat(Unicode.blockOf(name)).as(name).isNull();
                continue;
            }
            CharSet set = new CharSet(Unicode.blockOf(name));
            CharSet alias = table.put(block, set);
            if (alias != null) {
                // a name of XSD 1.0 for a block the later name also names, such as Greek for GreekandCoptic
                assertThat(set).as(name).isEqualTo(alias);
                continue;
            }
            int[] r = Unicode.blockOf(name);
            for (int i = 0; i < r.length; i += 2) members += r[i + 1] - r[i] + 1;
        }
        long inBlocks = 0;
        for (int c = 0; c <= CharSet.MAX; c++) {
            Character.UnicodeBlock b = Character.UnicodeBlock.of(c);
            if (b == null) continue;
            inBlocks++;
            CharSet set = table.get(b);
            if (set == null) throw new AssertionError("the running JDK knows the block " + b + ", which the table lacks");
            if (!set.contains(c)) throw new AssertionError(b + " at U+" + Integer.toHexString(c));
        }
        assertThat(members).isEqualTo(inBlocks);
    }

    @Test
    void blockNamesAreSpelledExactly() throws RegexError {
        assertThat(Probe.matches("\\p{IsBasicLatin}+", "", Dialect.XSD10, "abc")).isTrue();
        assertThat(Probe.matches("\\p{IsPrivateUse}", "", Dialect.XSD10, "")).isTrue();
        for (String wrong : new String[] {"IsBASICLATIN", "IsBasic_Latin", "IsBasic Latin", "Isbasiclatin"}) {
            assertThatThrownBy(() -> Probe.literal("\\p{" + wrong + "}", "", Dialect.XPATH))
                    .as(wrong).isInstanceOf(RegexError.class);
        }
    }

    @Test
    void nameCharactersOfTheSecondEditionAgainstAnXmlParser() throws Exception {
        XMLReader reader = SAXParserFactory.newInstance().newSAXParser().getXMLReader();
        reader.setErrorHandler(new DefaultHandler() {
            @Override
            public void fatalError(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException { throw e; }
        });
        Regex start = Probe.literal("\\i", "", Dialect.XSD10);
        Regex name = Probe.literal("\\c", "", Dialect.XSD10);
        RegexRun run = Probe.run();
        List<String> wrong = new ArrayList<>();
        for (int c = 0; c <= 0xFFFF; c++) {
            if (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE) continue;
            String s = Character.toString(c);
            boolean isStart = parses(reader, "<" + s + "/>");
            boolean isName = parses(reader, "<a" + s + "b/>");
            if (start.matches(s, run) != isStart) wrong.add("\\i U+" + Integer.toHexString(c));
            if (name.matches(s, run) != isName) wrong.add("\\c U+" + Integer.toHexString(c));
        }
        for (int c = 0x10000; c <= CharSet.MAX; c += 0x100) {
            String s = Character.toString(c);
            if (start.matches(s, run) || name.matches(s, run)) wrong.add("U+" + Integer.toHexString(c));
        }
        assertThat(wrong).isEmpty();
    }

    private static boolean parses(XMLReader reader, String doc) {
        try {
            reader.parse(new InputSource(new StringReader(doc)));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void nameCharactersOfTheFifthEditionAgainstTheProductions() throws RegexError {
        for (Dialect d : new Dialect[] {Dialect.XPATH, Dialect.XSD11}) {
            Regex start = Probe.literal("^\\i$".substring(d == Dialect.XPATH ? 0 : 1, d == Dialect.XPATH ? 4 : 3), "", d);
            Regex name = Probe.literal(d == Dialect.XPATH ? "^\\c$" : "\\c", "", d);
            RegexRun run = Probe.run();
            for (int c = 0; c <= CharSet.MAX; c++) {
                if (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE) continue;
                String s = Character.toString(c);
                if (start.matches(s, run) != (XmlChars.isNameStart(c) || c == ':')) {
                    throw new AssertionError(d + " \\i at U+" + Integer.toHexString(c));
                }
                if (name.matches(s, run) != (XmlChars.isName(c) || c == ':')) {
                    throw new AssertionError(d + " \\c at U+" + Integer.toHexString(c));
                }
            }
        }
    }

    @Test
    void theCaseVariantTableAgainstItsDefinition() {
        Map<String, List<Integer>> byLower = new HashMap<>();
        Map<String, List<Integer>> byUpper = new HashMap<>();
        String[] lower = new String[CharSet.MAX + 1];
        String[] upper = new String[CharSet.MAX + 1];
        for (int c = 0; c <= CharSet.MAX; c++) {
            int t = Character.getType(c);
            if (t == Character.SURROGATE || t == Character.UNASSIGNED || t == Character.PRIVATE_USE) continue;
            String s = Character.toString(c);
            lower[c] = s.toLowerCase(Locale.ROOT);
            upper[c] = s.toUpperCase(Locale.ROOT);
            byLower.computeIfAbsent(lower[c], k -> new ArrayList<>()).add(c);
            byUpper.computeIfAbsent(upper[c], k -> new ArrayList<>()).add(c);
        }
        for (int c = 0; c <= CharSet.MAX; c++) {
            TreeSet<Integer> expected = new TreeSet<>();
            if (lower[c] != null) {
                expected.addAll(byLower.get(lower[c]));
                expected.addAll(byUpper.get(upper[c]));
                expected.remove(c);
            }
            int[] want = expected.stream().mapToInt(Integer::intValue).toArray();
            int[] got = Unicode.variants(c);
            if (!Arrays.equals(want, got)) {
                throw new AssertionError("U+" + Integer.toHexString(c) + ": " + Arrays.toString(got) + " against "
                        + Arrays.toString(want));
            }
        }
    }

    @Test
    void aBackReferenceUnderIBetweenVariantsOfDifferentLength() throws RegexError {
        assertThat(Probe.matches("^(k)\\1$", "i", Dialect.XPATH, "kK")).isTrue();
        assertThat(Probe.matches("^(K)\\1$", "i", Dialect.XPATH, "KK")).isTrue();
        assertThat(Probe.matches("^(s)\\1$", "i", Dialect.XPATH, "sſ")).isTrue();
        assertThat(Probe.matches("^(𐐀)\\1$", "i", Dialect.XPATH, "𐐀𐐨")).isTrue();
        assertThat(Probe.matches("^(ks)\\1$", "i", Dialect.XPATH, "ksKſ")).isTrue();
        assertThat(Probe.matches("^(ks)\\1$", "i", Dialect.XPATH, "ksK")).isFalse();
        assertThat(Probe.matches("^(k)\\1$", "", Dialect.XPATH, "kK")).isFalse();
    }
}
