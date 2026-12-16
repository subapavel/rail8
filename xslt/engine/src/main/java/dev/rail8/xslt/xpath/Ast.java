package dev.rail8.xslt.xpath;

import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.NodeTest;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.SequenceType;

import java.util.List;

/**
 * The syntax tree the parser builds from an expression: one record per construct of XPath 3.1's grammar, names
 * resolved to expanded names. Each node keeps {@code at}, the offset in the text where it was written. Abbreviations
 * are expanded: {@code //} to {@code /descendant-or-self::node()/}, {@code @} and {@code ..} to their axes, and
 * parentheses dropped. A chain the grammar lets grow without parentheses (operators of one precedence level, a path, a
 * simple map, arrows, postfix predicates, calls and lookups, signs) is one node that lists its members, so the tree is
 * never deeper than the text's nesting. The compiler lowers it to its own code.
 */
public sealed interface Ast {

    /** The offset in the expression's text where this construct starts. */
    int at();

    /** A numeric or string literal. */
    record Literal(int at, AtomicValue value) implements Ast { }

    /** {@code $name}. */
    record VarRef(int at, QName name) implements Ast { }

    /** {@code .}. */
    record ContextItem(int at) implements Ast { }

    /** {@code /} on its own, or as the start of a path: the root of the context node's tree. */
    record Root(int at) implements Ast { }

    /** An axis step, with its predicates. */
    record Step(int at, Axis axis, NodeTest test, List<Ast> predicates) implements Ast {
        public Step { predicates = List.copyOf(predicates); }
    }

    /** A static function call; an argument that is a {@link Placeholder} makes it a partial application. */
    record Call(int at, QName name, List<Ast> args) implements Ast {
        public Call { args = List.copyOf(args); }
    }

    /**
     * A primary expression followed by its predicates, argument lists and lookups, in the order written:
     * {@code base[p](args)?key}.
     */
    record Postfix(int at, Ast base, List<Suffix> suffixes) implements Ast {
        public Postfix { suffixes = List.copyOf(suffixes); }
    }

    /** What follows a primary expression: a predicate, an argument list (a dynamic call) or a lookup. */
    sealed interface Suffix permits Predicate, Arguments, Lookup {
        int at();
    }

    /** {@code [test]} after a primary expression. */
    record Predicate(int at, Ast test) implements Suffix { }

    /** {@code (args)} after a primary expression: a dynamic call; an argument that is a {@link Placeholder} makes it a partial application. */
    record Arguments(int at, List<Ast> args) implements Suffix {
        public Arguments { args = List.copyOf(args); }
    }

    /**
     * {@code base => f(args) => $g(args) ...}: each application calls its function with the value so far as its first
     * argument, then {@code args}.
     */
    record Arrow(int at, Ast base, List<Applied> calls) implements Ast {
        public Arrow { calls = List.copyOf(calls); }
    }

    /** One application of an arrow: a function by {@code name}, or the function {@code function} evaluates; the other is null. */
    record Applied(int at, QName name, Ast function, List<Ast> args) {
        public Applied { args = List.copyOf(args); }
    }

    /** The argument placeholder {@code ?} of a partial application. */
    record Placeholder(int at) implements Ast { }

    /** {@code name#arity}. */
    record FunctionRef(int at, QName name, int arity) implements Ast { }

    /** {@code function(params) as result { body }}: {@code result} null when not declared. */
    record InlineFunction(int at, List<Param> params, SequenceType result, Ast body) implements Ast {
        public InlineFunction { params = List.copyOf(params); }
    }

    /** A parameter of an inline function: {@code type} null when not declared. */
    record Param(QName name, SequenceType type) { }

    /** {@code map { key : value, ... }}, its entries in the order written. */
    record MapConstructor(int at, List<Ast> keys, List<Ast> values) implements Ast {
        public MapConstructor {
            keys = List.copyOf(keys);
            values = List.copyOf(values);
        }
    }

    /**
     * An array constructor: {@code [a, b]}, each expression a member, or {@code array { expr }} ({@code curly}), each item
     * of the one expression, if any, a member.
     */
    record ArrayConstructor(int at, List<Ast> members, boolean curly) implements Ast {
        public ArrayConstructor { members = List.copyOf(members); }
    }

    /**
     * A lookup: the unary {@code ?key} on the context item, or, as a {@link Suffix}, {@code base?key} on its base.
     * {@code key} is null for {@code *}; an NCName key is its string literal and an integer key its integer literal.
     */
    record Lookup(int at, Ast key) implements Ast, Suffix { }

    /** {@code a, b, ...}; {@code ()} when it has no item. */
    record Comma(int at, List<Ast> items) implements Ast {
        public Comma { items = List.copyOf(items); }
    }

    /** A comparison or {@code to}: the binary operators that do not chain. */
    record Binary(int at, Op op, Ast left, Ast right) implements Ast { }

    /**
     * Operators of one precedence level applied left to right: {@code first op1 m1 op2 m2 ...}. The levels that chain are
     * {@code or}, {@code and}, {@code ||}, {@code + -}, {@code * div idiv mod}, {@code union |}, {@code intersect except},
     * the simple map {@code !} and the path {@code /}. A path from the root starts with a {@link Root}.
     */
    record Chain(int at, Ast first, List<Link> rest) implements Ast {
        public Chain { rest = List.copyOf(rest); }
    }

    /** One operator of a {@link Chain} and the member after it. */
    record Link(int at, Op op, Ast operand) { }

    /** Signs before an operand: {@code minus} when the number of {@code -} signs is odd. */
    record Unary(int at, boolean minus, Ast operand) implements Ast { }

    /** {@code for} and {@code let} clauses, then {@code return}. */
    record Flwor(int at, List<Clause> clauses, Ast result) implements Ast {
        public Flwor { clauses = List.copyOf(clauses); }
    }

    /** A clause of a FLWOR expression, or a binding of a quantified one. */
    sealed interface Clause permits For, Let {
        int at();

        QName var();

        Ast value();
    }

    /** {@code for $var in value}, or a binding of {@code some} and {@code every}. */
    record For(int at, QName var, Ast value) implements Clause { }

    /** {@code let $var := value}. */
    record Let(int at, QName var, Ast value) implements Clause { }

    /** {@code some} or {@code every} ({@code every}) {@code $var in value, ... satisfies test}. */
    record Quantified(int at, boolean every, List<For> bindings, Ast test) implements Ast {
        public Quantified { bindings = List.copyOf(bindings); }
    }

    /** {@code if (condition) then then else otherwise}. */
    record If(int at, Ast condition, Ast then, Ast otherwise) implements Ast { }

    /** {@code operand instance of type}. */
    record InstanceOf(int at, Ast operand, SequenceType type) implements Ast { }

    /** {@code operand treat as type}. */
    record TreatAs(int at, Ast operand, SequenceType type) implements Ast { }

    /** {@code operand castable as type} or, with {@code optional}, {@code type?}. */
    record CastableAs(int at, Ast operand, BuiltInType type, boolean optional) implements Ast { }

    /** {@code operand cast as type} or, with {@code optional}, {@code type?}. */
    record CastAs(int at, Ast operand, BuiltInType type, boolean optional) implements Ast { }
}
