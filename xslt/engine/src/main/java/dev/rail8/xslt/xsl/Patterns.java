package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xpath.Ast;
import dev.rail8.xslt.xpath.Axis;
import dev.rail8.xslt.xpath.Op;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToIntBiFunction;

/**
 * Turns the syntax tree of a pattern, parsed as an expression, into a {@link Pattern}. What is an expression but no
 * pattern is XTSE0340; the predicates and the expressions a path starts from are compiled by {@code code}.
 */
final class Patterns {

    private final Function<Ast, Code> code;
    private final ToIntBiFunction<String, String> intern;
    /** The pattern's text, which tells an abbreviated step from one with its axis written out. */
    private final String text;

    Patterns(Function<Ast, Code> code, ToIntBiFunction<String, String> intern, String text) {
        this.code = code;
        this.intern = intern;
        this.text = text;
    }

    /** The pattern of {@code ast}. */
    Pattern pattern(Ast ast) {
        return switch (ast) {
            case Ast.ContextItem c -> new Pattern.Predicates(new Code[0]);
            case Ast.Postfix p when p.base() instanceof Ast.ContextItem -> new Pattern.Predicates(predicates(p));
            default -> inner(ast);
        };
    }

    /** The pattern of {@code ast}, which is not a predicate pattern: those stand only on their own. */
    private Pattern inner(Ast ast) {
        return switch (ast) {
            case Ast.Chain c when c.rest().getFirst().op() == Op.UNION -> {
                List<Pattern> alternatives = new ArrayList<>();
                alternatives.add(inner(c.first()));
                for (Ast.Link l : c.rest()) alternatives.add(inner(l.operand()));
                yield new Pattern.Union(alternatives.toArray(new Pattern[0]));
            }
            case Ast.Chain c when c.rest().getFirst().op() == Op.INTERSECT || c.rest().getFirst().op() == Op.EXCEPT -> {
                Pattern p = inner(c.first());
                for (Ast.Link l : c.rest()) p = new Pattern.Both(p, inner(l.operand()), l.op() == Op.EXCEPT);
                yield p;
            }
            case Ast.Chain c when c.rest().getFirst().op() == Op.SLASH -> path(c);
            case Ast.Root r -> new Pattern.Root();
            case Ast.Step s -> path(new Ast.Chain(s.at(), s, List.of()));
            case Ast.Postfix p when onlyPredicates(p) && !(p.base() instanceof Ast.ContextItem) && !rooted(p.base()) -> {
                Pattern inner = inner(p.base());
                for (Ast.Suffix x : p.suffixes()) {
                    Ast test = ((Ast.Predicate) x).test();
                    if (Focus.position(test) || Focus.last(test) || !Focus.boolean_(test)) yield general(p);
                }
                yield new Both(inner, new Pattern.Predicates(predicates(p)));
            }
            case Ast.Comma c when c.items().size() == 1 -> inner(c.items().getFirst());
            case Ast.VarRef v -> new Of(code.apply(v), false);
            case Ast.Call c when rootCall(c) -> new Of(code.apply(c), false);
            case Ast.Postfix p when rooted(p.base()) && onlyPredicates(p) -> new Of(code.apply(p), false);
            default -> throw bad(ast);
        };
    }

    private static boolean onlyPredicates(Ast.Postfix p) {
        for (Ast.Suffix s : p.suffixes()) if (!(s instanceof Ast.Predicate)) return false;
        return true;
    }

    private Code[] predicates(Ast.Postfix p) {
        if (!onlyPredicates(p)) throw bad(p);
        Code[] out = new Code[p.suffixes().size()];
        for (int i = 0; i < out.length; i++) out[i] = code.apply(((Ast.Predicate) p.suffixes().get(i)).test());
        return out;
    }

    /** Whether {@code a} may start a rooted path: a variable reference or one of the functions a pattern may call. */
    private static boolean rooted(Ast a) {
        return a instanceof Ast.VarRef || a instanceof Ast.Call c && rootCall(c);
    }

    private static boolean rootCall(Ast.Call c) {
        if (!Names.FN.equals(c.name().uri())) return false;
        int n = c.args().size();
        boolean ok = switch (c.name().local()) {
            case "id", "element-with-id" -> n == 1 || n == 2;
            case "key" -> n == 2 || n == 3;
            case "doc" -> n == 1;
            case "root" -> n == 0 || n == 1;
            default -> false;
        };
        if (!ok) return false;
        for (Ast a : c.args()) if (!(a instanceof Ast.Literal || a instanceof Ast.VarRef)) return false;
        return true;
    }

    private static boolean descendantsStep(Ast a) {
        return a instanceof Ast.Step s && s.axis() == Axis.DESCENDANT_OR_SELF && s.test() == ItemType.AnyNode.INSTANCE
                && s.predicates().isEmpty();
    }

    private Pattern path(Ast.Chain c) {
        List<Ast> operands = new ArrayList<>();
        operands.add(c.first());
        for (Ast.Link l : c.rest()) {
            if (l.op() != Op.SLASH) throw bad(c);
            operands.add(l.operand());
        }
        int start = Pattern.Path.RELATIVE;
        Code root = null;
        boolean rootDescendant = false;
        int i = 0;
        Ast first = operands.getFirst();
        if (first instanceof Ast.Root) {
            start = Pattern.Path.ROOT;
            i = 1;
        } else if (rooted(first) || first instanceof Ast.Postfix p && rooted(p.base()) && onlyPredicates(p)) {
            start = Pattern.Path.EXPRESSION;
            root = code.apply(first);
            i = 1;
        }
        List<Pattern.Step> steps = new ArrayList<>();
        List<Boolean> descendant = new ArrayList<>();
        boolean pending = false;
        for (; i < operands.size(); i++) {
            Ast a = operands.get(i);
            if (descendantsStep(a) && i < operands.size() - 1) {
                pending = true;
                continue;
            }
            if (!(a instanceof Ast.Step s)) {
                if (!parenthesized(a)) throw bad(a);
                return general(c);
            }
            if (steps.isEmpty()) {
                if (pending) {
                    if (start == Pattern.Path.RELATIVE) throw bad(a);
                    rootDescendant = true;
                }
                descendant.add(false);
            } else {
                descendant.add(pending);
            }
            pending = false;
            // a leading document-node() test on the child axis matches the document node itself
            if (steps.isEmpty() && start == Pattern.Path.RELATIVE && s.axis() == Axis.CHILD && s.test() instanceof ItemType.DocumentTest
                    && !text.startsWith("child", s.at())) {
                s = new Ast.Step(s.at(), Axis.SELF, s.test(), s.predicates());
            }
            steps.add(step(s));
        }
        if (steps.isEmpty()) {
            if (start == Pattern.Path.ROOT) return new Pattern.Root();
            return new Of(root, false);
        }
        boolean[] d = new boolean[descendant.size()];
        for (int k = 0; k < d.length; k++) d[k] = descendant.get(k);
        return new Pattern.Path(steps.toArray(new Pattern.Step[0]), d, start, root, rootDescendant);
    }

    /** Whether {@code a} is a parenthesized pattern, with predicates or none; a pattern inside that is not is XTSE0340. */
    private boolean parenthesized(Ast a) {
        if (a instanceof Ast.Postfix p && onlyPredicates(p) && !rooted(p.base())) {
            inner(p.base());
            return true;
        }
        if (a instanceof Ast.Chain c && c.rest().getFirst().op() != Op.SLASH) {
            inner(c);
            return true;
        }
        return false;
    }

    /**
     * A pattern no faster form covers: a node matches it when it is one of the nodes of the expression
     * {@code root(.)//(pattern)}, evaluated once per tree and run.
     */
    private Pattern general(Ast pattern) {
        int at = at(pattern);
        Ast root = new Ast.Call(at, QName.of(Names.FN, "root"), List.of(new Ast.ContextItem(at)));
        Ast all = new Ast.Step(at, Axis.DESCENDANT_OR_SELF, ItemType.AnyNode.INSTANCE, List.of());
        Ast expr = new Ast.Chain(at, root, List.of(new Ast.Link(at, Op.SLASH, all),
                new Ast.Link(at, Op.SLASH, new Ast.Comma(at, List.of(pattern)))));
        Ast top = new Ast.Chain(at, root, List.of(new Ast.Link(at, Op.SLASH, new Ast.Comma(at, List.of(self(pattern))))));
        return new General(code.apply(expr), code.apply(top));
    }

    /**
     * {@code a} with each leading child step on the self axis: what it selects from a parentless root, which a relative
     * pattern matches as though the root had a parent.
     */
    private static Ast self(Ast a) {
        return switch (a) {
            case Ast.Step s when s.axis() == Axis.CHILD -> new Ast.Step(s.at(), Axis.SELF, s.test(), s.predicates());
            case Ast.Chain c when c.rest().getFirst().op() == Op.SLASH -> new Ast.Chain(c.at(), self(c.first()), c.rest());
            case Ast.Chain c -> {
                List<Ast.Link> rest = new ArrayList<>();
                for (Ast.Link l : c.rest()) rest.add(new Ast.Link(l.at(), l.op(), self(l.operand())));
                yield new Ast.Chain(c.at(), self(c.first()), rest);
            }
            case Ast.Postfix p -> new Ast.Postfix(p.at(), self(p.base()), p.suffixes());
            default -> a;
        };
    }

    private Pattern.Step step(Ast.Step s) {
        Axis axis = s.axis();
        switch (axis) {
            case CHILD, ATTRIBUTE, SELF, DESCENDANT, DESCENDANT_OR_SELF, NAMESPACE -> { }
            default -> throw new StaticError("XTSE0340", "a pattern may not use the " + axis.name().toLowerCase().replace('_', '-')
                    + " axis", s.at());
        }
        Code[] predicates = new Code[s.predicates().size()];
        boolean positional = false;
        boolean sized = false;
        for (int k = 0; k < predicates.length; k++) {
            Ast p = s.predicates().get(k);
            predicates[k] = code.apply(p);
            positional |= Focus.position(p) || !Focus.boolean_(p);
            sized |= Focus.last(p);
        }
        return new Pattern.Step(axis, Pattern.test(s.test(), axis, intern), predicates, positional || sized, sized);
    }

    private static StaticError bad(Ast a) {
        return new StaticError("XTSE0340", "this is not a pattern", at(a));
    }

    /** Where {@code a} starts in its text, or 0 when it does not say. */
    static int at(Ast a) {
        return switch (a) {
            case Ast.ContextItem c -> c.at();
            case Ast.Chain c -> c.at();
            case Ast.Postfix p -> p.at();
            case Ast.Step s -> s.at();
            case Ast.Call c -> c.at();
            default -> 0;
        };
    }

    /** {@code a intersect b} over a parenthesized pattern and its predicates. */
    private static final class Both extends Pattern {
        final Pattern left;
        final Pattern right;

        Both(Pattern left, Pattern right) {
            this.left = left;
            this.right = right;
        }

        @Override boolean matches(Ctx c, Item item) { return left.matches(c, item) && right.matches(c, item); }

        @Override int kind() { return left.kind(); }

        @Override boolean nodesOnly() { return left.nodesOnly(); }
    }

    /** A rooted path of no steps: the nodes an expression gives, evaluated with the node tried as the context item. */
    static final class Of extends Pattern {
        final Code root;
        final boolean descendants;

        Of(Code root, boolean descendants) {
            this.root = root;
            this.descendants = descendants;
        }

        @Override
        boolean matches(Ctx c, Item item) {
            if (!(item instanceof NodeItem n)) return false;
            c.item = n;
            c.current = n;
            c.pos = 1;
            c.size = 1;
            Sequence nodes = c.hold(root.iterate(c));
            for (SequenceIterator it = nodes.iterate(); ; ) {
                Item i = it.next();
                if (i == null) return false;
                if (i.equals(n)) return true;
            }
        }

        @Override boolean nodesOnly() { return true; }
    }

    /** A pattern matched by membership in what an expression gives over the node's tree; see {@link #general}. */
    static final class General extends Pattern {
        final Code nodes;
        final Code parentless;

        General(Code nodes, Code parentless) {
            this.nodes = nodes;
            this.parentless = parentless;
        }

        @Override
        boolean matches(Ctx c, Item item) {
            if (!(item instanceof NodeItem n)) return false;
            Map<Object, Set<Item>> memo = c.xsl instanceof XCtx x ? x.run.matched : null;
            Object key = memo == null ? null : List.of(this, n.tree());
            Set<Item> set = memo == null ? null : memo.get(key);
            if (set == null) {
                c.item = n;
                c.current = n;
                c.pos = 1;
                c.size = 1;
                set = new HashSet<>();
                add(set, nodes.iterate(c));
                if (n.root().kind() != NodeItem.DOCUMENT) add(set, parentless.iterate(c));
                if (memo != null) memo.put(key, set);
            }
            return set.contains(n);
        }

        private static void add(Set<Item> set, SequenceIterator it) {
            for (Item i; (i = it.next()) != null; ) set.add(i);
        }

        @Override boolean nodesOnly() { return true; }
    }

    /** What a predicate reads of its focus, judged from its syntax; nested focuses are not counted. */
    static final class Focus {
        private Focus() { }

        static boolean position(Ast a) { return calls(a, "position"); }

        static boolean last(Ast a) { return calls(a, "last"); }

        /** Whether {@code a} gives a boolean, a node or nothing, never a number: so its value is not a position. */
        static boolean boolean_(Ast a) {
            return switch (a) {
                case Ast.Binary b -> true;
                case Ast.Chain c -> switch (c.rest().getFirst().op()) {
                    case OR, AND, SLASH, UNION, INTERSECT, EXCEPT -> true;
                    default -> false;
                };
                case Ast.Step s -> true;
                case Ast.Root r -> true;
                case Ast.Literal l -> l.value() instanceof dev.rail8.xslt.xdm.StringValue
                        || l.value() instanceof dev.rail8.xslt.xdm.BooleanValue;
                case Ast.InstanceOf i -> true;
                case Ast.CastableAs c -> true;
                case Ast.Quantified q -> true;
                case Ast.Call c -> Names.FN.equals(c.name().uri()) && switch (c.name().local()) {
                    case "not", "true", "false", "boolean", "exists", "empty", "starts-with", "ends-with", "contains",
                         "matches", "deep-equal", "lang", "has-children", "string", "name", "local-name", "normalize-space",
                         "string-join", "concat", "upper-case", "lower-case", "substring", "translate", "current" -> true;
                    default -> false;
                };
                case Ast.Postfix p -> p.base() instanceof Ast.Step || p.base() instanceof Ast.ContextItem;
                default -> false;
            };
        }

        private static boolean calls(Ast a, String local) {
            return switch (a) {
                case Ast.Call c -> (Names.FN.equals(c.name().uri()) && c.name().local().equals(local) && c.args().isEmpty())
                        || any(c.args(), local);
                case Ast.Chain c -> {
                    if (calls(c.first(), local)) yield true;
                    Op op = c.rest().getFirst().op();
                    if (op == Op.SLASH || op == Op.MAP) yield false;
                    for (Ast.Link l : c.rest()) if (calls(l.operand(), local)) yield true;
                    yield false;
                }
                case Ast.Binary b -> calls(b.left(), local) || calls(b.right(), local);
                case Ast.Unary u -> calls(u.operand(), local);
                case Ast.If i -> calls(i.condition(), local) || calls(i.then(), local) || calls(i.otherwise(), local);
                case Ast.Comma c -> any(c.items(), local);
                case Ast.Postfix p -> {
                    if (calls(p.base(), local)) yield true;
                    for (Ast.Suffix s : p.suffixes()) {
                        if (s instanceof Ast.Arguments args && any(args.args(), local)) yield true;
                    }
                    yield false;
                }
                case Ast.Flwor f -> {
                    for (Ast.Clause cl : f.clauses()) {
                        Ast v = cl instanceof Ast.For fo ? fo.value() : ((Ast.Let) cl).value();
                        if (calls(v, local)) yield true;
                    }
                    yield calls(f.result(), local);
                }
                case Ast.Quantified q -> {
                    for (Ast.For fo : q.bindings()) if (calls(fo.value(), local)) yield true;
                    yield calls(q.test(), local);
                }
                case Ast.InstanceOf i -> calls(i.operand(), local);
                case Ast.TreatAs t -> calls(t.operand(), local);
                case Ast.CastAs t -> calls(t.operand(), local);
                case Ast.CastableAs t -> calls(t.operand(), local);
                case Ast.Arrow ar -> {
                    if (calls(ar.base(), local)) yield true;
                    for (Ast.Applied ap : ar.calls()) if (any(ap.args(), local)) yield true;
                    yield false;
                }
                case Ast.MapConstructor m -> any(m.keys(), local) || any(m.values(), local);
                case Ast.ArrayConstructor m -> any(m.members(), local);
                default -> false;
            };
        }

        private static boolean any(List<Ast> asts, String local) {
            for (Ast a : asts) if (a != null && calls(a, local)) return true;
            return false;
        }
    }

    /** The name an element or attribute pattern of one name test matches, or null. */
    static QName name(Pattern p) {
        if (p instanceof Pattern.Path path && path.nameCode() >= 0) {
            Pattern.Test t = path.steps[path.steps.length - 1].test;
            return QName.of(t.uri, t.local);
        }
        return null;
    }
}
