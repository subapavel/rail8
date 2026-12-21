package dev.rail8.xslt.run;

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
 *   <li>{@code stack}: reads the names of dates first at the end of the stack, and prints how a date in German is
 *   written after it;</li>
 *   <li>{@code format <expression>}: prints what the expression gives;</li>
 * </ul>
 */
public final class DateNamesProbe {

    private DateNamesProbe() { }

    static final String GERMAN = "format-date(xs:date('2002-12-31'), '[MNn] [FNn]', 'de', (), ())";

    private static String run(Engine engine, String x) {
        return String.join(" ", engine.compile(Source.xpath(x, Map.of(), Files.none(), Options.defaults()))
                .run(Input.absent(), Want.strings(2), Bindings.none()));
    }

    /** Whether a read of the names has ended well, on the way up from the end of the stack. */
    private static boolean read;

    /** Recurses to the end of the stack, then reads the names on the way up, at the deepest level where a read ends well. */
    private static void down(long level) {
        try {
            if (level < Long.MAX_VALUE) down(level + 1);
        } catch (StackOverflowError e) {
            // the end of the stack: the levels above read
        }
        if (read) return;
        try {
            DatePicture.readNames();
            read = true;
        } catch (StackOverflowError e) {
            // a level further up reads
        }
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
            case "stack" -> {
                down(0);
                System.out.println("stack " + run(engine, GERMAN));
            }
            case "format" -> System.out.println("format " + run(engine, args[1]));
        }
        System.out.flush();
    }
}
