package dev.rail8.xslt;

import dev.rail8.xslt.xml.XmlRuntime;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.net.URI;
import java.nio.charset.Charset;
import java.text.DateFormatSymbols;
import java.text.Normalizer;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.chrono.IsoEra;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.time.temporal.IsoFields;
import java.util.Locale;

/**
 * Initializes, once and before any run, the classes a run would otherwise initialize on first use: every class of the
 * engine that has a static initializer, and the JDK's classes behind the normalization forms, the charsets the reader
 * detects without a declaration, URIs, dates and their names, locales and their case mappings, decimals and the strings
 * of numbers. A charset that a declaration names is made ready when an input first names it ({@link XmlRuntime#ready});
 * the offsets of a host's zone, as an engine for that host is made ({@link #zone}). A class whose initializer meets the
 * end of the stack fails, and stays failed for the life of the JVM; one initialized here, by {@link Engine} as it loads,
 * never runs its initializer deep in a run. The JDK's first read of the names of dates is made here too: one that meets
 * the end of the stack falls back to the root locale's names and keeps them for the life of the JVM.
 */
final class Classes {

    private Classes() { }

    /** The engine's classes that have a static initializer, by binary name. */
    static final String[] WITH_INITIALIZERS = {
            "dev.rail8.xslt.Bindings",
            "dev.rail8.xslt.Input",
            "dev.rail8.xslt.Limits",
            "dev.rail8.xslt.Options",
            "dev.rail8.xslt.Program",
            "dev.rail8.xslt.Program$1",
            "dev.rail8.xslt.RunError$Kind",
            "dev.rail8.xslt.Want",
            "dev.rail8.xslt.Want$Kind",
            "dev.rail8.xslt.ir.Lower$1",
            "dev.rail8.xslt.ir.Optimizer$1",
            "dev.rail8.xslt.regex.CharSet",
            "dev.rail8.xslt.regex.Dialect",
            "dev.rail8.xslt.regex.Literal",
            "dev.rail8.xslt.regex.NameChars",
            "dev.rail8.xslt.regex.Parser",
            "dev.rail8.xslt.regex.Regex",
            "dev.rail8.xslt.regex.RegexError$Kind",
            "dev.rail8.xslt.regex.RegexLimits",
            "dev.rail8.xslt.regex.RegexRun",
            "dev.rail8.xslt.regex.Regexes",
            "dev.rail8.xslt.regex.Unicode",
            "dev.rail8.xslt.regex.Unicode$Blocks",
            "dev.rail8.xslt.regex.Unicode$Categories",
            "dev.rail8.xslt.regex.Unicode$Variants",
            "dev.rail8.xslt.run.Arith$1",
            "dev.rail8.xslt.run.Casts",
            "dev.rail8.xslt.run.Casts$1",
            "dev.rail8.xslt.run.Collation",
            "dev.rail8.xslt.run.Compiled",
            "dev.rail8.xslt.run.Compiler",
            "dev.rail8.xslt.run.Ctx",
            "dev.rail8.xslt.run.DatePicture",
            "dev.rail8.xslt.run.DecimalFormats",
            "dev.rail8.xslt.run.DecimalFormats$Format",
            "dev.rail8.xslt.run.IetfDate",
            "dev.rail8.xslt.run.JsonFunctions",
            "dev.rail8.xslt.run.JsonFunctions$ToTree",
            "dev.rail8.xslt.run.JsonReader",
            "dev.rail8.xslt.run.JsonReader$Duplicates",
            "dev.rail8.xslt.run.Library",
            "dev.rail8.xslt.run.Match",
            "dev.rail8.xslt.run.Match$AnyAttribute",
            "dev.rail8.xslt.run.Match$AnyNode",
            "dev.rail8.xslt.run.Nav$10",
            "dev.rail8.xslt.run.Nodes2",
            "dev.rail8.xslt.run.Nodes2$1",
            "dev.rail8.xslt.run.Numbering",
            "dev.rail8.xslt.run.Numbering$English",
            "dev.rail8.xslt.run.Numbering$French",
            "dev.rail8.xslt.run.Numbering$German",
            "dev.rail8.xslt.run.Numbering$Italian",
            "dev.rail8.xslt.run.Ops$1",
            "dev.rail8.xslt.run.Patterns",
            "dev.rail8.xslt.run.Patterns$1",
            "dev.rail8.xslt.run.Random",
            "dev.rail8.xslt.run.Random$Next",
            "dev.rail8.xslt.run.Random$Permute",
            "dev.rail8.xslt.run.Serialize",
            "dev.rail8.xslt.run.UserFunction$Memo",
            "dev.rail8.xslt.run.Values$4",
            "dev.rail8.xslt.run.XmlToJson",
            "dev.rail8.xslt.schema.XsdVersion",
            "dev.rail8.xslt.ser.Adaptive",
            "dev.rail8.xslt.ser.Adaptive$1",
            "dev.rail8.xslt.ser.Json",
            "dev.rail8.xslt.ser.Markup",
            "dev.rail8.xslt.ser.Out",
            "dev.rail8.xslt.ser.Params",
            "dev.rail8.xslt.tree.Hashing",
            "dev.rail8.xslt.tree.Ids",
            "dev.rail8.xslt.types.SimpleType",
            "dev.rail8.xslt.types.SimpleTypes",
            "dev.rail8.xslt.types.SimpleTypes$1",
            "dev.rail8.xslt.types.Values",
            "dev.rail8.xslt.xdm.ArrayItem",
            "dev.rail8.xslt.xdm.AtomicValue",
            "dev.rail8.xslt.xdm.AtomicValue$1",
            "dev.rail8.xslt.xdm.BinaryValue",
            "dev.rail8.xslt.xdm.BooleanValue",
            "dev.rail8.xslt.xdm.BuiltInType",
            "dev.rail8.xslt.xdm.BuiltInType$Variety",
            "dev.rail8.xslt.xdm.DateTimeValue$1",
            "dev.rail8.xslt.xdm.DoubleValue",
            "dev.rail8.xslt.xdm.IntegerRange",
            "dev.rail8.xslt.xdm.IntegerValue",
            "dev.rail8.xslt.xdm.IntegerValue$1",
            "dev.rail8.xslt.xdm.ItemType",
            "dev.rail8.xslt.xdm.ItemType$AnyArrayTest",
            "dev.rail8.xslt.xdm.ItemType$AnyFunctionTest",
            "dev.rail8.xslt.xdm.ItemType$AnyItem",
            "dev.rail8.xslt.xdm.ItemType$AnyMapTest",
            "dev.rail8.xslt.xdm.ItemType$AnyNode",
            "dev.rail8.xslt.xdm.Items",
            "dev.rail8.xslt.xdm.MapItem",
            "dev.rail8.xslt.xdm.MapItem$BitmapNode",
            "dev.rail8.xslt.xdm.Occurrence",
            "dev.rail8.xslt.xdm.SequenceIterator",
            "dev.rail8.xslt.xdm.SequenceType",
            "dev.rail8.xslt.xdm.StringValue",
            "dev.rail8.xslt.xdm.StringValue$1",
            "dev.rail8.xslt.xdm.XmlChars",
            "dev.rail8.xslt.xml.Feed$Kind",
            "dev.rail8.xslt.xml.ParseError$Reason",
            "dev.rail8.xslt.xml.Rule",
            "dev.rail8.xslt.xml.Shape",
            "dev.rail8.xslt.xml.XmlRuntime",
            "dev.rail8.xslt.xml.XmlRuntime$Bounds",
            "dev.rail8.xslt.xml.XmlScanner",
            "dev.rail8.xslt.xpath.Axis",
            "dev.rail8.xslt.xpath.Lexer",
            "dev.rail8.xslt.xpath.Op",
            "dev.rail8.xslt.xpath.StaticContext",
            "dev.rail8.xslt.xpath.XPathParser",
            "dev.rail8.xslt.xsl.Apply$1",
            "dev.rail8.xslt.xsl.Apply$WithParams",
            "dev.rail8.xslt.xsl.Build",
            "dev.rail8.xslt.xsl.Exposure",
            "dev.rail8.xslt.xsl.Mode$NoMatch",
            "dev.rail8.xslt.xsl.Names",
            "dev.rail8.xslt.xsl.Pattern$1",
            "dev.rail8.xslt.xsl.Patterns$1",
            "dev.rail8.xslt.xsl.Sheet",
            "dev.rail8.xslt.xsl.XCtx$Args",
            "dev.rail8.xslt.xsl.XElem",
            "dev.rail8.xslt.xsl.XFunctions"
    };

    /** Initializes them all; an engine class that is missing is an error of the build. */
    static void initialize() {
        ClassLoader loader = Classes.class.getClassLoader();
        for (String name : WITH_INITIALIZERS) {
            try {
                Class.forName(name, true, loader);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("an engine class is missing: " + name, e);
            }
        }
        for (Normalizer.Form f : Normalizer.Form.values()) Normalizer.normalize("\u00C5\uFB01", f);
        // UTF-8, which the serializer decodes, and the charsets the reader detects without a declaration; any other is made
        // ready as an input or an output first names it
        for (String name : new String[] {"UTF-8", "UTF-32BE", "UTF-32LE", "IBM037"}) XmlRuntime.ready(Charset.forName(name));
        URI.create("http://a.example/b/c").resolve("../d?e#f").normalize();
        zone(ZoneOffset.UTC);
        var _ = new BigDecimal("1.50").divide(BigDecimal.valueOf(3), MathContext.DECIMAL128).toPlainString();
        var _ = BigInteger.TEN.pow(40).toString();
        var _ = Double.toString(1.5e300) + Float.toString(1.5f);
        var _ = LocalDate.EPOCH.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR) + Month.JANUARY.getDisplayName(TextStyle.FULL, Locale.ROOT)
                + DayOfWeek.MONDAY.getDisplayName(TextStyle.FULL, Locale.ROOT) + IsoEra.CE.getDisplayName(TextStyle.SHORT, Locale.ROOT)
                + DateFormatSymbols.getInstance(Locale.ROOT).getAmPmStrings()[0]
                + DateTimeFormatter.ofPattern("zzz", Locale.ROOT).format(ZonedDateTime.ofInstant(Instant.EPOCH, ZoneId.of("Europe/London")));
        var _ = "\u03A3\u0130I".toLowerCase(Locale.forLanguageTag("lt")) + "i\u0307".toUpperCase(Locale.forLanguageTag("tr"));
    }

    /**
     * Initializes the classes behind dates and the offsets of {@code zone}, before and after the transitions its rules
     * list; {@link Engine} calls it with its host's implicit zone, so only a host in a named zone loads the rules of the
     * named zones.
     */
    static void zone(ZoneId zone) {
        var _ = LocalDateTime.ofInstant(Instant.EPOCH, ZoneOffset.ofHours(1)).atOffset(ZoneOffset.UTC).getOffset().getRules();
        for (String at : new String[] {"1970-01-01T00:00:00Z", "2024-05-06T07:08:09Z", "2200-07-01T00:00:00Z"}) {
            var _ = zone.getRules().getOffset(Instant.parse(at));
        }
    }
}
