package dev.rail8.xslt.xml;

import dev.rail8.xslt.Bindings;
import dev.rail8.xslt.BuildError;
import dev.rail8.xslt.Engine;
import dev.rail8.xslt.Files;
import dev.rail8.xslt.Host;
import dev.rail8.xslt.Input;
import dev.rail8.xslt.Limits;
import dev.rail8.xslt.Options;
import dev.rail8.xslt.RunError;
import dev.rail8.xslt.Source;
import dev.rail8.xslt.Want;
import dev.rail8.xslt.run.Limit;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * The main class of a fresh JVM that makes an engine, then has a charset readied first while its thread fails to ready
 * it, and then again while it readies it as the JDK does; it prints the error of the first and the outcome of the second.
 * With {@code run}, a run names the charset by a computed serialization encoding; with {@code compile}, a stylesheet names
 * it in {@code xsl:output}. With {@code interrupted}, the caller that starts the failing thread is interrupted, and the next
 * caller names the charset once that thread has failed.
 */
public final class CharsetFailureProbe {

    private CharsetFailureProbe() { }

    static final String FAILURE = "java.lang.ExceptionInInitializerError; caused by java.lang.IllegalArgumentException: no tables";

    private static final String EXPRESSION = "serialize(parse-xml('<a/>'), map{'encoding': 'ISO-8859-' || '2'})";

    private static final String SHEET = "<xsl:stylesheet version='3.0' xmlns:xsl='http://www.w3.org/1999/XSL/Transform'>"
            + "<xsl:output encoding='ISO-8859-2'/><xsl:template match='/'><a/></xsl:template></xsl:stylesheet>";

    public static void main(String[] args) {
        Engine engine = new Engine(Host.sandboxed(), Limits.defaults());
        if (args[0].equals("interrupted")) {
            interrupted();
            return;
        }
        var jdk = XmlRuntime.warmCoders;
        XmlRuntime.warmCoders = c -> {
            throw new ExceptionInInitializerError(new IllegalArgumentException("no tables"));
        };
        String first = attempt(engine, args[0]);
        XmlRuntime.warmCoders = jdk;
        System.out.println(args[0] + " " + first + "; " + attempt(engine, args[0]));
    }

    /**
     * Has a charset named by a caller that is interrupted while the thread it started is to fail to ready it, lets that thread
     * fail once the JDK's readying is back, then has the next caller name it; prints what each call ended with.
     */
    private static void interrupted() {
        var jdk = XmlRuntime.warmCoders;
        var started = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        var thread = new Thread[1];
        XmlRuntime.warmCoders = c -> {
            thread[0] = Thread.currentThread();
            started.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalArgumentException("no tables");
        };
        Thread.currentThread().interrupt();
        String first = nameIt();
        boolean interrupted = Thread.interrupted();
        try {
            started.await();
            XmlRuntime.warmCoders = jdk;
            go.countDown();
            thread[0].join();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        System.out.println("interrupted " + first + " " + interrupted + " " + nameIt());
    }

    /** What one naming of ISO-8859-2 ended with: {@code ok}, or the code of its {@link Limit}. */
    private static String nameIt() {
        try {
            return XmlRuntime.named("ISO-8859-2") != null ? "ok" : "none";
        } catch (Limit l) {
            return l.code();
        }
    }

    /** What one compile, or one compile and run, gave: the error's kind and code, or {@code ok}. */
    private static String attempt(Engine engine, String mode) {
        try {
            if (mode.equals("run")) {
                engine.compile(Source.xpath(EXPRESSION, Map.of(), Files.none(), Options.defaults()))
                        .run(Input.absent(), Want.strings(1), Bindings.none());
            } else {
                engine.compile(Source.stylesheet("file:///p.xsl", Files.of(Map.of("file:///p.xsl", SHEET.getBytes(StandardCharsets.UTF_8))),
                        Files.none(), Options.defaults()));
            }
            return "ok";
        } catch (RunError e) {
            return "run " + e.kind() + " " + e.code().getLocalPart() + named(e);
        } catch (BuildError e) {
            return "build " + e.code().getLocalPart() + named(e);
        }
    }

    private static String named(RuntimeException e) {
        return e.getMessage().contains(FAILURE) ? " naming the failure" : " " + e.getMessage();
    }
}
