package dev.rail8.steps.xslt;

import net.sf.saxon.Controller;
import net.sf.saxon.expr.DynamicFunctionCall;
import net.sf.saxon.expr.Expression;
import net.sf.saxon.expr.instruct.Block;
import net.sf.saxon.expr.Operand;
import net.sf.saxon.expr.FunctionCall;
import net.sf.saxon.expr.Literal;
import net.sf.saxon.expr.StaticContext;
import net.sf.saxon.expr.StringLiteral;
import net.sf.saxon.expr.XPathContext;
import net.sf.saxon.expr.parser.ContextItemStaticInfo;
import net.sf.saxon.expr.parser.ExpressionTool;
import net.sf.saxon.expr.parser.ExpressionVisitor;
import net.sf.saxon.expr.parser.RebindingMap;
import net.sf.saxon.expr.parser.RetainedStaticContext;
import net.sf.saxon.functions.CollatingFunctionFree;
import net.sf.saxon.functions.ElementAvailable;
import net.sf.saxon.functions.FunctionLibrary;
import net.sf.saxon.functions.FunctionLibraryList;
import net.sf.saxon.functions.Serialize;
import net.sf.saxon.functions.StreamAvailable;
import net.sf.saxon.functions.SystemFunction;
import net.sf.saxon.functions.TypeAvailable;
import net.sf.saxon.functions.registry.BuiltInFunctionSet;
import net.sf.saxon.functions.registry.UseWhen30FunctionSet;
import net.sf.saxon.functions.registry.XSLT30FunctionSet;
import net.sf.saxon.functions.hof.FunctionLiteral;
import net.sf.saxon.functions.hof.PartialApply;
import net.sf.saxon.ma.map.MapItem;
import net.sf.saxon.value.AtomicValue;
import net.sf.saxon.om.FunctionItem;
import net.sf.saxon.om.Item;
import net.sf.saxon.om.NodeInfo;
import net.sf.saxon.om.Sequence;
import net.sf.saxon.functions.ResolveURI;
import net.sf.saxon.value.AnyURIValue;
import net.sf.saxon.om.NamespaceUri;
import net.sf.saxon.om.StructuredQName;
import net.sf.saxon.style.StylesheetFunctionLibrary;
import net.sf.saxon.trans.SymbolicName;
import net.sf.saxon.trans.XPathException;
import net.sf.saxon.tree.iter.AxisIterator;
import net.sf.saxon.om.AxisInfo;
import net.sf.saxon.pattern.NodeKindTest;
import net.sf.saxon.type.Type;
import net.sf.saxon.value.BooleanValue;
import net.sf.saxon.value.QNameValue;
import net.sf.saxon.value.StringValue;
import net.sf.saxon.tree.iter.AtomicIterator;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * One library of the processor's functions, answering only by the module's list ({@link Allowed}) for the place
 * where the processor binds a function for a flow's code: a name the list does not name is not bound, and the
 * refusal is recorded in the compilation open on the thread ({@link Refusals}), which fails the build whatever the
 * processor does with the name afterwards. A name in a namespace of the vendor is refused; a name the processor's own
 * libraries bind in any namespace other than the standard's is refused too.
 *
 * <p>{@link #install} wraps every library of a list the processor makes for a flow's code but the stylesheet's own
 * functions. Five functions of the list are bound to the module's own versions: {@code type-available()} answers
 * {@code false} for a type of the vendor's namespace for Java types without asking for the class,
 * {@code element-available()} answers {@code false} for an element the module's check refuses, {@code serialize()}
 * refuses a serialization parameter off the list before the processor acts on it, {@code resolve-uri()} keeps a
 * spelling of the package whole, and {@code stream-available()} is a request to read, refused. The parameters of a call on
 * {@code serialize()}, when they are written in the code, are checked once when it is bound, by serializing nothing with
 * them, whatever is to be serialized: what they would refuse at every message fails the build instead.
 */
final class ListedLibrary implements FunctionLibrary {

    private final Allowed.Kind kind;
    private final FunctionLibrary delegate;

    private ListedLibrary(Allowed.Kind kind, FunctionLibrary delegate) {
        this.kind = kind;
        this.delegate = delegate;
    }

    /**
     * Wraps each library of {@code list}, but the stylesheet's own functions, in the list of the place {@code list} is
     * made for: static expressions when it holds the static set, a stylesheet when it holds the stylesheet's own
     * functions or XSLT's set, an expression otherwise.
     */
    static void install(FunctionLibraryList list) {
        List<FunctionLibrary> libraries = list.libraryList;
        Allowed.Kind kind = Allowed.Kind.EXPRESSION;
        for (FunctionLibrary library : libraries) {
            if (library instanceof UseWhen30FunctionSet) {
                kind = Allowed.Kind.STATIC;
                break;
            }
            if (library instanceof XSLT30FunctionSet || library instanceof StylesheetFunctionLibrary) kind = Allowed.Kind.STYLESHEET;
        }
        for (int i = 0; i < libraries.size(); i++) {
            FunctionLibrary library = libraries.get(i);
            if (!(library instanceof ListedLibrary) && !(library instanceof StylesheetFunctionLibrary)) {
                libraries.set(i, new ListedLibrary(kind, library));
            }
        }
    }

    /** Whether the list refuses {@code Q{namespace}local} with {@code arity} arguments wherever it is named. */
    private boolean refused(String namespace, String local, int arity) {
        return Allowed.vendor(namespace) || Allowed.standardFunctions(namespace) && !Allowed.function(kind, namespace, local, arity);
    }

    /** How a build error names a function: its local name in the {@code fn} namespace, else its braced name; then its arity. */
    static String display(StructuredQName name, int arity) {
        String namespace = name.getNamespaceUri().toString();
        return (namespace.equals(Allowed.FN) ? name.getLocalPart() : "Q{" + namespace + "}" + name.getLocalPart()) + "#" + arity;
    }

    private static void unavailable(StaticContext env, StructuredQName name, int arity) {
        String module = env.getContainingLocation() == null ? null : env.getContainingLocation().getSystemId();
        Refusals.unavailable(module, "the function " + display(name, arity));
    }

    @Override
    public void setConfiguration(net.sf.saxon.Configuration config) { delegate.setConfiguration(config); }

    /**
     * Whether the function is on the list and the library has it. A static expression answers by the stylesheet's
     * list: {@code function-available()} is a question, not a use.
     */
    @Override
    public boolean isAvailable(SymbolicName.F name, int languageLevel) {
        StructuredQName q = name.getComponentName();
        String namespace = q.getNamespaceUri().toString();
        Allowed.Kind asked = kind == Allowed.Kind.STATIC ? Allowed.Kind.STYLESHEET : kind;
        return Allowed.standardFunctions(namespace) && Allowed.function(asked, namespace, q.getLocalPart(), name.getArity())
                && delegate.isAvailable(name, languageLevel);
    }

    @Override
    public Expression bind(SymbolicName.F name, Expression[] staticArgs, Map<StructuredQName, Integer> keywords, StaticContext env,
                           List<String> reasons) throws XPathException {
        StructuredQName q = name.getComponentName();
        String namespace = q.getNamespaceUri().toString();
        if (refused(namespace, q.getLocalPart(), name.getArity())) {
            unavailable(env, q, name.getArity());
            return null;
        }
        SystemFunction own = own(q, name.getArity());
        if (own != null) {
            RetainedStaticContext rsc = new RetainedStaticContext(env);
            own.setRetainedStaticContext(rsc);
            Expression call = own.makeFunctionCall(staticArgs);
            call.setRetainedStaticContext(rsc);
            if (own instanceof ListedSerialize && staticArgs.length > 1) checkIfConstant(own, staticArgs[1], rsc, env);
            return call;
        }
        Expression bound = delegate.bind(name, staticArgs, keywords, env, reasons);
        if (bound != null && !Allowed.standardFunctions(namespace)) {
            unavailable(env, q, name.getArity());
            return null;
        }
        int collation = collationArgument(namespace, q.getLocalPart());
        if (bound != null && collation >= 0 && collation < staticArgs.length && staticArgs[collation] instanceof StringLiteral written) {
            ListedStyleNodes.listed(written.stringify());
        }
        return bound;
    }

    /**
     * The place of the collation among the arguments of a function on the list that takes one and is the processor's
     * own; -1 for every other. Each of them checks a collation it is given as computed when the message runs.
     */
    private static int collationArgument(String namespace, String local) {
        if (local.equals("sort") && (Allowed.FN.equals(namespace) || Allowed.ARRAY.equals(namespace))) return 1;
        return local.equals("deep-equal") && Allowed.FN.equals(namespace) ? 2 : -1;
    }

    @Override
    public FunctionItem getFunctionItem(SymbolicName.F name, StaticContext env) throws XPathException {
        StructuredQName q = name.getComponentName();
        String namespace = q.getNamespaceUri().toString();
        if (refused(namespace, q.getLocalPart(), name.getArity())) {
            unavailable(env, q, name.getArity());
            return null;
        }
        SystemFunction own = own(q, name.getArity());
        if (own != null) {
            own.setRetainedStaticContext(env.makeRetainedStaticContext());
            return own;
        }
        FunctionItem item = delegate.getFunctionItem(name, env);
        if (item != null && !Allowed.standardFunctions(namespace)) {
            unavailable(env, q, name.getArity());
            return null;
        }
        return item;
    }

    @Override
    public FunctionLibrary copy() { return new ListedLibrary(kind, delegate.copy()); }

    /** The functions bound to the module's own versions, by local name in the {@code fn} namespace. */
    private static final Map<String, Supplier<SystemFunction>> OWN = Map.of(
            "type-available", ListedTypeAvailable::new,
            "element-available", ListedElementAvailable::new,
            "serialize", ListedSerialize::new,
            "resolve-uri", SpelledResolveUri::new,
            "stream-available", RefusedStreamAvailable::new);

    /**
     * The module's own version of {@code fn:local#arity} when the delegate is the set that holds it, also of every
     * function that takes a collation as an argument; {@code null} otherwise.
     */
    private SystemFunction own(StructuredQName name, int arity) {
        if (!name.getNamespaceUri().toString().equals(Allowed.FN) || !(delegate instanceof BuiltInFunctionSet set)
                || !set.getNamespace().toString().equals(Allowed.FN)) {
            return null;
        }
        BuiltInFunctionSet.Entry entry = set.getFunctionDetails(name.getLocalPart(), arity);
        if (entry == null) return null;
        entry.ensurePopulated();
        Supplier<SystemFunction> made = OWN.get(name.getLocalPart());
        if (made == null && entry.implementationFactory.get() instanceof CollatingFunctionFree) made = ListedCollating::new;
        if (made == null) return null;
        SystemFunction function = made.get();
        function.setDetails(entry);
        function.setArity(arity);
        return function;
    }

    /**
     * Serializes nothing with the parameters {@code options} once, in the compilation, when they are written in the code:
     * made of literals and of documents {@code parse-xml()} makes of them, with no other call, no variable and no focus,
     * whatever is to be serialized. When the parameters are a map constructor some of whose entries are computed, each
     * entry written as literals is checked so on its own. A refusal it makes is recorded there; any other error is left
     * to the message, which raises it. Parameters computed in any other way are checked when the message runs.
     */
    private static void checkIfConstant(SystemFunction serialize, Expression options, RetainedStaticContext rsc, StaticContext env) {
        if (written(options)) {
            serializeNothing(serialize, options, rsc, env);
            return;
        }
        if (options instanceof FunctionCall merge && isFunction(merge, NamespaceUri.MAP_FUNCTIONS, "merge") && merge.getArguments().length > 0) {
            Expression entries = merge.getArg(0);
            List<Expression> each = new ArrayList<>();
            if (entries instanceof Block block) {
                for (Operand entry : block.getOperanda()) each.add(entry.getChildExpression());
            } else {
                each.add(entries);
            }
            for (Expression entry : each) {
                if (entry instanceof Literal && written(entry)) serializeNothing(serialize, entry, rsc, env);
            }
        }
    }

    /** Whether {@code options} are written in the code, as {@link #checkIfConstant} reads it. */
    private static boolean written(Expression options) {
        return !ExpressionTool.dependsOnFocus(options) && !ExpressionTool.refersToVariableOrFunction(options)
                && !ExpressionTool.contains(options, false, e -> e instanceof FunctionCall f && !isParseXml(f));
    }

    /**
     * Checks, as {@link #checkIfConstant} does, every call on {@code serialize#2} in {@code parsed} through the function
     * item itself, whether all its arguments are given or it is partly applied, when its parameters are given.
     */
    static void checkSerializeItems(Expression parsed, StaticContext env) {
        Expression target = null;
        Expression options = null;
        if (parsed instanceof DynamicFunctionCall) {
            List<Operand> operands = new java.util.ArrayList<>();
            parsed.operands().forEach(operands::add);
            target = operands.get(0).getChildExpression();
            options = operands.size() > 2 ? operands.get(2).getChildExpression() : null;
        } else if (parsed instanceof PartialApply partly) {
            target = partly.getBaseExpression();
            options = partly.getNumberOfArguments() > 1 ? partly.getArgument(1) : null;
        }
        if (target instanceof FunctionLiteral item && item.getGroundedValue() instanceof ListedSerialize serialize && options != null) {
            checkIfConstant(serialize, options, serialize.getRetainedStaticContext(), env);
        }
        for (Operand operand : parsed.operands()) checkSerializeItems(operand.getChildExpression(), env);
    }

    private static void serializeNothing(SystemFunction serialize, Expression options, RetainedStaticContext rsc, StaticContext env) {
        Expression nothing = serialize.makeFunctionCall(Literal.makeEmptySequence(), options.copy(new RebindingMap()));
        nothing.setRetainedStaticContext(rsc);
        try {
            nothing.evaluateItem(new Controller(env.getConfiguration()).newXPathContext());   // parse-xml() needs a controller
        } catch (XPathException | RuntimeException atAMessage) {
            // a dynamic error raised at a message all the same; a refusal is already recorded
        }
    }

    private static boolean isParseXml(FunctionCall f) {
        return isFunction(f, NamespaceUri.FN, "parse-xml");
    }

    private static boolean isFunction(FunctionCall f, NamespaceUri namespace, String local) {
        StructuredQName name = f.getFunctionName();
        return name != null && namespace.equals(name.getNamespaceUri()) && local.equals(name.getLocalPart());
    }

    /** The name {@code lexical} names as a type or an element, or {@code null} when it names none. */
    private static StructuredQName name(String lexical, RetainedStaticContext rsc) {
        try {
            String s = lexical.strip();
            if (s.indexOf(':') < 0 && !s.startsWith("Q{")) return new StructuredQName("", rsc.getURIForPrefix("", true), s);
            return StructuredQName.fromLexicalQName(s, false, true, rsc);
        } catch (XPathException | RuntimeException invalid) {
            return null;
        }
    }

    /**
     * A function that takes a collation as an argument, which checks the collation as written or as computed before the
     * processor resolves it against a base: one off the list, or one that is not a URI, is refused.
     */
    static final class ListedCollating extends CollatingFunctionFree {

        @Override
        public Expression makeOptimizedFunctionCall(ExpressionVisitor visitor, ContextItemStaticInfo contextInfo, Expression... arguments)
                throws XPathException {
            if (arguments[getCollationArgument()] instanceof StringLiteral written) ListedStyleNodes.listed(written.stringify());
            return super.makeOptimizedFunctionCall(visitor, contextInfo, arguments);
        }

        @Override
        public Sequence call(XPathContext context, Sequence[] arguments) throws XPathException {
            Sequence[] args = arguments.clone();
            int c = getCollationArgument();
            args[c] = arguments[c].materialize();
            Item collation = args[c].head();
            if (collation != null) ListedStyleNodes.listed(collation.getStringValue());
            return super.call(context, args);
        }
    }

    /** {@code type-available()} that answers {@code false} for a type of the vendor's namespace for Java types, asking for no class. */
    static final class ListedTypeAvailable extends TypeAvailable {

        private boolean javaType(String lexical) {
            StructuredQName name = name(lexical, getRetainedStaticContext());
            return name != null && name.getNamespaceUri().toString().equals(Allowed.JAVA_TYPE);
        }

        @Override
        public Expression makeFunctionCall(Expression[] arguments) {
            if (arguments[0] instanceof StringLiteral literal && javaType(literal.stringify())) return Literal.makeLiteral(BooleanValue.FALSE);
            return super.makeFunctionCall(arguments);
        }

        @Override
        public BooleanValue call(XPathContext context, Sequence[] arguments) throws XPathException {
            Sequence[] args = arguments.clone();
            args[0] = arguments[0].materialize();
            if (javaType(args[0].head().getStringValue())) return BooleanValue.FALSE;
            return super.call(context, args);
        }
    }

    /**
     * {@code resolve-uri()} that keeps a spelling of the package whole: resolved against {@code rail8:///p}, a reference
     * answers {@code rail8:///…}, where the processor's own drops the empty authority ({@code rail8:/…}). A base in the
     * {@code jar} scheme, which the processor would hand to the JVM's URLs, is an error {@code FORG0002}.
     */
    static final class SpelledResolveUri extends ResolveURI {
        @Override
        public Sequence call(XPathContext context, Sequence[] arguments) throws XPathException {
            Sequence[] args = arguments.clone();
            for (int i = 0; i < args.length; i++) args[i] = arguments[i].materialize();
            Item base = args.length == 2 ? args[1].head() : null;
            String against = base != null ? base.getStringValue() : getStaticBaseUriString();
            if (args[0].head() != null && against != null && against.startsWith("jar:")) {
                throw new XPathException("a base in the jar scheme is not resolved", "FORG0002", context);
            }
            Sequence resolved = super.call(context, args);
            Item item = resolved.head();
            if (item == null) return resolved;
            String uri = item.getStringValue();
            String scheme = BuildScope.SCHEME + ":/";
            if (uri.startsWith(scheme) && !uri.startsWith(scheme + "/")) return new AnyURIValue(scheme + "//" + uri.substring(scheme.length()));
            return resolved;
        }
    }

    /** {@code stream-available()}: a request to read, refused before the processor looks the name up. */
    static final class RefusedStreamAvailable extends StreamAvailable {
        @Override
        public BooleanValue call(XPathContext context, Sequence[] arguments) throws XPathException {
            throw Refusals.refuse(Refusals.Kind.READ);
        }
    }

    /** {@code element-available()} that answers {@code false} for an XSLT element off the list and for an element of the vendor. */
    static final class ListedElementAvailable extends ElementAvailable {

        @Override
        public BooleanValue call(XPathContext context, Sequence[] arguments) throws XPathException {
            Sequence[] args = arguments.clone();
            args[0] = arguments[0].materialize();
            StructuredQName name = name(args[0].head().getStringValue(), getRetainedStaticContext());
            if (name != null) {
                String namespace = name.getNamespaceUri().toString();
                if (Allowed.vendor(namespace) || namespace.equals(Allowed.XSLT) && !Allowed.ELEMENTS.contains(name.getLocalPart())) {
                    return BooleanValue.FALSE;
                }
            }
            return super.call(context, args);
        }
    }

    /**
     * {@code serialize()} that refuses a serialization parameter off the list before the processor reads the
     * parameters: a key of the map, or a child of the {@code serialization-parameters} element. A parameter document is
     * a request to read, refused as such.
     */
    static final class ListedSerialize extends Serialize {

        @Override
        public StringValue call(XPathContext context, Sequence[] arguments) throws XPathException {
            if (arguments.length < 2) return super.call(context, arguments);
            Sequence[] args = arguments.clone();
            args[1] = arguments[1].materialize();
            Item parameters = args[1].head();
            if (parameters instanceof MapItem map) {
                AtomicIterator keys = map.keys();
                for (AtomicValue key = keys.next(); key != null; key = keys.next()) {
                    if (key instanceof QNameValue qname ? !qname.getStructuredQName().getNamespaceUri().isEmpty()
                            || !Allowed.SERIALIZATION_PARAMETERS.contains(qname.getStructuredQName().getLocalPart())
                            : !Allowed.SERIALIZATION_PARAMETERS.contains(key.getStringValue())) {
                        throw Refusals.refuse(Refusals.Kind.PARAMETER);
                    }
                }
            } else if (parameters instanceof NodeInfo element && element.getNodeKind() == Type.ELEMENT) {
                AxisIterator children = element.iterateAxis(AxisInfo.CHILD, NodeKindTest.ELEMENT);
                for (NodeInfo child = children.next(); child != null; child = children.next()) {
                    boolean output = child.getNamespaceUri().toString().equals(Allowed.OUTPUT);
                    if (output && child.getLocalPart().equals("parameter-document")) throw Refusals.refuse(Refusals.Kind.READ);
                    if (!output || !Allowed.SERIALIZATION_PARAMETERS.contains(child.getLocalPart())) {
                        throw Refusals.refuse(Refusals.Kind.PARAMETER);
                    }
                }
            }
            return super.call(context, args);
        }
    }
}
