package dev.rail8.xslt.xdm;

/**
 * An XDM item: an atomic value or a function item, maps and arrays among them. An item is also the sequence that holds
 * it alone. Nodes join this hierarchy with the tree.
 */
public sealed interface Item extends Sequence permits AtomicValue, FunctionItem {

    @Override
    default SequenceIterator iterate() {
        return new SequenceIterator() {
            private boolean done;

            @Override
            public Item next() {
                if (done) return null;
                done = true;
                return Item.this;
            }
        };
    }

    @Override
    default long count() { return 1; }

    @Override
    default Item first() { return this; }

    @Override
    default Item itemAt(long index) { return index == 0 ? this : null; }

    @Override
    default boolean isEmpty() { return false; }
}
