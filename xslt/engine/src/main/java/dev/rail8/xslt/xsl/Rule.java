package dev.rail8.xslt.xsl;

import dev.rail8.xslt.xdm.QName;

/**
 * A template rule of a mode: one alternative of a template's pattern, with its priority. A template whose pattern is a
 * union and has no priority of its own is one rule per alternative, each with the alternative's default priority.
 */
final class Rule {

    final Template template;
    final Pattern pattern;
    final double priority;
    final int precedence;
    /** The order the rule was declared in: of two otherwise equal rules, the later wins. */
    final int order;
    /** The frame its pattern's predicates need. */
    final int frameSize;
    /** The element or attribute name every item it matches has, or null. */
    private final QName name;
    /** Its place among its mode's rules, 0 for the rule that wins over every other. */
    int rank;

    Rule(Template template, Pattern pattern, double priority, int precedence, int order, int frameSize, QName name) {
        this.template = template;
        this.pattern = pattern;
        this.priority = priority;
        this.precedence = precedence;
        this.order = order;
        this.frameSize = frameSize;
        this.name = name;
    }

    QName name() { return name; }

    @Override public String toString() { return template + " priority " + priority; }
}
