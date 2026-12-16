package dev.rail8.xslt.xml;

import dev.rail8.xslt.tree.Tree;

/**
 * What turns a scanner's tokens into a tree: {@link #build} for the tree path, whose loop is the scanner's own
 * {@link XmlScanner#drain}, and {@link #subtree}, a loop over {@link XmlScanner#next} for readers that build part of a
 * document. The two loops are separate methods so that each keeps its own profile.
 */
public final class TreeBuilder {

    private TreeBuilder() { }

    /**
     * The tree path, from a scanner that {@link Xml#parse} opened: the document node, then {@link XmlScanner#drain} writes
     * the whole input into its set's writer, then the finished tree.
     */
    static Tree build(XmlScanner s, Shape shape, ParseEnv env) {
        s.writer.document();
        s.drain();
        return Xml.finish(s, shape, env);
    }

    /**
     * Copies the element at the scanner's current START, to its END, into {@code w}: names and prefixes re-coded into the
     * writer's own, every binding in scope declared on the copy's root, the preserve bit as the scanner reports it. The
     * scanner is left at that END.
     */
    public static void subtree(XmlScanner s, TreeWriter w) {
        int base = s.depth() - 1;
        w.startCopy(s, true);
        for (;;) {
            switch (s.next()) {
                case XmlScanner.START -> w.startCopy(s, false);
                case XmlScanner.END -> {
                    w.endElement();
                    if (s.depth() == base) return;
                }
                case XmlScanner.TEXT -> w.text(s.value, s.valueStart, s.valueLength, s.flags, (s.flags & XmlScanner.F_MORE) != 0);
                case XmlScanner.COMMENT -> w.comment(s.value, s.valueStart, s.valueLength, s.flags);
                case XmlScanner.PI -> w.pi(w.nameFrom(s, s.name), s.value, s.valueStart, s.valueLength);
                default -> throw new IllegalStateException("the input ended inside an element");
            }
        }
    }
}
