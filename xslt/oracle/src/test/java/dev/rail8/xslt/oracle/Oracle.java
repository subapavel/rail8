package dev.rail8.xslt.oracle;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * The differential oracle: two sides run the same cases, and a case on which they neither give the same result nor raise
 * the same error is a divergence. A case either side cannot run yet is counted, not compared; so is a case a side does
 * not finish within {@link #PATIENCE}, as Saxon-HE has no limits of its own, and its thread is left to end in the
 * background.
 */
final class Oracle {

    private Oracle() { }

    static final Duration PATIENCE = Duration.ofSeconds(20);

    private static final ExecutorService RUNS = Executors.newCachedThreadPool(r -> {
        // the stack the engine asks of its host, so that both sides run as deep as they would in a build
        Thread t = new Thread(null, r, "oracle-run", 64L << 20);
        t.setDaemon(true);
        return t;
    });

    /** What {@code run} gives, or, when it does not finish within {@link #PATIENCE}, that {@code side} cannot run the case. */
    static Outcome timed(Supplier<Outcome> run, String side, String what) {
        Future<Outcome> f = RUNS.submit(run::get);
        try {
            return f.get(PATIENCE.toSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            return new Outcome.Cannot(side + " did not finish within " + PATIENCE.toSeconds() + " s");
        } catch (ExecutionException e) {
            throw new IllegalStateException("a side failed on " + what, e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * A case on which the sides disagree: its source, and the smallest form of it that still diverges (the source itself,
     * but for the fuzzer's), with what each side gave for that form.
     */
    record Divergence(String id, String source, String shrunk, Outcome first, Outcome second) { }

    /**
     * What a run of the oracle found.
     *
     * @param ids every case run, compared or not
     * @param same the cases on which the sides agree
     * @param cannot per reason, the cases a side could not run
     * @param divergences the cases on which they disagree
     */
    record Report(List<String> ids, int same, Map<String, Integer> cannot, List<Divergence> divergences) {

        int notCompared() { return cannot.values().stream().mapToInt(Integer::intValue).sum(); }

        Report plus(Report o) {
            List<String> i = new ArrayList<>(ids);
            i.addAll(o.ids);
            Map<String, Integer> c = new TreeMap<>(cannot);
            o.cannot.forEach((k, v) -> c.merge(k, v, Integer::sum));
            List<Divergence> d = new ArrayList<>(divergences);
            d.addAll(o.divergences);
            return new Report(i, same + o.same, c, d);
        }
    }

    /** {@code cases} run on both sides. */
    static Report cases(List<Case> cases, Side first, Side second) {
        Tally t = new Tally();
        for (Case c : cases) {
            Outcome a = timed(() -> c.run(first), first.name(), c.id());
            Outcome b = timed(() -> c.run(second), second.name(), c.id());
            String source = c.expression() != null ? c.expression() : c.stylesheet().toString();
            if (t.count(c.id(), a, b)) t.divergences.add(new Divergence(c.id(), source, source, a, b));
        }
        return t.report();
    }

    /**
     * The fuzzer's expressions of the seeds from {@code from} below {@code to}, run on both sides over
     * {@link Gen#DOCUMENT}; each divergence shrunk to the smallest expression that still diverges.
     */
    static Report fuzz(long from, long to, Side first, Side second) {
        Tally t = new Tally();
        for (long seed = from; seed < to; seed++) {
            Gen.Expr e = Gen.expression(seed);
            Outcome a = run(e, first);
            Outcome b = run(e, second);
            String id = Gen.VERSION + "/" + seed;
            if (t.count(id, a, b)) {
                Gen.Expr small = Gen.shrink(e, x -> diverge(run(x, first), run(x, second)));
                t.divergences.add(new Divergence(id, e.text(), small.text(), run(small, first), run(small, second)));
            }
        }
        return t.report();
    }

    private static Outcome run(Gen.Expr e, Side side) {
        return timed(() -> side.xpath(e.text(), Gen.NAMESPACES, Gen.DOCUMENT), side.name(), e.text());
    }

    /** Whether two outcomes are a divergence: both compared, and not the same. */
    static boolean diverge(Outcome a, Outcome b) {
        return !(a instanceof Outcome.Cannot) && !(b instanceof Outcome.Cannot) && !Outcome.agree(a, b);
    }

    private static final class Tally {
        final List<String> ids = new ArrayList<>();
        int same;
        final Map<String, Integer> cannot = new TreeMap<>();
        final List<Divergence> divergences = new ArrayList<>();

        /** Counts a case; true when it is a divergence. */
        boolean count(String id, Outcome a, Outcome b) {
            ids.add(id);
            if (a instanceof Outcome.Cannot(String why)) cannot.merge(why, 1, Integer::sum);
            else if (b instanceof Outcome.Cannot(String why)) cannot.merge(why, 1, Integer::sum);
            else if (Outcome.agree(a, b)) same++;
            else return true;
            return false;
        }

        Report report() { return new Report(List.copyOf(ids), same, Map.copyOf(cannot), List.copyOf(divergences)); }
    }
}
