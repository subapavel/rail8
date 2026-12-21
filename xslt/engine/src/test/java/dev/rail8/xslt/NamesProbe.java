package dev.rail8.xslt;

import java.util.List;
import java.util.Map;

/**
 * The main class of a fresh JVM with a small stack. With {@code edge}, it prints the deepest recursion that completes;
 * with a depth, it makes the JVM's first format of date names, in German, at the bottom of that recursion, and prints
 * what it wrote, or that it met the end of the stack. The format reads the recursion's variable, so that it is not
 * computed as the expression compiles.
 */
public final class NamesProbe {

    private NamesProbe() { }

    static final String FORMAT = "format-dateTime(xs:dateTime('2002-12-31T10:00:00+01:00') + xs:dayTimeDuration('PT' || $n || 'S'),"
            + " '[MNn] [FNn] [EN] [PN] [ZN] [W] [f001]', 'de', (), 'Europe/Berlin')";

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

    public static void main(String[] args) {
        Engine engine = new Engine(Host.sandboxed(), Limits.defaults());
        if (args[0].equals("edge")) {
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
            List<String> deep = run(engine, FORMAT, Integer.parseInt(args[0]));
            System.out.println("deep " + (deep == null ? "end of the stack" : deep));
        }
    }
}
