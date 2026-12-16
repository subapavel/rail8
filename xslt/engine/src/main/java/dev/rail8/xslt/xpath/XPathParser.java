package dev.rail8.xslt.xpath;

import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.NodeTest;
import dev.rail8.xslt.xdm.Occurrence;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.SequenceType;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xdm.XmlChars;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static dev.rail8.xslt.xpath.Lexer.*;

/**
 * The XPath 3.1 parser: recursive descent over the {@link Lexer}, one method per level of the grammar, the binary
 * operators by precedence climbing. It builds the {@link Ast}, resolving every name against the {@link StaticContext}
 * and every type name against the built-in types. Errors are static ones with the offset they were found at: XPST0003
 * for syntax, XPST0081 for an unbound prefix, XPST0051, XPST0080 and XPST0008 for type names that cannot be used,
 * XQST0039 for a parameter declared twice, XPTY0004 for a processing-instruction test that names no NCName. Expressions
 * nest at most {@link #MAX_DEPTH} deep. XQuery's grammar extends this one: its parser overrides the protected levels.
 */
public class XPathParser {

    /** How deep expressions may nest, parentheses, predicates and arguments counted. */
    public static final int MAX_DEPTH = 256;

    /** The code of the error for an expression that nests deeper. */
    public static final QName LIMIT_DEPTH = QName.of("urn:rail8:xslt", "LIMIT-DEPTH");

    private static final Set<String> RESERVED = Set.of("array", "attribute", "comment", "document-node", "element",
            "empty-sequence", "function", "if", "item", "map", "namespace-node", "node", "processing-instruction",
            "schema-attribute", "schema-element", "switch", "text", "typeswitch");
    private static final Set<String> KIND_TESTS = Set.of("attribute", "comment", "document-node", "element",
            "namespace-node", "node", "processing-instruction", "schema-attribute", "schema-element", "text");
    private static final Set<String> XQUERY_CLAUSES = Set.of("where", "order", "group", "count", "stable", "for", "let");

    protected final Lexer lx;
    protected final StaticContext context;
    private int depth;

    protected XPathParser(String text, StaticContext context) {
        this.lx = new Lexer(text);
        this.context = context;
    }

    /** The syntax tree of {@code text}, an XPath 3.1 expression; an {@link XdmError} for a static error in it. */
    public static Ast parse(String text, StaticContext context) {
        return new XPathParser(text, context).whole();
    }

    /** The sequence type {@code text} writes, as an {@code as} attribute of a stylesheet does; XPST0003 when it is none. */
    public static SequenceType sequenceType(String text, StaticContext context) {
        XPathParser p = new XPathParser(text, context);
        p.lx.next();
        SequenceType t = p.sequenceType();
        if (p.lx.kind != EOF) throw p.unexpected();
        return t;
    }

    /**
     * The line and column, both from 1, of {@code offset} in {@code text}; a line ends at LF, CR or CR LF, and a column
     * counts characters, a surrogate pair as one.
     */
    public static int[] lineAndColumn(String text, int offset) {
        int line = 1;
        int lineStart = 0;
        int end = Math.min(Math.max(offset, 0), text.length());
        for (int i = 0; i < end; i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r' && (i + 1 >= text.length() || text.charAt(i + 1) != '\n')) {
                line++;
                lineStart = i + 1;
            }
        }
        return new int[] {line, text.codePointCount(lineStart, end) + 1};
    }

    /** The whole text as one expression. */
    protected Ast whole() {
        lx.next();
        Ast e = expr();
        if (lx.kind != EOF) throw unexpected();
        return e;
    }

    // ---- expressions

    /** {@code Expr}: expressions separated by commas. */
    protected Ast expr() {
        int at = lx.start;
        Ast first = exprSingle();
        if (lx.kind != COMMA) return first;
        List<Ast> items = new ArrayList<>();
        items.add(first);
        while (lx.kind == COMMA) {
            lx.next();
            items.add(exprSingle());
        }
        return new Ast.Comma(at, items);
    }

    /** {@code ExprSingle}: a for, let, quantified or if expression, or an or-expression. */
    protected Ast exprSingle() {
        enter();
        try {
            if (lx.kind == NAME && lx.colon < 0) {
                if ((lx.is("for") || lx.is("let") || lx.is("some") || lx.is("every")) && lx.peek() == DOLLAR) {
                    return lx.is("for") || lx.is("let") ? flwor() : quantified();
                }
                if (lx.is("if") && lx.peek() == LPAR) return conditional();
            }
            return binary(1);
        } finally {
            depth--;
        }
    }

    private void enter() {
        if (++depth > MAX_DEPTH) {
            throw new XdmError(LIMIT_DEPTH, "the expression nests deeper than " + MAX_DEPTH + " levels", lx.start);
        }
    }

    private Ast flwor() {
        int at = lx.start;
        List<Ast.Clause> clauses = new ArrayList<>();
        boolean let = lx.is("let");
        lx.next();
        do {
            int bindingAt = lx.start;
            QName var = varName();
            if (let) {
                expect(ASSIGN);
                clauses.add(new Ast.Let(bindingAt, var, exprSingle()));
            } else {
                expectWord("in");
                clauses.add(new Ast.For(bindingAt, var, exprSingle()));
            }
        } while (comma());
        while (!lx.is("return")) {
            if (!clause(clauses)) {
                if (lx.kind == NAME && lx.colon < 0 && XQUERY_CLAUSES.contains(lx.token())) {
                    throw error("XPST0003", "'" + lx.token() + "' starts a clause of XQuery, which XPath does not have: expected 'return'");
                }
                throw expected("'return'");
            }
        }
        lx.next();
        return new Ast.Flwor(at, clauses, exprSingle());
    }

    /** A further clause of a FLWOR expression before its {@code return}: none in XPath. True when one was read. */
    protected boolean clause(List<Ast.Clause> clauses) { return false; }

    private Ast quantified() {
        int at = lx.start;
        boolean every = lx.is("every");
        lx.next();
        List<Ast.For> bindings = new ArrayList<>();
        do {
            int bindingAt = lx.start;
            QName var = varName();
            expectWord("in");
            bindings.add(new Ast.For(bindingAt, var, exprSingle()));
        } while (comma());
        expectWord("satisfies");
        return new Ast.Quantified(at, every, bindings, exprSingle());
    }

    private Ast conditional() {
        int at = lx.start;
        lx.next();
        expect(LPAR);
        Ast condition = expr();
        expect(RPAR);
        expectWord("then");
        Ast then = exprSingle();
        expectWord("else");
        return new Ast.If(at, condition, then, exprSingle());
    }

    /**
     * The binary operators from {@code minLevel} up, by precedence climbing. The operators of a level that chains are
     * read in a loop into one {@link Ast.Chain}, so a long chain costs no depth.
     */
    private Ast binary(int minLevel) {
        Ast left = typed();
        while (true) {
            Op op = operator();
            if (op == null || op.level() < minLevel) return left;
            int at = lx.start;
            if (op.nonAssociative()) {
                lx.next();
                left = new Ast.Binary(at, op, left, binary(op.level() + 1));
                Op next = operator();
                if (next != null && next.level() == op.level()) {
                    throw error("XPST0003", "'" + next.spelling() + "' cannot follow '" + op.spelling() + "' without parentheses");
                }
                continue;
            }
            int level = op.level();
            List<Ast.Link> rest = new ArrayList<>();
            while (op != null && op.level() == level) {
                int opAt = lx.start;
                lx.next();
                rest.add(new Ast.Link(opAt, op, binary(level + 1)));
                op = operator();
            }
            left = new Ast.Chain(at, left, rest);
        }
    }

    /** The binary operator the current token is, in the position of an operator; null when it is none. */
    private Op operator() {
        return switch (lx.kind) {
            case EQUALS -> Op.GENERAL_EQ;
            case NOT_EQUALS -> Op.GENERAL_NE;
            case LESS -> Op.GENERAL_LT;
            case LESS_EQUALS -> Op.GENERAL_LE;
            case GREATER -> Op.GENERAL_GT;
            case GREATER_EQUALS -> Op.GENERAL_GE;
            case PRECEDES -> Op.PRECEDES;
            case FOLLOWS -> Op.FOLLOWS;
            case CONCAT -> Op.CONCAT;
            case PLUS -> Op.PLUS;
            case MINUS -> Op.MINUS;
            case STAR -> Op.MULTIPLY;
            case BAR -> Op.UNION;
            case NAME -> lx.colon >= 0 ? null : switch (lx.token()) {
                case "or" -> Op.OR;
                case "and" -> Op.AND;
                case "eq" -> Op.EQ;
                case "ne" -> Op.NE;
                case "lt" -> Op.LT;
                case "le" -> Op.LE;
                case "gt" -> Op.GT;
                case "ge" -> Op.GE;
                case "is" -> Op.IS;
                case "to" -> Op.TO;
                case "div" -> Op.DIV;
                case "idiv" -> Op.IDIV;
                case "mod" -> Op.MOD;
                case "union" -> Op.UNION;
                case "intersect" -> Op.INTERSECT;
                case "except" -> Op.EXCEPT;
                default -> null;
            };
            default -> null;
        };
    }

    /** {@code cast as}, {@code castable as}, {@code treat as} and {@code instance of}, each at most once, in that order. */
    private Ast typed() {
        Ast e = arrow();
        if (lx.is("cast")) {
            int at = lx.start;
            lx.next();
            expectWord("as");
            BuiltInType t = singleType();
            e = new Ast.CastAs(at, e, t, optional());
        }
        if (lx.is("castable")) {
            int at = lx.start;
            lx.next();
            expectWord("as");
            BuiltInType t = singleType();
            e = new Ast.CastableAs(at, e, t, optional());
        }
        if (lx.is("treat")) {
            int at = lx.start;
            lx.next();
            expectWord("as");
            e = new Ast.TreatAs(at, e, sequenceType());
        }
        if (lx.is("instance")) {
            int at = lx.start;
            lx.next();
            expectWord("of");
            e = new Ast.InstanceOf(at, e, sequenceType());
        }
        return e;
    }

    private boolean optional() {
        if (lx.kind != QUESTION) return false;
        lx.next();
        return true;
    }

    /** {@code =>}: the applications, in a loop, as one {@link Ast.Arrow}. */
    private Ast arrow() {
        Ast e = unary();
        if (lx.kind != ARROW) return e;
        int start = lx.start;
        List<Ast.Applied> calls = new ArrayList<>();
        while (lx.kind == ARROW) {
            int at = lx.start;
            lx.next();
            if (lx.kind == NAME || lx.kind == EQNAME) {
                QName name = name(context.defaultFunctionNamespace());
                calls.add(new Ast.Applied(at, name, null, arguments()));
            } else if (lx.kind == DOLLAR) {
                Ast f = new Ast.VarRef(lx.start, varName());
                calls.add(new Ast.Applied(at, null, f, arguments()));
            } else if (lx.kind == LPAR) {
                Ast f = parenthesized();
                calls.add(new Ast.Applied(at, null, f, arguments()));
            } else {
                throw expected("a function name, a variable or a parenthesized expression after '=>'");
            }
        }
        return new Ast.Arrow(start, e, calls);
    }

    /** Signs, then a simple map: the signs as one {@link Ast.Unary}, negating when their {@code -} are odd. */
    private Ast unary() {
        if (lx.kind != PLUS && lx.kind != MINUS) return simpleMap();
        int at = lx.start;
        boolean minus = false;
        while (lx.kind == PLUS || lx.kind == MINUS) {
            minus ^= lx.kind == MINUS;
            lx.next();
        }
        return new Ast.Unary(at, minus, simpleMap());
    }

    private Ast simpleMap() {
        Ast e = path();
        if (lx.kind != BANG) return e;
        int start = lx.start;
        List<Ast.Link> rest = new ArrayList<>();
        while (lx.kind == BANG) {
            int at = lx.start;
            lx.next();
            rest.add(new Ast.Link(at, Op.MAP, path()));
        }
        return new Ast.Chain(start, e, rest);
    }

    /** {@code PathExpr}: a lone {@code /}, a path from the root, or a relative path; a path of two or more steps is one {@link Ast.Chain}. */
    private Ast path() {
        int start = lx.start;
        Ast first;
        List<Ast.Link> rest = new ArrayList<>(0);
        if (lx.kind == SLASH) {
            lx.next();
            first = new Ast.Root(start);
            if (!startsStep()) return first;
            rest.add(new Ast.Link(start, Op.SLASH, step()));
        } else if (lx.kind == SLASHSLASH) {
            lx.next();
            first = new Ast.Root(start);
            rest.add(new Ast.Link(start, Op.SLASH, descendants(start)));
            rest.add(new Ast.Link(start, Op.SLASH, step()));
        } else {
            first = step();
        }
        while (lx.kind == SLASH || lx.kind == SLASHSLASH) {
            int at = lx.start;
            boolean twice = lx.kind == SLASHSLASH;
            lx.next();
            if (twice) rest.add(new Ast.Link(at, Op.SLASH, descendants(at)));
            rest.add(new Ast.Link(at, Op.SLASH, step()));
        }
        return rest.isEmpty() ? first : new Ast.Chain(start, first, rest);
    }

    private static Ast descendants(int at) { return new Ast.Step(at, Axis.DESCENDANT_OR_SELF, ItemType.AnyNode.INSTANCE, List.of()); }

    /** Whether the current token can start a relative path: after a leading {@code /}, it then always does. */
    private boolean startsStep() {
        return switch (lx.kind) {
            case NAME, EQNAME, STAR, NS_WILDCARD, LOCAL_WILDCARD, AT, DOT, DOTDOT, DOLLAR, LPAR, INTEGER, DECIMAL, DOUBLE,
                 STRING, QUESTION, LBRACKET -> true;
            default -> false;
        };
    }

    /** {@code StepExpr}: an axis step, or a postfix expression. */
    private Ast step() {
        int at = lx.start;
        switch (lx.kind) {
            case AT -> {
                lx.next();
                return predicates(at, Axis.ATTRIBUTE, nodeTest(Axis.ATTRIBUTE));
            }
            case DOTDOT -> {
                lx.next();
                return predicates(at, Axis.PARENT, ItemType.AnyNode.INSTANCE);
            }
            case STAR, NS_WILDCARD, LOCAL_WILDCARD -> {
                return predicates(at, Axis.CHILD, nodeTest(Axis.CHILD));
            }
            case NAME -> {
                int next = lx.peek();
                if (next == AXIS) {
                    Axis axis = lx.colon < 0 ? Axis.named(lx.token()) : null;
                    if (axis == null) throw error("XPST0003", "'" + lx.token() + "' is not an axis");
                    lx.next();
                    lx.next();
                    return predicates(at, axis, nodeTest(axis));
                }
                if (next == LPAR && lx.colon < 0 && KIND_TESTS.contains(lx.token())) {
                    String word = lx.token();
                    Axis axis = word.equals("attribute") || word.equals("schema-attribute") ? Axis.ATTRIBUTE
                            : word.equals("namespace-node") ? Axis.NAMESPACE : Axis.CHILD;
                    return predicates(at, axis, kindTest());
                }
                if (next == LPAR || next == HASH || next == LBRACE && lx.colon < 0 && (lx.is("map") || lx.is("array"))) return postfix();
                return predicates(at, Axis.CHILD, nodeTest(Axis.CHILD));
            }
            case EQNAME -> {
                int next = lx.peek();
                if (next == LPAR || next == HASH) return postfix();
                return predicates(at, Axis.CHILD, nodeTest(Axis.CHILD));
            }
            default -> {
                return postfix();
            }
        }
    }

    private Ast predicates(int at, Axis axis, NodeTest test) {
        List<Ast> predicates = new ArrayList<>(0);
        while (lx.kind == LBRACKET) {
            lx.next();
            predicates.add(expr());
            expect(RBRACKET);
        }
        return new Ast.Step(at, axis, test, predicates);
    }

    /** A node test on {@code axis}: a name test, whose unprefixed names are in the axis's principal namespace, or a kind test. */
    private NodeTest nodeTest(Axis axis) {
        switch (lx.kind) {
            case STAR -> {
                lx.next();
                return new NodeTest.NameTest(null, null);
            }
            case NS_WILDCARD -> {
                String uri = lx.uri;
                String prefix = uri == null ? lx.text.substring(lx.start, lx.colon) : null;
                int at = lx.start;
                lx.next();
                return new NodeTest.NameTest(uri != null ? uri : prefix(prefix, at), null);
            }
            case LOCAL_WILDCARD -> {
                String local = lx.text.substring(lx.localStart, lx.end);
                lx.next();
                return new NodeTest.NameTest(null, local);
            }
            case NAME, EQNAME -> {
                if (lx.kind == NAME && lx.colon < 0 && KIND_TESTS.contains(lx.token()) && lx.peek() == LPAR) return kindTest();
                boolean element = axis != Axis.ATTRIBUTE && axis != Axis.NAMESPACE;
                QName name = name(element ? context.defaultElementNamespace() : "");
                return new NodeTest.NameTest(name.uri(), name.local());
            }
            default -> throw expected("a node test");
        }
    }

    /** {@code PostfixExpr}: a primary expression, then its predicates, argument lists and lookups as one {@link Ast.Postfix}. */
    private Ast postfix() {
        int start = lx.start;
        Ast e = primary();
        List<Ast.Suffix> suffixes = null;
        while (true) {
            int at = lx.start;
            Ast.Suffix s;
            switch (lx.kind) {
                case LBRACKET -> {
                    lx.next();
                    Ast predicate = expr();
                    expect(RBRACKET);
                    s = new Ast.Predicate(at, predicate);
                }
                case LPAR -> s = new Ast.Arguments(at, arguments());
                case QUESTION -> {
                    lx.next();
                    s = new Ast.Lookup(at, keySpecifier());
                }
                default -> {
                    return suffixes == null ? e : new Ast.Postfix(start, e, suffixes);
                }
            }
            if (suffixes == null) suffixes = new ArrayList<>();
            suffixes.add(s);
        }
    }

    /** A lookup's key: an NCName or integer as its literal, a parenthesized expression, or null for {@code *}. */
    private Ast keySpecifier() {
        int at = lx.start;
        switch (lx.kind) {
            case NAME -> {
                if (lx.colon >= 0) throw expected("an NCName, an integer, '(' or '*' after '?'");
                String key = lx.token();
                lx.next();
                return new Ast.Literal(at, StringValue.of(key));
            }
            case INTEGER -> {
                return literal();
            }
            case LPAR -> {
                return parenthesized();
            }
            case STAR -> {
                lx.next();
                return null;
            }
            default -> throw expected("an NCName, an integer, '(' or '*' after '?'");
        }
    }

    /** {@code PrimaryExpr}. */
    protected Ast primary() {
        int at = lx.start;
        switch (lx.kind) {
            case INTEGER, DECIMAL, DOUBLE, STRING -> {
                return literal();
            }
            case DOLLAR -> {
                return new Ast.VarRef(at, varName());
            }
            case LPAR -> {
                return parenthesized();
            }
            case DOT -> {
                lx.next();
                return new Ast.ContextItem(at);
            }
            case QUESTION -> {
                lx.next();
                return new Ast.Lookup(at, keySpecifier());
            }
            case LBRACKET -> {
                lx.next();
                List<Ast> members = new ArrayList<>();
                if (lx.kind != RBRACKET) {
                    do members.add(exprSingle()); while (comma());
                }
                expect(RBRACKET);
                return new Ast.ArrayConstructor(at, members, false);
            }
            case NAME, EQNAME -> {
                int next = lx.peek();
                boolean bare = lx.kind == NAME && lx.colon < 0;
                if (bare && lx.is("function") && next == LPAR) return inlineFunction();
                if (bare && next == LBRACE && lx.is("map")) return mapConstructor();
                if (bare && next == LBRACE && lx.is("array")) {
                    lx.next();
                    lx.next();
                    List<Ast> members = lx.kind == RBRACE ? List.of() : List.of(expr());
                    expect(RBRACE);
                    return new Ast.ArrayConstructor(at, members, true);
                }
                if (next == LPAR) {
                    if (bare && RESERVED.contains(lx.token())) {
                        throw error("XPST0003", "'" + lx.token() + "' is a reserved name, not a function's");
                    }
                    QName name = name(context.defaultFunctionNamespace());
                    return new Ast.Call(at, name, arguments());
                }
                if (next == HASH) {
                    if (bare && RESERVED.contains(lx.token())) {
                        throw error("XPST0003", "'" + lx.token() + "' is a reserved name, not a function's");
                    }
                    QName name = name(context.defaultFunctionNamespace());
                    lx.next();
                    if (lx.kind != INTEGER) throw expected("an integer arity after '#'");
                    int arity;
                    try {
                        arity = Integer.parseInt(lx.token());
                    } catch (NumberFormatException e) {
                        throw error("FOAR0002", "the arity " + lx.token() + " is larger than any function's");
                    }
                    lx.next();
                    return new Ast.FunctionRef(at, name, arity);
                }
                throw unexpected();
            }
            default -> throw unexpected();
        }
    }

    private Ast literal() {
        int at = lx.start;
        String t = lx.token();
        Ast.Literal l = switch (lx.kind) {
            case INTEGER -> new Ast.Literal(at, t.length() <= 18 ? IntegerValue.of(Long.parseLong(t)) : IntegerValue.of(new BigInteger(t)));
            case DECIMAL -> new Ast.Literal(at, DecimalValue.of(new BigDecimal(t)));
            case DOUBLE -> new Ast.Literal(at, DoubleValue.of(Double.parseDouble(t)));
            default -> new Ast.Literal(at, StringValue.of(lx.string()));
        };
        lx.next();
        return l;
    }

    /** {@code ( Expr? )}: the expression, or the empty sequence. */
    private Ast parenthesized() {
        int at = lx.start;
        expect(LPAR);
        if (lx.kind == RPAR) {
            lx.next();
            return new Ast.Comma(at, List.of());
        }
        Ast e = expr();
        expect(RPAR);
        return e;
    }

    /** {@code ( arguments )}: each an expression or the placeholder {@code ?}. */
    private List<Ast> arguments() {
        expect(LPAR);
        List<Ast> args = new ArrayList<>();
        if (lx.kind == RPAR) {
            lx.next();
            return args;
        }
        do {
            if (lx.kind == QUESTION) {
                int next = lx.peek();
                if (next == COMMA || next == RPAR) {
                    args.add(new Ast.Placeholder(lx.start));
                    lx.next();
                    continue;
                }
            }
            args.add(exprSingle());
        } while (comma());
        expect(RPAR);
        return args;
    }

    private Ast inlineFunction() {
        int at = lx.start;
        lx.next();
        expect(LPAR);
        List<Ast.Param> params = new ArrayList<>();
        Set<QName> names = new HashSet<>();
        if (lx.kind != RPAR) {
            do {
                int paramAt = lx.start;
                QName name = varName();
                if (!names.add(name)) {
                    throw XdmError.at("XQST0039", "the parameter $" + name.lexical() + " is declared twice", paramAt);
                }
                SequenceType type = null;
                if (lx.is("as")) {
                    lx.next();
                    type = sequenceType();
                }
                params.add(new Ast.Param(name, type));
            } while (comma());
        }
        expect(RPAR);
        SequenceType result = null;
        if (lx.is("as")) {
            lx.next();
            result = sequenceType();
        }
        return new Ast.InlineFunction(at, params, result, enclosed());
    }

    /** {@code { Expr? }}: the expression, or the empty sequence. */
    private Ast enclosed() {
        int at = lx.start;
        expect(LBRACE);
        if (lx.kind == RBRACE) {
            lx.next();
            return new Ast.Comma(at, List.of());
        }
        Ast e = expr();
        expect(RBRACE);
        return e;
    }

    private Ast mapConstructor() {
        int at = lx.start;
        lx.next();
        expect(LBRACE);
        List<Ast> keys = new ArrayList<>();
        List<Ast> values = new ArrayList<>();
        if (lx.kind != RBRACE) {
            do {
                keys.add(exprSingle());
                expect(COLON);
                values.add(exprSingle());
            } while (comma());
        }
        expect(RBRACE);
        return new Ast.MapConstructor(at, keys, values);
    }

    // ---- types

    /** {@code SequenceType}. */
    protected SequenceType sequenceType() {
        if (lx.is("empty-sequence") && lx.peek() == LPAR) {
            lx.next();
            expect(LPAR);
            expect(RPAR);
            return SequenceType.EMPTY;
        }
        ItemType item = itemType();
        Occurrence occurrence = switch (lx.kind) {
            case QUESTION -> Occurrence.ZERO_OR_ONE;
            case STAR -> Occurrence.ZERO_OR_MORE;
            case PLUS -> Occurrence.ONE_OR_MORE;
            default -> Occurrence.ONE;
        };
        if (occurrence != Occurrence.ONE) lx.next();
        return new SequenceType(item, occurrence);
    }

    /** {@code ItemType}. */
    private ItemType itemType() {
        enter();
        try {
            if (lx.kind == LPAR) {
                lx.next();
                ItemType t = itemType();
                expect(RPAR);
                return t;
            }
            if (lx.kind == NAME && lx.colon < 0 && lx.peek() == LPAR) {
                String word = lx.token();
                if (KIND_TESTS.contains(word)) return kindTest();
                switch (word) {
                    case "item" -> {
                        lx.next();
                        expect(LPAR);
                        expect(RPAR);
                        return ItemType.AnyItem.INSTANCE;
                    }
                    case "function" -> {
                        lx.next();
                        expect(LPAR);
                        if (lx.kind == STAR) {
                            lx.next();
                            expect(RPAR);
                            return ItemType.AnyFunctionTest.INSTANCE;
                        }
                        List<SequenceType> params = new ArrayList<>();
                        if (lx.kind != RPAR) {
                            do params.add(sequenceType()); while (comma());
                        }
                        expect(RPAR);
                        expectWord("as");
                        return new ItemType.FunctionTest(params, sequenceType());
                    }
                    case "map" -> {
                        lx.next();
                        expect(LPAR);
                        if (lx.kind == STAR) {
                            lx.next();
                            expect(RPAR);
                            return ItemType.AnyMapTest.INSTANCE;
                        }
                        ItemType.Atomic key = atomicType();
                        expect(COMMA);
                        SequenceType value = sequenceType();
                        expect(RPAR);
                        return new ItemType.MapTest(key, value);
                    }
                    case "array" -> {
                        lx.next();
                        expect(LPAR);
                        if (lx.kind == STAR) {
                            lx.next();
                            expect(RPAR);
                            return ItemType.AnyArrayTest.INSTANCE;
                        }
                        SequenceType member = sequenceType();
                        expect(RPAR);
                        return new ItemType.ArrayTest(member);
                    }
                    default -> { }
                }
            }
            if (lx.kind == NAME || lx.kind == EQNAME) return atomicType();
            throw expected("an item type");
        } finally {
            depth--;
        }
    }

    /** A generalized atomic type by name: XPST0051 when the name is no such type. */
    private ItemType.Atomic atomicType() {
        int at = lx.start;
        if (lx.kind != NAME && lx.kind != EQNAME) throw expected("a type name");
        QName name = name(context.defaultElementNamespace());
        if (lx.kind == LPAR) throw unexpected();
        BuiltInType t = BuiltInType.named(name);
        if (t == null || !t.isGeneralizedAtomic()) {
            throw XdmError.at("XPST0051", name.lexical() + " is not an atomic or union type", at);
        }
        return new ItemType.Atomic(t);
    }

    /** The type of {@code cast as} and {@code castable as}: XPST0051 for no simple type, XPST0080 for one a cast cannot target. */
    private BuiltInType singleType() {
        int at = lx.start;
        if (lx.kind != NAME && lx.kind != EQNAME) throw expected("a type name");
        QName name = name(context.defaultElementNamespace());
        if (lx.kind == LPAR) throw unexpected();
        BuiltInType t = BuiltInType.named(name);
        if (t == null || t.variety() == BuiltInType.Variety.COMPLEX) {
            throw XdmError.at("XPST0051", name.lexical() + " is not a simple type", at);
        }
        if (!t.isCastTarget()) throw XdmError.at("XPST0080", "no value can be cast to " + name.lexical(), at);
        return t;
    }

    /** A kind test, its keyword the current token. */
    private ItemType.KindTest kindTest() {
        String word = lx.token();
        lx.next();
        expect(LPAR);
        ItemType.KindTest test = switch (word) {
            case "node" -> ItemType.AnyNode.INSTANCE;
            case "text" -> new ItemType.TextTest();
            case "comment" -> new ItemType.CommentTest();
            case "namespace-node" -> new ItemType.NamespaceNodeTest();
            case "document-node" -> {
                if (lx.kind == RPAR) yield new ItemType.DocumentTest(null);
                if (!(lx.is("element") || lx.is("schema-element")) || lx.peek() != LPAR) throw expected("element() or schema-element()");
                yield new ItemType.DocumentTest(kindTest());
            }
            case "element" -> {
                if (lx.kind == RPAR) yield new ItemType.ElementTest(null, null, false);
                QName name = wildcardOrName(context.defaultElementNamespace());
                BuiltInType type = null;
                boolean nillable = false;
                if (comma()) {
                    type = typeName();
                    nillable = optional();
                }
                yield new ItemType.ElementTest(name, type, nillable);
            }
            case "attribute" -> {
                if (lx.kind == RPAR) yield new ItemType.AttributeTest(null, null);
                QName name = wildcardOrName("");
                yield new ItemType.AttributeTest(name, comma() ? typeName() : null);
            }
            case "schema-element", "schema-attribute" -> {
                int at = lx.start;
                QName name = name(word.equals("schema-element") ? context.defaultElementNamespace() : "");
                throw XdmError.at("XPST0008", name.lexical() + " is not a declared " + (word.equals("schema-element") ? "element" : "attribute")
                        + ": no schema is imported", at);
            }
            case "processing-instruction" -> {
                if (lx.kind == RPAR) yield new ItemType.PITest(null);
                if (lx.kind == NAME && lx.colon < 0) {
                    String target = lx.token();
                    lx.next();
                    yield new ItemType.PITest(target);
                }
                if (lx.kind == STRING) {
                    String target = XmlChars.collapse(lx.string());
                    if (!XmlChars.isNCName(target)) throw error("XPTY0004", "\"" + target + "\" is not an NCName");
                    lx.next();
                    yield new ItemType.PITest(target);
                }
                throw expected("an NCName or a string literal");
            }
            default -> throw new IllegalStateException(word);
        };
        expect(RPAR);
        return test;
    }

    /** {@code *} as null, or a name with {@code defaultUri} for no prefix. */
    private QName wildcardOrName(String defaultUri) {
        if (lx.kind == STAR) {
            lx.next();
            return null;
        }
        if (lx.kind != NAME && lx.kind != EQNAME) throw expected("a name or '*'");
        return name(defaultUri);
    }

    /** The type name of an element or attribute test: XPST0008 when it names no type. */
    private BuiltInType typeName() {
        int at = lx.start;
        if (lx.kind != NAME && lx.kind != EQNAME) throw expected("a type name");
        QName name = name(context.defaultElementNamespace());
        BuiltInType t = BuiltInType.named(name);
        if (t == null) throw XdmError.at("XPST0008", name.lexical() + " is not a known type", at);
        return t;
    }

    // ---- names and tokens

    /** The current NAME or EQNAME token as an expanded name, {@code defaultUri} for no prefix; then the next token. */
    protected QName name(String defaultUri) {
        int kind = lx.kind;
        int start = lx.start;
        int colon = lx.colon;
        String uri = lx.uri;
        String local = kind == EQNAME ? lx.text.substring(lx.localStart, lx.end)
                : kind == NAME ? lx.text.substring(colon < 0 ? start : colon + 1, lx.end) : null;
        if (local == null) throw expected("a name");
        lx.next();
        if (kind == EQNAME) return new QName(uri, local, "");
        if (colon < 0) return new QName(defaultUri, local, "");
        String prefix = lx.text.substring(start, colon);
        return new QName(prefix(prefix, start), local, prefix);
    }

    /** The URI bound to {@code prefix}: XPST0081 when none is. */
    private String prefix(String prefix, int at) {
        String uri = context.namespace(prefix);
        if (uri == null) throw XdmError.at("XPST0081", "no namespace is bound to the prefix " + prefix, at);
        return uri;
    }

    /** {@code $name}: a variable's name, in no namespace when unprefixed. */
    protected QName varName() {
        expect(DOLLAR);
        if (lx.kind != NAME && lx.kind != EQNAME) throw expected("a variable name after '$'");
        return name("");
    }

    /** Whether the current token is a comma; if so, the next token. */
    private boolean comma() {
        if (lx.kind != COMMA) return false;
        lx.next();
        return true;
    }

    protected void expect(int kind) {
        if (lx.kind != kind) throw expected("'" + Lexer.spelling(kind) + "'");
        lx.next();
    }

    protected void expectWord(String word) {
        if (!lx.is(word)) throw expected("'" + word + "'");
        lx.next();
    }

    protected XdmError expected(String what) {
        return error("XPST0003", "expected " + what + ", found " + found());
    }

    protected XdmError unexpected() { return error("XPST0003", "unexpected " + found()); }

    private String found() {
        if (lx.kind == EOF) return "the end of the expression";
        String t = lx.token();
        return "'" + (t.length() > 40 ? t.substring(0, 40) + "…" : t) + "'";
    }

    protected XdmError error(String code, String message) { return XdmError.at(code, message, lx.start); }
}
