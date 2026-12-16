package dev.rail8.xslt.tree;

import java.util.HashMap;
import java.util.Map;

/**
 * The IDs and ID references of one tree, as {@code fn:id} and {@code fn:idref} look them up: each ID with the first
 * element that has it, and each token of an IDREF or IDREFS attribute with the attributes that list it, in document
 * order. An ID is the value of an attribute the DTD declares of type ID, or of {@code xml:id}. Built once per tree, on
 * first use; immutable.
 */
public final class Ids {

    private static final java.util.regex.Pattern WHITESPACE = java.util.regex.Pattern.compile("[ \t\r\n]+");

    private final Map<String, Integer> elements;
    private final Map<String, int[]> references;
    private final long bytes;

    private Ids(Map<String, Integer> elements, Map<String, int[]> references, long bytes) {
        this.elements = elements;
        this.references = references;
        this.bytes = bytes;
    }

    /** The index of {@code t}: one pass over its attributes. */
    static Ids of(Tree t) {
        Map<String, Integer> elements = new HashMap<>();
        Map<String, int[]> references = new HashMap<>();
        long bytes = 64;
        for (int a = 0; a < t.attributes; a++) {
            int flags = t.attrFlags[a];
            if ((flags & (Tree.A_ID | Tree.A_IDREFS)) == 0) continue;
            String value = t.value(Tree.ATTRIBUTE | a);
            if ((flags & Tree.A_ID) != 0) {
                String id = trimmed(value);
                if (elements.putIfAbsent(id, t.attrOwner[a]) == null) bytes += 64 + 2L * id.length();
            }
            if ((flags & Tree.A_IDREFS) != 0) {
                for (String token : WHITESPACE.split(value)) {
                    if (token.isEmpty()) continue;
                    int[] list = references.get(token);
                    if (list == null) {
                        references.put(token, new int[] {1, a});
                        bytes += 80 + 2L * token.length();
                    } else if (list[list[0]] != a) {
                        if (list[0] + 1 == list.length) {
                            list = java.util.Arrays.copyOf(list, list.length * 2);
                            references.put(token, list);
                            bytes += 4L * list.length / 2;
                        }
                        list[++list[0]] = a;
                    }
                }
            }
        }
        return new Ids(elements, references, bytes);
    }

    /** {@code s} without the XML whitespace at its ends. */
    private static String trimmed(String s) {
        int from = 0;
        int to = s.length();
        while (from < to && " \t\r\n".indexOf(s.charAt(from)) >= 0) from++;
        while (to > from && " \t\r\n".indexOf(s.charAt(to - 1)) >= 0) to--;
        return s.substring(from, to);
    }

    /** The element whose ID is {@code id}, or −1. */
    public int element(String id) {
        Integer e = elements.get(id);
        return e == null ? -1 : e;
    }

    /** The attributes, in document order, whose IDREF or IDREFS value lists {@code id}: an empty array when none does. */
    public int[] references(String id) {
        int[] list = references.get(id);
        return list == null ? new int[0] : java.util.Arrays.copyOfRange(list, 1, list[0] + 1);
    }

    /** The bytes the index retains, as charged. */
    public long bytes() { return bytes; }
}
