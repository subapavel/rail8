package dev.rail8.xslt.run;

import dev.rail8.xslt.Engine;
import dev.rail8.xslt.Files;
import dev.rail8.xslt.Host;
import dev.rail8.xslt.Limits;
import dev.rail8.xslt.Options;
import dev.rail8.xslt.Source;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * The main class of a fresh JVM: it makes an engine, compiles the stylesheet its argument holds, and prints whether the
 * JVM had read the names of dates once the engine was made and once the stylesheet had compiled.
 */
public final class DateNamesProbe {

    private DateNamesProbe() { }

    public static void main(String[] args) {
        Engine engine = new Engine(Host.sandboxed(), Limits.defaults());
        boolean made = DatePicture.namesRead();
        engine.compile(Source.stylesheet("file:///p.xsl", Files.of(Map.of("file:///p.xsl", args[0].getBytes(StandardCharsets.UTF_8))),
                Files.none(), Options.defaults()));
        System.out.println("names " + made + " " + DatePicture.namesRead());
    }
}
