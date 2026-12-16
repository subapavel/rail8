package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;

import java.util.List;

/** Small helpers over sequences and iterators. */
final class Sequences {

    private Sequences() { }

    /** An iterator over a list's items. */
    static SequenceIterator iterate(List<? extends Item> items) {
        return new SequenceIterator() {
            private int i;

            @Override
            public Item next() { return i < items.size() ? items.get(i++) : null; }
        };
    }

    /** A sequence whose iterator evaluates {@code code} in {@code c} each time it is read. */
    static Sequence deferred(Code code, Ctx c) { return () -> code.iterate(c); }
}
