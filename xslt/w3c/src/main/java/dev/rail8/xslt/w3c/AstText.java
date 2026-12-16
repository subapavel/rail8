package dev.rail8.xslt.w3c;

import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.NodeTest;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.SequenceType;
import dev.rail8.xslt.xpath.Ast;

import java.util.List;

/**
 * An XPath syntax tree as XPath text that parses back to the same tree: every name an EQName, every compound expression
 * in parentheses, every axis spelled out. The parse round-trip prints what the parser built and parses the print again.
 */
final class AstText {

    private final StringBuilder out = new StringBuilder();

    private AstText() { }

    /** The text of {@code ast}. */
    static String of(Ast ast) {
        AstText t = new AstText();
        t.expr(ast);
        return t.out.toString();
    }

    private void expr(Ast ast) {
        switch (ast) {
            case Ast.Literal l -> literal(l.value());
            case Ast.VarRef v -> var(v.name());
            case Ast.ContextItem _ -> out.append('.');
            case Ast.Root _ -> out.append("(/)");
            case Ast.Step s -> {
                out.append(s.axis().spelling()).append("::");
                nodeTest(s.test());
                for (Ast p : s.predicates()) bracketed(p);
            }
            case Ast.Postfix p -> {
                out.append('(');
                parenthesized(p.base());
                for (Ast.Suffix x : p.suffixes()) {
                    switch (x) {
                        case Ast.Predicate q -> bracketed(q.test());
                        case Ast.Arguments a -> arguments(a.args());
                        case Ast.Lookup l -> key(l.key());
                    }
                }
                out.append(')');
            }
            case Ast.Arrow a -> {
                out.append('(');
                parenthesized(a.base());
                for (Ast.Applied x : a.calls()) {
                    out.append(" => ");
                    if (x.name() != null) name(x.name());
                    else parenthesized(x.function());
                    arguments(x.args());
                }
                out.append(')');
            }
            case Ast.Call c -> {
                name(c.name());
                arguments(c.args());
            }
            case Ast.Placeholder _ -> out.append('?');
            case Ast.FunctionRef r -> {
                name(r.name());
                out.append('#').append(r.arity());
            }
            case Ast.InlineFunction f -> {
                out.append("(function(");
                for (int i = 0; i < f.params().size(); i++) {
                    if (i > 0) out.append(", ");
                    var(f.params().get(i).name());
                    if (f.params().get(i).type() != null) {
                        out.append(" as ");
                        sequenceType(f.params().get(i).type());
                    }
                }
                out.append(')');
                if (f.result() != null) {
                    out.append(" as ");
                    sequenceType(f.result());
                }
                out.append(" {");
                expr(f.body());
                out.append("})");
            }
            case Ast.MapConstructor m -> {
                out.append("map{");
                for (int i = 0; i < m.keys().size(); i++) {
                    if (i > 0) out.append(", ");
                    parenthesized(m.keys().get(i));
                    out.append(':');
                    parenthesized(m.values().get(i));
                }
                out.append('}');
            }
            case Ast.ArrayConstructor a -> {
                if (a.curly()) {
                    out.append("array{");
                    if (!a.members().isEmpty()) expr(a.members().getFirst());
                    out.append('}');
                } else {
                    out.append('[');
                    list(a.members());
                    out.append(']');
                }
            }
            case Ast.Lookup l -> {
                out.append('(');
                key(l.key());
                out.append(')');
            }
            case Ast.Comma c -> {
                out.append('(');
                list(c.items());
                out.append(')');
            }
            case Ast.Binary b -> {
                out.append('(');
                parenthesized(b.left());
                out.append(' ').append(b.op().spelling()).append(' ');
                parenthesized(b.right());
                out.append(')');
            }
            case Ast.Chain c -> {
                out.append('(');
                parenthesized(c.first());
                for (Ast.Link l : c.rest()) {
                    out.append(' ').append(l.op().spelling()).append(' ');
                    parenthesized(l.operand());
                }
                out.append(')');
            }
            case Ast.Unary u -> {
                out.append('(').append(u.minus() ? '-' : '+');
                parenthesized(u.operand());
                out.append(')');
            }
            case Ast.Flwor f -> {
                out.append('(');
                boolean let = f.clauses().getFirst() instanceof Ast.Let;
                out.append(let ? "let " : "for ");
                for (int i = 0; i < f.clauses().size(); i++) {
                    if (i > 0) out.append(", ");
                    var(f.clauses().get(i).var());
                    out.append(let ? " := " : " in ");
                    parenthesized(f.clauses().get(i).value());
                }
                out.append(" return ");
                parenthesized(f.result());
                out.append(')');
            }
            case Ast.Quantified q -> {
                out.append('(').append(q.every() ? "every " : "some ");
                for (int i = 0; i < q.bindings().size(); i++) {
                    if (i > 0) out.append(", ");
                    var(q.bindings().get(i).var());
                    out.append(" in ");
                    parenthesized(q.bindings().get(i).value());
                }
                out.append(" satisfies ");
                parenthesized(q.test());
                out.append(')');
            }
            case Ast.If i -> {
                out.append("(if (");
                expr(i.condition());
                out.append(") then ");
                parenthesized(i.then());
                out.append(" else ");
                parenthesized(i.otherwise());
                out.append(')');
            }
            case Ast.InstanceOf i -> typed(i.operand(), " instance of ", i.type());
            case Ast.TreatAs t -> typed(t.operand(), " treat as ", t.type());
            case Ast.CastableAs c -> cast(c.operand(), " castable as ", c.type(), c.optional());
            case Ast.CastAs c -> cast(c.operand(), " cast as ", c.type(), c.optional());
        }
    }

    private void typed(Ast operand, String keyword, SequenceType type) {
        out.append('(');
        parenthesized(operand);
        out.append(keyword);
        sequenceType(type);
        out.append(')');
    }

    private void cast(Ast operand, String keyword, BuiltInType type, boolean optional) {
        out.append('(');
        parenthesized(operand);
        out.append(keyword);
        name(type.qname());
        if (optional) out.append('?');
        out.append(')');
    }

    private void key(Ast key) {
        out.append('?');
        if (key == null) out.append('*');
        else parenthesized(key);
    }

    private void parenthesized(Ast ast) {
        out.append('(');
        expr(ast);
        out.append(')');
    }

    private void bracketed(Ast ast) {
        out.append('[');
        expr(ast);
        out.append(']');
    }

    private void arguments(List<Ast> args) {
        out.append('(');
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) out.append(", ");
            if (args.get(i) instanceof Ast.Placeholder) out.append('?');
            else parenthesized(args.get(i));
        }
        out.append(')');
    }

    private void list(List<Ast> items) {
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) out.append(", ");
            parenthesized(items.get(i));
        }
    }

    private void literal(AtomicValue v) {
        switch (v.type()) {
            case INTEGER -> out.append(v.stringValue());
            case DECIMAL -> {
                String s = v.stringValue();
                out.append(s).append(s.indexOf('.') < 0 ? ".0" : "");
            }
            case DOUBLE -> {
                double d = ((DoubleValue) v).value();
                out.append(Double.isInfinite(d) ? "1.0E400" : Double.toString(d).replace("E", "e"));
                if (!Double.isInfinite(d) && Double.toString(d).indexOf('E') < 0) out.append("e0");
            }
            default -> out.append('"').append(v.stringValue().replace("\"", "\"\"")).append('"');
        }
    }

    private void var(QName name) {
        out.append('$');
        name(name);
    }

    private void name(QName name) { out.append("Q{").append(name.uri()).append('}').append(name.local()); }

    private void nodeTest(NodeTest test) {
        switch (test) {
            case NodeTest.NameTest n -> {
                if (n.uri() == null) out.append('*');
                else out.append("Q{").append(n.uri()).append('}');
                if (n.local() == null) {
                    if (n.uri() != null) out.append('*');
                } else {
                    out.append(n.uri() == null ? ":" : "").append(n.local());
                }
            }
            case ItemType.KindTest k -> itemType(k);
        }
    }

    private void sequenceType(SequenceType type) {
        if (type.item() == null) {
            out.append("empty-sequence()");
            return;
        }
        itemType(type.item());
        out.append(type.occurrence().indicator());
    }

    private void itemType(ItemType type) {
        switch (type) {
            case ItemType.AnyItem _ -> out.append("item()");
            case ItemType.Atomic a -> name(a.type().qname());
            case ItemType.AnyNode _ -> out.append("node()");
            case ItemType.DocumentTest d -> {
                out.append("document-node(");
                if (d.element() != null) itemType(d.element());
                out.append(')');
            }
            case ItemType.ElementTest e -> {
                out.append("element(");
                nameOrWildcard(e.name(), e.type() != null);
                if (e.type() != null) {
                    out.append(", ");
                    name(e.type().qname());
                    if (e.nillable()) out.append('?');
                }
                out.append(')');
            }
            case ItemType.AttributeTest a -> {
                out.append("attribute(");
                nameOrWildcard(a.name(), a.type() != null);
                if (a.type() != null) {
                    out.append(", ");
                    name(a.type().qname());
                }
                out.append(')');
            }
            case ItemType.SchemaElementTest s -> {
                out.append("schema-element(");
                name(s.name());
                out.append(')');
            }
            case ItemType.SchemaAttributeTest s -> {
                out.append("schema-attribute(");
                name(s.name());
                out.append(')');
            }
            case ItemType.PITest p -> out.append("processing-instruction(").append(p.target() == null ? "" : p.target()).append(')');
            case ItemType.CommentTest _ -> out.append("comment()");
            case ItemType.TextTest _ -> out.append("text()");
            case ItemType.NamespaceNodeTest _ -> out.append("namespace-node()");
            case ItemType.AnyFunctionTest _ -> out.append("function(*)");
            case ItemType.FunctionTest f -> {
                out.append("(function(");
                for (int i = 0; i < f.params().size(); i++) {
                    if (i > 0) out.append(", ");
                    sequenceType(f.params().get(i));
                }
                out.append(") as ");
                sequenceType(f.result());
                out.append(')');
            }
            case ItemType.AnyMapTest _ -> out.append("map(*)");
            case ItemType.MapTest m -> {
                out.append("map(");
                itemType(m.key());
                out.append(", ");
                sequenceType(m.value());
                out.append(')');
            }
            case ItemType.AnyArrayTest _ -> out.append("array(*)");
            case ItemType.ArrayTest a -> {
                out.append("array(");
                sequenceType(a.member());
                out.append(')');
            }
        }
    }

    private void nameOrWildcard(QName name, boolean typed) {
        if (name != null) name(name);
        else if (typed) out.append('*');
    }
}
