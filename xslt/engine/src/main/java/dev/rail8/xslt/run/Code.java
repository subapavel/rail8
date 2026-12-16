package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;

/**
 * Compiled code: what one IR node became, a tree of objects whose methods evaluate it in a {@link Ctx}. Each node gives
 * its value in the forms its parents ask for: as an iterator that computes items as they are read, as a value, as at most
 * one item, or as its effective boolean value. A subclass implements {@link #iterate} or {@link #eval}; the other forms
 * follow from either. An iterator a node gives is read to its end, or dropped, before the node is evaluated again in the
 * same context, and it reads the focus and the slots it needs when it is made.
 */
public abstract class Code {

    /** The offset of the construct in the source text. */
    public final int at;

    protected Code(int at) { this.at = at; }

    /** The items, computed as they are read. */
    public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }

    /** The value; it may compute its items as they are read, and may be read more than once. */
    public Sequence eval(Ctx c) { return c.hold(iterate(c)); }

    /** The one item, or null for none: XPTY0004 for more than one. */
    public Item one(Ctx c) {
        SequenceIterator it = iterate(c);
        Item a = it.next();
        if (a != null && it.next() != null) throw Errors.type("XPTY0004", "a sequence of more than one item where one is expected", at);
        return a;
    }

    /**
     * The value for a function that reads its argument as it needs it: by default a sequence that evaluates this code
     * each time it is read; code whose value is cheap to hold whatever its length gives that value.
     */
    public Sequence lazy(Ctx c) { return Sequences.deferred(this, c); }

    /** The value read in full and held, as a variable binds it. */
    public Sequence held(Ctx c) { return c.hold(iterate(c)); }

    /** Whether it gives at most one item, always: then {@link #one} may be called in place of {@link #iterate}. */
    public boolean single() { return false; }

    /** The one item of {@code v}, or null for none: XPTY0004 for more than one. */
    static Item oneOf(Sequence v, int at) {
        if (v instanceof Item i) return i;
        SequenceIterator it = v.iterate();
        Item a = it.next();
        if (a != null && it.next() != null) throw Errors.type("XPTY0004", "a sequence of more than one item where one is expected", at);
        return a;
    }

    /** The effective boolean value. */
    public boolean ebv(Ctx c) { return Values.ebv(iterate(c), at); }

    /**
     * The value, for the body of an inline function: a call in the tail position may come back as a call to make in
     * place of this one, which the caller makes without a frame of its own.
     */
    public Sequence tail(Ctx c) { return eval(c); }

    /** Whether {@link #tail} can give a call to make in place of the value; when false it is {@link #eval}. */
    public boolean tails() { return false; }

    /** Whether evaluating it reads the context size, so a focus for it must know its size. */
    public boolean usesLast() { return false; }
}
