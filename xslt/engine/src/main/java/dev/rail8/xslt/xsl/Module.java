package dev.rail8.xslt.xsl;

/** One module of a stylesheet: its spelling, the element at its root, and its place in the import tree. */
final class Module {

    final String spelling;
    XElem root;

    Module(String spelling) {
        this.spelling = spelling;
    }
}
