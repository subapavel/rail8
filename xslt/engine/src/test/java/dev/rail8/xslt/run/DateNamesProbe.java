package dev.rail8.xslt.run;

import dev.rail8.xslt.BuildError;
import dev.rail8.xslt.Bindings;
import dev.rail8.xslt.Engine;
import dev.rail8.xslt.Files;
import dev.rail8.xslt.Host;
import dev.rail8.xslt.Input;
import dev.rail8.xslt.Limits;
import dev.rail8.xslt.Options;
import dev.rail8.xslt.Source;
import dev.rail8.xslt.Want;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * The main class of a fresh JVM that makes an engine and then, by its first argument:
 * <ul>
 *   <li>{@code sheet <stylesheet>}: prints {@code made} once the engine is made, compiles the stylesheet, and prints whether
 *   the JVM had read the names of dates once the engine was made and once the stylesheet had compiled;</li>
 *   <li>{@code format <expression>}: prints what the expression gives;</li>
 *   <li>{@code edge}: prints the deepest nesting of elements that a stylesheet may have and still compile;</li>
 *   <li>{@code deep <depth>}: compiles a stylesheet whose call that formats a date in German, the JVM's first, sits in
 *   elements nested that deep, and then prints whether it compiled and how a date in German is written after it.</li>
 * </ul>
 */
public final class DateNamesProbe {

    private DateNamesProbe() { }

    static final String GERMAN = "format-date(xs:date('2002-12-31'), '[MNn] [FNn]', 'de', (), ())";

    /** A stylesheet whose one template nests {@code depth} elements and writes the value of {@code select} in the deepest. */
    private static String nested(String select, int depth) {
        return "<xsl:stylesheet version='3.0' xmlns:xsl='http://www.w3.org/1999/XSL/Transform'"
                + " xmlns:xs='http://www.w3.org/2001/XMLSchema'><xsl:template match='/'>" + "<e>".repeat(depth)
                + "<xsl:value-of select=\"" + select + "\"/>" + "</e>".repeat(depth) + "</xsl:template></xsl:stylesheet>";
    }

    private static boolean compiles(Engine engine, String sheet) {
        try {
            engine.compile(Source.stylesheet("file:///p.xsl", Files.of(Map.of("file:///p.xsl", sheet.getBytes(StandardCharsets.UTF_8))),
                    Files.none(), Options.defaults()));
            return true;
        } catch (BuildError e) {
            return false;
        }
    }

    private static String run(Engine engine, String x) {
        return String.join(" ", engine.compile(Source.xpath(x, Map.of(), Files.none(), Options.defaults()))
                .run(Input.absent(), Want.strings(2), Bindings.none()));
    }

    public static void main(String[] args) {
        Engine engine = new Engine(Host.sandboxed(), Limits.defaults());
        switch (args[0]) {
            case "sheet" -> {
                boolean made = DatePicture.namesRead();
                System.out.println("made");
                System.out.flush();
                engine.compile(Source.stylesheet("file:///p.xsl", Files.of(Map.of("file:///p.xsl", args[1].getBytes(StandardCharsets.UTF_8))),
                        Files.none(), Options.defaults()));
                System.out.println("names " + made + " " + DatePicture.namesRead());
            }
            case "format" -> System.out.println("format " + run(engine, args[1]));
            case "edge" -> {
                int low = 1;
                int high = 2;
                while (compiles(engine, nested("''", high))) {
                    low = high;
                    high *= 2;
                }
                while (high - low > 1) {
                    int mid = (low + high) >>> 1;
                    if (compiles(engine, nested("''", mid))) low = mid; else high = mid;
                }
                System.out.println("edge " + low);
            }
            default -> {
                boolean compiled = compiles(engine, nested(GERMAN, Integer.parseInt(args[1])));
                System.out.println("deep " + (compiled ? "compiled" : "end of the stack") + " " + run(engine, GERMAN));
            }
        }
        System.out.flush();
    }
}
