package dev.rail8.xslt.xsl;

import dev.rail8.xslt.Where;
import dev.rail8.xslt.xpath.XPathParser;

import java.util.Arrays;

/**
 * Where each expression of a stylesheet stands. Every expression is given a range of offsets of its own, so that an
 * offset an error carries names one expression and a place in it; the place is the line and column of the attribute or
 * text the expression was written in, moved by the expression's own lines and columns.
 */
public final class Positions {

    private int[] bases = new int[64];
    private String[] modules = new String[64];
    private int[] lines = new int[64];
    private int[] columns = new int[64];
    private String[] texts = new String[64];
    private int n;
    private int next = 1;

    /** Registers {@code text}, written at {@code line} and {@code column} of {@code module}; the offset it starts at. */
    int add(String module, int line, int column, String text) {
        if (n == bases.length) {
            int m = n * 2;
            bases = Arrays.copyOf(bases, m);
            modules = Arrays.copyOf(modules, m);
            lines = Arrays.copyOf(lines, m);
            columns = Arrays.copyOf(columns, m);
            texts = Arrays.copyOf(texts, m);
        }
        int base = next;
        bases[n] = base;
        modules[n] = module;
        lines[n] = line;
        columns[n] = column;
        texts[n] = text;
        n++;
        next = base + text.length() + 1;
        if (next < 0) next = 1;
        return base;
    }

    /** The module, line and column of {@code offset}; null when it is no stylesheet offset. */
    public Where where(int offset) {
        if (offset <= 0 || n == 0) return null;
        int i = Arrays.binarySearch(bases, 0, n, offset);
        if (i < 0) i = -i - 2;
        if (i < 0) return null;
        int local = offset - bases[i];
        int[] lc = XPathParser.lineAndColumn(texts[i], local);
        int line = lines[i] + lc[0] - 1;
        int column = lc[0] == 1 ? columns[i] + lc[1] - 1 : lc[1];
        return new Where(modules[i], line, column);
    }
}
