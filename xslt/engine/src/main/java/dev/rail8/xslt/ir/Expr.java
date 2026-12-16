package dev.rail8.xslt.ir;

import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.NodeTest;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceType;
import dev.rail8.xslt.xpath.Axis;
import dev.rail8.xslt.xpath.Op;

import java.util.List;

/**
 * The engine's IR: what an expression computes, with every variable resolved to a slot of its frame or of the
 * program's globals, every static call to its function, and every chain of the syntax one node with many members, so
 * that each pass walks a chain in a loop. Each node keeps {@code at}, the offset of its construct in the source text,
 * from which an error's place is found.
 */
public sealed interface Expr {

    /** The offset in the source text of the construct this node computes. */
    int at();

    /** A value known at build. */
    record Const(int at, Sequence value) implements Expr { }

    /** A variable of the current frame. */
    record Local(int at, int slot, QName name) implements Expr { }

    /** An external variable of the program: its value is bound when a run starts. */
    record Global(int at, int index, QName name) implements Expr { }

    /** {@code .}. */
    record ContextItem(int at) implements Expr { }

    /** The root of the context node's tree, which must be a document node. */
    record Root(int at) implements Expr { }

    /** An axis step from the context node, filtered by its node test and then by each predicate in turn. */
    record Step(int at, Axis axis, NodeTest test, List<Expr> predicates) implements Expr {
        public Step { predicates = List.copyOf(predicates); }
    }

    /**
     * A path: {@code first}, then each step evaluated with each item of what came before as its context item. A result
     * of nodes is in document order without duplicates; {@code sorted} is false when the optimiser proved that it already
     * is, so no sort is needed.
     */
    record Path(int at, Expr first, List<Expr> steps, boolean sorted) implements Expr {
        public Path { steps = List.copyOf(steps); }
    }

    /** {@code first ! s1 ! s2 ...}. */
    record SimpleMap(int at, Expr first, List<Expr> rest) implements Expr {
        public SimpleMap { rest = List.copyOf(rest); }
    }

    /** A primary expression and its predicates, dynamic calls and lookups, applied in order. */
    record Postfix(int at, Expr base, List<Suffix> suffixes) implements Expr {
        public Postfix { suffixes = List.copyOf(suffixes); }
    }

    /** What a {@link Postfix} applies. */
    sealed interface Suffix permits Filter, DynamicCall, Lookup {
        int at();
    }

    /** {@code [test]}: the items for which the predicate holds, a number selecting by position. */
    record Filter(int at, Expr test) implements Suffix { }

    /** {@code (args)}: a dynamic call; a null argument is a placeholder, which makes it a partial application. */
    record DynamicCall(int at, List<Expr> args) implements Suffix {
        public DynamicCall { args = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(args)); }
    }

    /** {@code ?key} on the base, or on the context item as a primary; {@code key} null for {@code *}. */
    record Lookup(int at, Expr key) implements Suffix, Expr { }

    /** {@code a, b, ...}. */
    record Seq(int at, List<Expr> items) implements Expr {
        public Seq { items = List.copyOf(items); }
    }

    /** Arithmetic left to right: {@code first op1 e1 op2 e2 ...}, each {@code op} one of {@code + - * div idiv mod}. */
    record Arith(int at, Expr first, List<Link> rest) implements Expr {
        public Arith { rest = List.copyOf(rest); }
    }

    /** One operator of a chain and the operand after it. */
    record Link(int at, Op op, Expr operand) { }

    /** {@code a or b or ...}, or with {@code and}. */
    record Logic(int at, boolean and, List<Expr> items) implements Expr {
        public Logic { items = List.copyOf(items); }
    }

    /** {@code a || b || ...}. */
    record Concat(int at, List<Expr> items) implements Expr {
        public Concat { items = List.copyOf(items); }
    }

    /** {@code union}, {@code intersect} and {@code except} left to right. */
    record SetOp(int at, Expr first, List<Link> rest) implements Expr {
        public SetOp { rest = List.copyOf(rest); }
    }

    /** A general, value or node comparison. */
    record Compare(int at, Op op, Expr left, Expr right) implements Expr { }

    /** {@code from to to}. */
    record Range(int at, Expr from, Expr to) implements Expr { }

    /** A sign: {@code -operand} when {@code minus}, else {@code +operand}. */
    record Negate(int at, boolean minus, Expr operand) implements Expr { }

    /** {@code for}/{@code let} clauses, then {@code result} for each tuple. */
    record Flwor(int at, List<Clause> clauses, Expr result) implements Expr {
        public Flwor { clauses = List.copyOf(clauses); }
    }

    /** A {@code for} ({@code let} false) or {@code let} binding of {@code slot}. */
    record Clause(int at, boolean let, int slot, Expr value) { }

    /** {@code some}/{@code every} bindings {@code satisfies test}; each clause is a {@code for}. */
    record Quantified(int at, boolean every, List<Clause> clauses, Expr test) implements Expr {
        public Quantified { clauses = List.copyOf(clauses); }
    }

    record If(int at, Expr condition, Expr then, Expr otherwise) implements Expr { }

    record InstanceOf(int at, Expr operand, SequenceType type) implements Expr { }

    /** {@code treat as}: the operand, or XPDY0050 when it does not match. */
    record Treat(int at, Expr operand, SequenceType type) implements Expr { }

    record Castable(int at, Expr operand, BuiltInType type, boolean optional) implements Expr { }

    record Cast(int at, Expr operand, BuiltInType type, boolean optional) implements Expr { }

    /**
     * A static call of {@code function} with {@code args}; a null argument is a placeholder, which makes the call a partial
     * application.
     */
    record Call(int at, Callable function, List<Expr> args) implements Expr {
        public Call { args = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(args)); }
    }

    /** {@code name#arity}: the function item of {@code function}. */
    record FunctionRef(int at, Callable function) implements Expr { }

    /** {@code xs:T#1}: the constructor function of the built-in type {@code type}, a type a cast may target. */
    record ConstructorRef(int at, BuiltInType type) implements Expr { }

    /** {@code base => a1 => a2 ...}: each application called with the value so far, then its own arguments. */
    record Arrow(int at, Expr base, List<Applied> calls) implements Expr {
        public Arrow { calls = List.copyOf(calls); }
    }

    /** One arrow application: a static {@code function}, or the function item {@code dynamic} gives; the other is null. */
    record Applied(int at, Callable function, Expr dynamic, List<Expr> args) {
        public Applied { args = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(args)); }
    }

    /**
     * An inline function: a frame of {@code frameSize} slots, its parameters in slots 0 to n − 1, and the variables it
     * captures: when the function item is made, the enclosing frame's slot {@code captured[i]} is copied, and at each call
     * it is put in the function's slot {@code into[i]}. A parameter's type or the result type is null when not declared.
     */
    record Inline(int at, List<QName> paramNames, List<SequenceType> paramTypes, SequenceType result, int frameSize,
                  int[] captured, int[] into, Expr body) implements Expr {
        public Inline {
            paramNames = List.copyOf(paramNames);
            paramTypes = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(paramTypes));
        }
    }

    /** {@code map { k : v, ... }}. */
    record MapConstructor(int at, List<Expr> keys, List<Expr> values) implements Expr {
        public MapConstructor {
            keys = List.copyOf(keys);
            values = List.copyOf(values);
        }
    }

    /** {@code [a, b]}, each a member, or {@code array { e }} ({@code curly}), each item of the one expression a member. */
    record ArrayConstructor(int at, List<Expr> members, boolean curly) implements Expr {
        public ArrayConstructor { members = List.copyOf(members); }
    }
}
