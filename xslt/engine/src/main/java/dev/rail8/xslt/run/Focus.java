package dev.rail8.xslt.run;

import dev.rail8.xslt.ir.Callable;
import dev.rail8.xslt.ir.Expr;
import dev.rail8.xslt.xdm.Namespaces;

/**
 * What an expression reads of its focus besides the context item: the context position, the context size. Constructs
 * that evaluate an operand under a focus of their own (a step's predicates, a path's later steps, a simple map's right
 * operands, a filter, an inline function's body) are not looked into for that operand. The walk recurses into nesting
 * only; the members of a chain are walked in a loop.
 */
final class Focus {

    private Focus() { }

    static final int POSITION = 1, SIZE = 2;

    /** {@link #POSITION} and {@link #SIZE} as {@code e} reads them of its focus. */
    static int uses(Expr e) {
        return switch (e) {
            case Expr.Const _, Expr.Local _, Expr.Global _, Expr.ContextItem _, Expr.Root _, Expr.Step _, Expr.Inline _,
                 Expr.ConstructorRef _ -> 0;
            case Expr.Call c -> function(c.function()) | all(c.args());
            case Expr.FunctionRef r -> function(r.function());
            case Expr.Path p -> uses(p.first());
            case Expr.SimpleMap m -> uses(m.first());
            case Expr.Postfix p -> {
                int u = uses(p.base());
                for (Expr.Suffix s : p.suffixes()) {
                    switch (s) {
                        case Expr.Filter _ -> { }
                        case Expr.DynamicCall d -> u |= all(d.args());
                        case Expr.Lookup l -> u |= l.key() == null ? 0 : uses(l.key());
                    }
                }
                yield u;
            }
            case Expr.Lookup l -> l.key() == null ? 0 : uses(l.key());
            case Expr.Seq s -> all(s.items());
            case Expr.Arith a -> uses(a.first()) | links(a.rest());
            case Expr.Logic l -> all(l.items());
            case Expr.Concat c -> all(c.items());
            case Expr.SetOp s -> uses(s.first()) | links(s.rest());
            case Expr.Compare c -> uses(c.left()) | uses(c.right());
            case Expr.Range r -> uses(r.from()) | uses(r.to());
            case Expr.Negate n -> uses(n.operand());
            case Expr.Flwor f -> clauses(f.clauses()) | uses(f.result());
            case Expr.Quantified q -> clauses(q.clauses()) | uses(q.test());
            case Expr.If i -> uses(i.condition()) | uses(i.then()) | uses(i.otherwise());
            case Expr.InstanceOf i -> uses(i.operand());
            case Expr.Treat t -> uses(t.operand());
            case Expr.Castable c -> uses(c.operand());
            case Expr.Cast c -> uses(c.operand());
            case Expr.Arrow a -> {
                int u = uses(a.base());
                for (Expr.Applied ap : a.calls()) u |= (ap.function() == null ? uses(ap.dynamic()) : function(ap.function())) | all(ap.args());
                yield u;
            }
            case Expr.MapConstructor m -> all(m.keys()) | all(m.values());
            case Expr.ArrayConstructor a -> all(a.members());
        };
    }

    private static int function(Callable f) {
        if (!f.focusDependent() || !Namespaces.FN.equals(f.name().uri())) return 0;
        return switch (f.name().local()) {
            case "position" -> POSITION;
            case "last" -> SIZE;
            // the function it finds may be position or last, bound to the focus of the lookup
            case "function-lookup" -> POSITION | SIZE;
            default -> 0;
        };
    }

    private static int all(java.util.List<Expr> list) {
        int u = 0;
        for (Expr e : list) if (e != null) u |= uses(e);
        return u;
    }

    private static int links(java.util.List<Expr.Link> list) {
        int u = 0;
        for (Expr.Link l : list) u |= uses(l.operand());
        return u;
    }

    private static int clauses(java.util.List<Expr.Clause> list) {
        int u = 0;
        for (Expr.Clause c : list) u |= uses(c.value());
        return u;
    }
}
