package dev.rail8.xslt;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The index of a key over the input runs share: kept with the input's tree when the key's values depend on nothing that
 * may differ between runs, built by each run otherwise, and charged to every run that uses it.
 */
class KeySharingTest {

    private static final Engine ENGINE = new Engine(Host.sandboxed(), Limits.defaults());
    private static final String XSL = "xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\"";
    private static final int THREADS = 8;
    private static final int RUNS_EACH = 250;

    /** A text-output stylesheet whose declarations are {@code body}, with a parameter {@code p}, by default empty. */
    private static Program compile(String body, Options options) {
        return compile(ENGINE, body, options);
    }

    /** {@link #compile(String, Options)} on {@code engine}. */
    private static Program compile(Engine engine, String body, Options options) {
        String main = "<xsl:stylesheet " + XSL + " xmlns:xs=\"http://www.w3.org/2001/XMLSchema\" xmlns:f=\"f\""
                + " version=\"3.0\"><xsl:output method=\"text\"/><xsl:param name=\"p\" select=\"''\"/>" + body
                + "</xsl:stylesheet>";
        String uri = "file:///s/main.xsl";
        return engine.compile(Source.stylesheet(uri, Files.of(Map.of(uri, main.getBytes(StandardCharsets.UTF_8))), Files.none(), options));
    }

    /** An input of {@code n} elements {@code i}, the k-th with {@code k="a<k>"} and {@code n="<k>"}. */
    private static Input input(int n) {
        StringBuilder x = new StringBuilder("<r>");
        for (int k = 0; k < n; k++) x.append("<i k='a").append(k).append("' n='").append(k).append("'/>");
        byte[] b = x.append("</r>").toString().getBytes(StandardCharsets.UTF_8);
        return Input.of(() -> new ByteArrayInputStream(b), b.length, b.length);
    }

    private static String run(Program p, Input in, Bindings b) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        p.run(in, Want.serialized(out, Long.MAX_VALUE), b);
        return out.toString(StandardCharsets.UTF_8);
    }

    private static Bindings params(String... nameAndExpression) {
        Bindings.Builder b = Bindings.builder();
        for (int i = 0; i < nameAndExpression.length; i += 2) b.param(nameAndExpression[i], nameAndExpression[i + 1]);
        return b.build();
    }

    /** The template that searches key {@code k} for {@code a7} followed by {@code $p}, and writes what it finds. */
    private static final String SEARCH = "<xsl:template match=\"/\"><xsl:value-of select=\"key('k', concat('a7', $p))/@n\"/></xsl:template>";

    /**
     * Runs {@code p} on {@code in} {@link #THREADS} × {@link #RUNS_EACH} times at once, run r with {@code bind(r)}, and
     * gives each run whose output is not {@code expected(r)}.
     */
    private static List<String> together(Program p, Input in, java.util.function.IntFunction<Bindings> bind,
                                         java.util.function.IntFunction<String> expected) throws Exception {
        ConcurrentLinkedQueue<String> wrong = new ConcurrentLinkedQueue<>();
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                int thread = t;
                done.add(pool.submit(() -> {
                    for (int i = 0; i < RUNS_EACH; i++) {
                        int r = thread * RUNS_EACH + i;
                        String out = run(p, in, bind.apply(r));
                        if (!out.equals(expected.apply(r))) wrong.add(r + ": " + out);
                    }
                }));
            }
            for (Future<?> f : done) f.get();
        } finally {
            pool.shutdown();
        }
        return new ArrayList<>(wrong);
    }

    @Test
    void aKeyOfTheNodesAloneIsBuiltOnceAndServesEveryRunOnTheInput() throws Exception {
        Program p = compile("<xsl:key name=\"k\" match=\"i\" use=\"upper-case(@k)\"/>"
                + "<xsl:template match=\"/\"><xsl:value-of select=\"key('k', $p)/@n\"/></xsl:template>", Options.defaults());
        Input in = input(2000);
        assertThat(run(p, in, params("p", "'A5'"))).isEqualTo("5");
        assertThat(in.kept().keptCount()).isEqualTo(1);
        assertThat(in.kept().keptFound()).isZero();

        List<String> wrong = together(p, in, r -> params("p", "'A" + r % 2000 + "'"), r -> Integer.toString(r % 2000));

        assertThat(wrong).isEmpty();
        assertThat(in.kept().keptCount()).isEqualTo(1);
        assertThat(in.kept().keptFound()).isEqualTo(THREADS * RUNS_EACH);
    }

    @Test
    void aKeyWhoseValuesNeedNothingOfTheRunIsKeptWithTheInput() {
        for (String key : List.of(
                "<xsl:key name=\"k\" match=\"i\" use=\"@k\"/>",
                "<xsl:key name=\"k\" match=\"i\" use=\"concat(@k, substring('z', 1, 0))\"/>",
                "<xsl:key name=\"k\" match=\"i\" use=\"current()/@k\"/>",
                "<xsl:key name=\"k\" match=\"i[@n &lt; 100]\" use=\"let $x := @k return string($x)\"/>",
                "<xsl:key name=\"k\" match=\"i\" use=\"(function($a) { string($a) })(@k)\"/>",
                "<xsl:key name=\"k\" match=\"i\"><xsl:variable name=\"v\" select=\"@k\"/><xsl:value-of select=\"$v\"/></xsl:key>")) {
            Input in = input(100);
            assertThat(run(compile(key + SEARCH, Options.defaults()), in, Bindings.none())).as(key).isEqualTo("7");
            assertThat(in.kept().keptCount()).as(key).isEqualTo(1);
        }
    }

    @Test
    void aKeyWhoseValuesMayDifferBetweenRunsIsBuiltByEachRun() {
        for (String key : List.of(
                "<xsl:key name=\"k\" match=\"i\" use=\"concat(@k, $p)\"/>",
                "<xsl:variable name=\"g\" select=\"''\"/><xsl:key name=\"k\" match=\"i\" use=\"concat(@k, $g)\"/>",
                "<xsl:key name=\"k\" match=\"i[$p = '']\" use=\"@k\"/>",
                "<xsl:key name=\"k\" match=\"i\" use=\"@k, current-dateTime()[false()]\"/>",
                "<xsl:key name=\"k\" match=\"i\" use=\"@k, generate-id()[false()]\"/>",
                "<xsl:key name=\"k\" match=\"i\" use=\"function-lookup(QName('http://www.w3.org/2005/xpath-functions', 'string'), 1)(@k)\"/>",
                "<xsl:function name=\"f:k\"><xsl:param name=\"n\"/><xsl:sequence select=\"string($n/@k)\"/></xsl:function>"
                        + "<xsl:key name=\"k\" match=\"i\" use=\"f:k(.)\"/>",
                "<xsl:key name=\"j\" match=\"i\" use=\"@k\"/><xsl:key name=\"k\" match=\"i\" use=\"key('j', @k)/@k\"/>",
                "<xsl:template name=\"t\"><xsl:value-of select=\"@k\"/></xsl:template>"
                        + "<xsl:key name=\"k\" match=\"i\"><xsl:call-template name=\"t\"/></xsl:key>",
                "<xsl:attribute-set name=\"s\"><xsl:attribute name=\"a\" select=\"$p\"/></xsl:attribute-set>"
                        + "<xsl:key name=\"k\" match=\"i\"><xsl:element name=\"e\" use-attribute-sets=\"s\"><xsl:value-of select=\"@k\"/></xsl:element></xsl:key>")) {
            Input in = input(100);
            assertThat(run(compile(key + SEARCH, Options.defaults()), in, Bindings.none())).as(key).isEqualTo("7");
            // Key j, which key k searches, needs nothing of the run, and is kept itself.
            assertThat(in.kept().keptCount()).as(key).isEqualTo(key.contains("name=\"j\"") ? 1 : 0);
        }
    }

    @Test
    void aKeyOfTheRunsParametersGivesEachRunItsOwnNodesWhileRunsShareTheInput() throws Exception {
        Program p = compile("<xsl:key name=\"k\" match=\"i\" use=\"concat(@k, $p)\"/>" + SEARCH, Options.defaults());
        Input in = input(100);

        List<String> wrong = together(p, in, r -> params("p", r % 2 == 0 ? "''" : "'x'"), r -> "7");

        assertThat(wrong).isEmpty();
        assertThat(in.kept().keptCount()).isZero();
    }

    @Test
    void aRunWhoseImplicitTimezoneDiffersBuildsItsOwnIndex() {
        java.util.concurrent.atomic.AtomicReference<java.time.Instant> now =
                new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.parse("2020-01-15T12:00:00Z"));
        Engine prague = new Engine(new Host(now::get, java.time.ZoneId.of("Europe/Prague"), Diagnostics.discard()), Limits.defaults());
        String main = "<xsl:stylesheet " + XSL + " xmlns:xs=\"http://www.w3.org/2001/XMLSchema\" version=\"3.0\">"
                + "<xsl:output method=\"text\"/><xsl:param name=\"at\"/><xsl:key name=\"k\" match=\"i\" use=\"xs:dateTime(@d)\"/>"
                + "<xsl:template match=\"/\"><xsl:value-of select=\"key('k', xs:dateTime($at))/@n\"/></xsl:template></xsl:stylesheet>";
        String uri = "file:///s/main.xsl";
        Program p = prague.compile(Source.stylesheet(uri, Files.of(Map.of(uri, main.getBytes(StandardCharsets.UTF_8))), Files.none(), Options.defaults()));
        byte[] b = "<r><i d='2020-03-01T10:00:00' n='x'/></r>".getBytes(StandardCharsets.UTF_8);
        Input in = Input.of(() -> new ByteArrayInputStream(b), b.length, b.length);

        assertThat(run(p, in, params("at", "'2020-03-01T10:00:00+01:00'"))).isEqualTo("x");
        now.set(java.time.Instant.parse("2020-07-15T12:00:00Z"));
        assertThat(run(p, in, params("at", "'2020-03-01T10:00:00+02:00'"))).isEqualTo("x");
        assertThat(run(p, in, params("at", "'2020-03-01T10:00:00+01:00'"))).isEmpty();
        now.set(java.time.Instant.parse("2020-01-16T12:00:00Z"));
        assertThat(run(p, in, params("at", "'2020-03-01T10:00:00+01:00'"))).isEqualTo("x");
        assertThat(in.kept().keptCount()).isEqualTo(1);
        assertThat(in.kept().keptFound()).isEqualTo(3);
    }

    @Test
    void aTreeKeepsAtMostItsLimitOfIndexes() {
        StringBuilder keys = new StringBuilder();
        StringBuilder search = new StringBuilder("0");
        for (int k = 0; k <= dev.rail8.xslt.tree.Tree.MAX_KEPT; k++) {
            keys.append("<xsl:key name=\"k").append(k).append("\" match=\"i\" use=\"@k\"/>");
            search.append(" + count(key('k").append(k).append("', 'a7'))");
        }
        Program p = compile(keys + "<xsl:template match=\"/\"><xsl:value-of select=\"" + search + "\"/></xsl:template>", Options.defaults());
        Input in = input(10);
        assertThat(run(p, in, Bindings.none())).isEqualTo(Integer.toString(dev.rail8.xslt.tree.Tree.MAX_KEPT + 1));
        assertThat(in.kept().keptCount()).isEqualTo(dev.rail8.xslt.tree.Tree.MAX_KEPT);
    }

    /** A stylesheet that builds a string of {@code $extra} × 8 characters, and searches key {@code k} when {@code $use}. */
    private static final String EXTRA = "<xsl:param name=\"extra\" as=\"xs:integer\" select=\"0\"/>"
            + "<xsl:param name=\"use\" as=\"xs:boolean\" select=\"true()\"/><xsl:key name=\"k\" match=\"i\" use=\"@k\"/>"
            + "<xsl:template match=\"/\"><xsl:variable name=\"big\" select=\"string-join((1 to $extra) ! 'abcdefgh')\"/>"
            + "<xsl:value-of select=\"string-length($big), if ($use) then key('k', 'a7')/@n else ()\"/></xsl:template>";

    /**
     * The bytes a later run is charged for the input's tree are those its parse cost the run that built it, and a parse
     * costs more on an engine whose scratch sets are new: each half runs on an engine of its own, so that the input is
     * parsed on an engine that has parsed only the stylesheet, whatever other tests ran before.
     */
    @Test
    void aRunThatTakesAKeptIndexIsChargedTheBytesAndFuelItsBuildWasCharged() {
        Program built = compile(new Engine(Host.sandboxed(), Limits.defaults()), EXTRA,
                Options.defaults().limits(Limits.defaults().builtBytes(8_000_000)));
        Input in = input(20_000);
        assertThat(run(built, in, Bindings.none())).isEqualTo("0 7");
        assertThat(in.kept().keptCount()).isEqualTo(1);
        assertThatThrownBy(() -> run(built, in, params("extra", "300000"))).isInstanceOfSatisfying(RunError.class,
                e -> assertThat(e.code().getLocalPart()).isEqualTo("LIMIT-BUILT"));
        assertThat(run(built, in, params("extra", "300000", "use", "false()"))).isEqualTo("2400000");

        Program fuel = compile(new Engine(Host.sandboxed(), Limits.defaults()), EXTRA,
                Options.defaults().limits(Limits.defaults().fuel(1_250_000)));
        Input again = input(20_000);
        assertThat(run(fuel, again, Bindings.none())).isEqualTo("0 7");
        assertThat(again.kept().keptCount()).isEqualTo(1);
        assertThatThrownBy(() -> run(fuel, again, params("extra", "300000"))).isInstanceOfSatisfying(RunError.class,
                e -> assertThat(e.code().getLocalPart()).isEqualTo("LIMIT-FUEL"));
        assertThat(run(fuel, again, params("extra", "300000", "use", "false()"))).isEqualTo("2400000");
    }
}
