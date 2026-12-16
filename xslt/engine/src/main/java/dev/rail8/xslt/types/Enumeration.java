package dev.rail8.xslt.types;

/**
 * The values of an enumeration facet, each an atomic value or a list of them. A value is found among them by the
 * equality of XML Schema: a scan when there are a few, an open-addressed table of their hashes when there are more.
 */
final class Enumeration {

    /** The most values that are scanned rather than hashed. */
    private static final int SCAN = 8;

    private final Object[] values;
    /** Index + 1 of a value per slot, 0 for an empty slot; null when the values are scanned. */
    private final int[] table;

    Enumeration(Object[] values) {
        this.values = values;
        if (values.length <= SCAN) {
            table = null;
            return;
        }
        int size = Integer.highestOneBit(values.length * 4 - 1) << 1;
        table = new int[size];
        for (int i = 0; i < values.length; i++) {
            int slot = Values.hash(values[i]) & size - 1;
            while (table[slot] != 0) slot = slot + 1 & size - 1;
            table[slot] = i + 1;
        }
    }

    /** Whether {@code value} is equal or identical to one of the values. */
    boolean contains(Object value) {
        if (table == null) {
            for (Object v : values) if (Values.equal(v, value)) return true;
            return false;
        }
        int mask = table.length - 1;
        for (int slot = Values.hash(value) & mask; table[slot] != 0; slot = slot + 1 & mask) {
            if (Values.equal(values[table[slot] - 1], value)) return true;
        }
        return false;
    }
}
