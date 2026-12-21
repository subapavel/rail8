package dev.rail8.xslt;

import java.util.List;
import java.util.Map;

/**
 * The main class of a fresh JVM with a small stack. With {@code edge}, it prints the deepest recursion that completes;
 * with a depth, it makes the JVM's first format of date names, in German, at the bottom of that recursion, and prints
 * what it wrote, or that it met the end of the stack; with a depth and {@code count}, the same for the first integer
 * counted on from COPTIC EPACT DIGIT ONE by the characters' Unicode names, followed by what a shallow run writes after
 * it. The format reads the recursion's variable, so that it is not computed as the expression compiles. With
 * {@code plain}, it compiles and runs {@link #PLAIN} and prints what it wrote; with {@code number} and a format, it
 * compiles {@link #numbered}, initializes {@link Marker}, then runs it and prints what it wrote; with {@code route} and an
 * XPath expression, the same for that expression.
 */
public final class NamesProbe {

    private NamesProbe() { }

    static final String FORMAT = "format-dateTime(xs:dateTime('2002-12-31T10:00:00+01:00') + xs:dayTimeDuration('PT' || $n || 'S'),"
            + " '[MNn] [FNn] [EN] [PN] [ZN] [W] [f001]', 'de', (), 'Europe/Berlin')";

    /** Three and more counted on from COPTIC EPACT DIGIT ONE, written as the code points of what it writes. */
    static final String COUNT = "string-join(string-to-codepoints(format-integer(3 + $n, '\ud800\udee1')) ! string(.), ' ')";

    private static List<String> run(Engine engine, String body, int depth) {
        String x = "let $f := function($f, $n) { if ($n = 0) then " + body + " else concat($f($f, $n - 1), '') }"
                + " return $f($f, " + depth + ")";
        try {
            return engine.compile(Source.xpath(x, Map.of(), Files.none(), Options.defaults()))
                    .run(Input.absent(), Want.strings(2), Bindings.none());
        } catch (RunError e) {
            return null;
        }
    }

    /** A stylesheet whose pictures are all fixed and count nothing by name. */
    static final String PLAIN = "<xsl:stylesheet xmlns:xsl='http://www.w3.org/1999/XSL/Transform' version='3.0'>"
            + "<xsl:template name='xsl:initial-template'><xsl:for-each select='1 to 3'>"
            + "<xsl:number value='.' format='1'/><xsl:number value='.' format='&#x2460;'/><xsl:number value='.' format='Ww'/>"
            + "<xsl:value-of select=\"format-integer(., 'i'), format-integer(., '&#x2776;'),"
            + " format-date(xs:date('2024-05-06'), '[D1] [Mi]')\" xmlns:xs='http://www.w3.org/2001/XMLSchema'/>"
            + "</xsl:for-each></xsl:template></xsl:stylesheet>";

    /** A stylesheet that numbers three by xsl:number with the format attribute {@code format}. */
    static String numbered(String format) {
        return "<xsl:stylesheet xmlns:xsl='http://www.w3.org/1999/XSL/Transform' xmlns:xs='http://www.w3.org/2001/XMLSchema'"
                + " version='3.0'>"
                + "<xsl:template name='xsl:initial-template'><xsl:variable name='n'><xsl:number value='3' format=\"" + format
                + "\"/></xsl:variable><xsl:value-of select='string-to-codepoints($n)'/></xsl:template></xsl:stylesheet>";
    }

    /** Initialized only to mark, in a log of the classes initialized, where the run starts. */
    static final class Marker {
        static final long AT = System.nanoTime();
    }

    private static Program stylesheet(Engine engine, String text) {
        String uri = "file:///s/main.xsl";
        return engine.compile(Source.stylesheet(uri, Files.of(Map.of(uri, text.getBytes(java.nio.charset.StandardCharsets.UTF_8))),
                Files.none(), Options.defaults()));
    }

    private static Program xpath(Engine engine, String text) {
        return engine.compile(Source.xpath(text, Map.of(), Files.none(), Options.defaults()));
    }

    public static void main(String[] args) {
        Engine engine = new Engine(Host.sandboxed(), Limits.defaults());
        if (args[0].equals("route")) {
            Program program = xpath(engine, args[1]);
            if (Marker.AT == 0) throw new IllegalStateException();
            System.out.println("route " + program.run(Input.absent(), Want.strings(10), Bindings.none()));
        } else if (args[0].equals("plain")) {
            System.out.println("plain " + stylesheet(engine, PLAIN).run(Input.absent(), Want.strings(10), Bindings.none()));
        } else if (args[0].equals("number")) {
            Program program = stylesheet(engine, numbered(args[1]));
            if (Marker.AT == 0) throw new IllegalStateException();
            System.out.println("number " + program.run(Input.absent(), Want.strings(10), Bindings.none()));
        } else if (args[0].equals("edge")) {
            int low = 1;
            int high = 2;
            while (run(engine, "''", high) != null) {
                low = high;
                high *= 2;
            }
            while (high - low > 1) {
                int mid = (low + high) >>> 1;
                if (run(engine, "''", mid) != null) low = mid; else high = mid;
            }
            System.out.println("edge " + low);
        } else {
            boolean count = args.length > 1 && args[1].equals("count");
            List<String> deep = run(engine, count ? COUNT : FORMAT, Integer.parseInt(args[0]));
            // with count, a shallow run after the deep one: a table the deep run left half read would fail it
            String after = count ? " then " + run(engine, COUNT, 0) : "";
            System.out.println("deep " + (deep == null ? "end of the stack" : deep) + after);
        }
    }
}
