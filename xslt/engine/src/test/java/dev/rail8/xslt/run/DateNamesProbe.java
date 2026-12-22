package dev.rail8.xslt.run;

import dev.rail8.xslt.Bindings;
import dev.rail8.xslt.BuildError;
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
import java.util.concurrent.CountDownLatch;

/**
 * The main class of a fresh JVM that makes an engine and then, by its first argument:
 * <ul>
 *   <li>{@code sheet <stylesheet>}: prints {@code made} once the engine is made, compiles the stylesheet, and prints whether
 *   the JVM had read the names of dates once the engine was made and once the stylesheet had compiled;</li>
 *   <li>{@code stack}: reads the names of dates first at the end of the stack, and prints how a date in German is
 *   written after it;</li>
 *   <li>{@code interrupt}: has the names read by a caller that is interrupted, then by one that is not, and prints
 *   what the first call ended with, whether the interrupt stayed set, and whether the names counted as read after each;</li>
 *   <li>{@code fail <stylesheet>}: compiles the stylesheet while the read of the names throws, then while it is the
 *   JDK's, and prints the error of the first compile and whether the names counted as read after each;</li>
 *   <li>{@code interrupted-fail}: has the names read by a caller that is interrupted while the read it started is to fail,
 *   lets that read fail once the JDK's is back, then has them read by the next caller, and prints what each call ended
 *   with, whether the interrupt stayed set, and whether the names counted as read at the end;</li>
 *   <li>{@code format <expression>}: prints what the expression gives;</li>
 * </ul>
 */
public final class DateNamesProbe {

    private DateNamesProbe() { }

    static final String GERMAN = "format-date(xs:date('2002-12-31'), '[MNn] [FNn]', 'de', (), ())";

    private static void compile(Engine engine, String sheet) {
        engine.compile(Source.stylesheet("file:///p.xsl", Files.of(Map.of("file:///p.xsl", sheet.getBytes(StandardCharsets.UTF_8))),
                Files.none(), Options.defaults()));
    }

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

    /** What one call of {@link DatePicture#readNames()} ended with: {@code read}, or the code of its {@link Limit}. */
    private static String readNames() {
        try {
            DatePicture.readNames();
            return "read";
        } catch (Limit l) {
            return l.code();
        }
    }

    public static void main(String[] args) {
        Engine engine = new Engine(Host.sandboxed(), Limits.defaults());
        switch (args[0]) {
            case "sheet" -> {
                boolean made = DatePicture.namesRead();
                System.out.println("made");
                System.out.flush();
                compile(engine, args[1]);
                System.out.println("names " + made + " " + DatePicture.namesRead());
            }
            case "stack" -> {
                down(0);
                System.out.println("stack " + run(engine, GERMAN));
            }
            case "interrupt" -> {
                Thread.currentThread().interrupt();
                String first;
                try {
                    DatePicture.readNames();
                    first = "read";
                } catch (Limit l) {
                    first = l.code();
                }
                boolean interrupted = Thread.interrupted();
                boolean after = DatePicture.namesRead();
                DatePicture.readNames();
                System.out.println("interrupt " + first + " " + interrupted + " " + after + " " + DatePicture.namesRead());
            }
            case "fail" -> {
                String sheet = args[1];
                var jdk = DatePicture.read;
                DatePicture.read = () -> {
                    throw new ExceptionInInitializerError(new IllegalArgumentException("no names"));
                };
                String first;
                try {
                    compile(engine, sheet);
                    first = "compiled";
                } catch (BuildError e) {
                    first = e.code().getLocalPart() + (e.getMessage().endsWith(": the JDK could not read the names of dates: "
                            + "java.lang.ExceptionInInitializerError; caused by java.lang.IllegalArgumentException: no names")
                            ? " naming the failure" : " " + e.getMessage());
                }
                boolean after = DatePicture.namesRead();
                DatePicture.read = jdk;
                compile(engine, sheet);
                System.out.println("fail " + first + "; " + after + " " + DatePicture.namesRead());
            }
            case "interrupted-fail" -> {
                var jdk = DatePicture.read;
                var started = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        var thread = new Thread[1];
                DatePicture.read = () -> {
                    thread[0] = Thread.currentThread();
                    started.countDown();
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IllegalArgumentException("no names");
                };
                Thread.currentThread().interrupt();
                String first = readNames();
                boolean interrupted = Thread.interrupted();
                DatePicture.read = jdk;
                try {
                    started.await();
                    go.countDown();
                    thread[0].join();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                System.out.println("interrupted-fail " + first + " " + interrupted + " " + readNames() + " " + DatePicture.namesRead());
            }
            case "format" -> System.out.println("format " + run(engine, args[1]));
        }
        System.out.flush();
    }
}
