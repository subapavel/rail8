package dev.rail8.xslt;

import dev.rail8.xslt.xpath.Ast;
import dev.rail8.xslt.xpath.StaticContext;

/** A compiled source. Immutable, so concurrent runs share one. */
public final class Program {

    private final Ast expression;
    private final StaticContext context;

    Program(Ast expression, StaticContext context) {
        this.expression = expression;
        this.context = context;
    }

    /** The syntax tree of the expression. */
    Ast expression() { return expression; }

    /** The static context it was compiled in. */
    StaticContext context() { return context; }
}
