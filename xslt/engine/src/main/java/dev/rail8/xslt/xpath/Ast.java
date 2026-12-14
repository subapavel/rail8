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
 * are expanded: {@code //} to {@code /descendant-or-self::node()/}, {@code @} and {@code ..} to their axes, the arrow
 * operator to the call it stands for, and parentheses dropped. The compiler lowers it to its own code.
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

    /** A predicate applied to a primary expression: {@code base[predicate]}. */
    record Filter(int at, Ast base, Ast predicate) implements Ast { }

    /** A static function call; an argument that is a {@link Placeholder} makes it a partial application. */
    record Call(int at, QName name, List<Ast> args) implements Ast {
        public Call { args = List.copyOf(args); }
    }

    /** A dynamic function call: {@code function(args)}. */
    record DynamicCall(int at, Ast function, List<Ast> args) implements Ast {
        public DynamicCall { args = List.copyOf(args); }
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
     * A lookup: {@code base?key}, or the unary {@code ?key} when {@code base} is null. {@code key} is null for {@code *};
     * an NCName key is its string literal and an integer key its integer literal.
     */
    record Lookup(int at, Ast base, Ast key) implements Ast { }

    /** {@code a, b, ...}; {@code ()} when it has no item. */
    record Comma(int at, List<Ast> items) implements Ast {
        public Comma { items = List.copyOf(items); }
    }

    /** A binary operator, the path operator {@code /} and the simple map operator {@code !} among them. */
    record Binary(int at, Op op, Ast left, Ast right) implements Ast { }

    /** Unary {@code -} ({@code minus}) or {@code +}. */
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
