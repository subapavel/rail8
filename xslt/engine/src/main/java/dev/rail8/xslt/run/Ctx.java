package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.IntegerRange;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;

import java.util.Arrays;

/**
 * Where code runs: the run's accounts and environment, the frame of slots that holds the variables of the function
 * being evaluated, and the focus. The focus is mutable: a construct that changes it works on a copy of its own
 * ({@link #focus()}), so that code around it sees its own focus unchanged. A frame's slots hold values that are read
 * many times, so a slot is only ever bound to a value held in memory.
 */
public final class Ctx {

    /** The size of a focus whose size has not been computed. */
    public static final long UNKNOWN = -1;

    public final Run run;
    public final Env env;
    public final Sequence[] slots;

    /** The context item, or null when the focus is absent. */
    public Item item;
    /** The context position, from 1. */
    public long pos;
    /** The context size. */
    public long size;
    /** XSLT's current item: the context item outside the XPath expression being evaluated; null when absent. */
    public Item current;
    /**
     * The dynamic context XSLT adds, which a stylesheet's code reads and the XPath evaluator carries along: the current
     * template rule, mode and tunnel parameters. Null for an XPath source.
     */
    public Object xsl;

    /** The part of a dynamic context XSLT adds ({@link #xsl}), which a dynamic function call changes. */
    public interface Xsl {
        /** What this part is within a dynamic function call. */
        Object inDynamicCall();
    }

    public Ctx(Run run, Env env, Sequence[] slots) {
        this.run = run;
        this.env = env;
        this.slots = slots;
    }

    /** A copy of this context, sharing its frame, whose focus can be changed without changing this one's. */
    public Ctx focus() {
        Ctx c = new Ctx(run, env, slots);
        c.item = item;
        c.pos = pos;
        c.size = size;
        c.current = current;
        c.xsl = xsl;
        return c;
    }

    /** A context with a new frame of {@code n} slots and no focus. */
    public Ctx frame(int n) {
        run.chargeBuilt(16 + 8L * n);
        Ctx c = new Ctx(run, env, n == 0 ? NO_SLOTS : new Sequence[n]);
        c.xsl = xsl;
        return c;
    }

    private static final Sequence[] NO_SLOTS = new Sequence[0];

    /** Every item {@code it} gives, read now and held: each item is one unit of fuel and 16 bytes built. */
    public Sequence hold(SequenceIterator it) {
        Item first = it.next();
        if (first == null) return Items.EMPTY;
        run.tick();
        Item second = it.next();
        if (second == null) return first;
        run.chargeBuilt(16L * 8);
        Item[] buffer = new Item[8];
        buffer[0] = first;
        buffer[1] = second;
        int n = 2;
        for (Item item; (item = it.next()) != null; ) {
            if (n == buffer.length) {
                int grown = n + (n >> 1);
                run.chargeBuilt(16L * (grown - n));
                buffer = Arrays.copyOf(buffer, grown);
            }
            buffer[n++] = item;
        }
        run.charge(n);
        return Items.owned(buffer, n, run);
    }

    /**
     * {@code a} followed by {@code b}, both held: each item written into the result is one unit of fuel, and only the
     * slots added are built, so a sequence built one item at a time, at either end, costs each item once.
     */
    public Sequence append(Sequence a, Sequence b) {
        return Items.append(a, b, run, run::chargeBuilt, run::charge);
    }

    /** {@code s} held in memory: as it is when it is already, a range included, else read through once. */
    public Sequence hold(Sequence s) {
        return s instanceof Item || s instanceof Items || s instanceof IntegerRange ? s : hold(s.iterate());
    }
}
