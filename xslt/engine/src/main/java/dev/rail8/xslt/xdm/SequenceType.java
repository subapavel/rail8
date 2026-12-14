package dev.rail8.xslt.xdm;

/**
 * A sequence type: an item type and an occurrence, or {@code empty-sequence()}, whose item type is null and whose
 * occurrence is {@link Occurrence#ZERO}.
 */
public record SequenceType(ItemType item, Occurrence occurrence) {

    /** {@code item()*}. */
    public static final SequenceType ANY = new SequenceType(ItemType.AnyItem.INSTANCE, Occurrence.ZERO_OR_MORE);

    /** {@code empty-sequence()}. */
    public static final SequenceType EMPTY = new SequenceType(null, Occurrence.ZERO);

    public SequenceType {
        if (item == null != (occurrence == Occurrence.ZERO)) throw new IllegalArgumentException("empty-sequence() has no item type");
    }

    /** Whether {@code value} matches: its number of items is allowed and each item matches the item type. */
    public boolean matches(Sequence value) {
        SequenceIterator it = value.iterate();
        long n = 0;
        for (Item i; (i = it.next()) != null; ) {
            if (++n > 1 && !occurrence.allowsMany() || item == null || !item.matches(i)) return false;
        }
        return occurrence.allows(n);
    }

    /** Whether every value this type matches, {@code other} matches too (XPath 3.1 §3.7.2, subtype). */
    public boolean subtypeOf(SequenceType other) {
        if (item == null) return other.occurrence.allowsZero();
        return occurrence.within(other.occurrence) && other.item != null && item.subtypeOf(other.item);
    }

    @Override
    public String toString() { return item == null ? "empty-sequence()" : item + occurrence.indicator(); }
}
