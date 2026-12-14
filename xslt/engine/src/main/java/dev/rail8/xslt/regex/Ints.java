package dev.rail8.xslt.regex;

import java.util.Arrays;

/** A growable list of ints, for building ranges and programs. */
final class Ints {

    int[] a;
    int n;

    Ints(int capacity) { a = new int[Math.max(4, capacity)]; }

    void add(int v) {
        if (n == a.length) a = Arrays.copyOf(a, a.length * 2);
        a[n++] = v;
    }

    void add(int v, int w) {
        add(v);
        add(w);
    }

    int[] toArray() { return Arrays.copyOf(a, n); }
}
