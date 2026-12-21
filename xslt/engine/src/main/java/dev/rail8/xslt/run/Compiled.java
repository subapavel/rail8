package dev.rail8.xslt.run;

import dev.rail8.xslt.ir.Callable;
import dev.rail8.xslt.ir.Expr;
import dev.rail8.xslt.ir.Lower;
import dev.rail8.xslt.ir.Optimizer;
import dev.rail8.xslt.regex.RegexLimit;
import dev.rail8.xslt.regex.RegexLimits;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.tree.Names;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Charges;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xml.XmlRuntime;
import dev.rail8.xslt.xpath.Ast;
import dev.rail8.xslt.xpath.StaticContext;

import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * A compiled expression: its code, the frame it needs and the external variables it reads. Immutable once built, so
 * concurrent runs share it.
 */
public final class Compiled {

    /** The current dateTime an expression evaluated at build sees: a constant, in UTC. */
    static final DateTimeValue BUILD_INSTANT = DateTimeValue.of(BuiltInType.DATE_TIME, 2000, 1, 1, 0, 0, 0, 0, 0);

    /** The estimated bytes one node of a compiled expression holds. */
    static final long NODE_BYTES = 48;

    private final Code code;
    private final int frameSize;
    private final List<QName> globals;
    private final long retainedBytes;

    private Compiled(Code code, int frameSize, List<QName> globals, long retainedBytes) {
        this.code = code;
        this.frameSize = frameSize;
        this.globals = globals;
        this.retainedBytes = retainedBytes;
    }

    /**
     * Compiles the expression {@code ast}, whose text is {@code text}. A part whose operands are constants is evaluated at
     * build, each in a run {@code folds} gives; when one fails it is left to the run. {@code check} is called between the
     * phases, every few thousand nodes in each, and after each such evaluation, and throws to end the build. A static
     * error is an {@link XdmError}.
     *
     * @param globals the external variables the expression may read, in the order of their values at a run
     * @param names   the names of the engine's trees
     * @param regexLimits the bounds the expression's patterns are compiled and matched under
     */
    public static Compiled xpath(Ast ast, String text, StaticContext context, List<QName> globals, Names names,
                                 XmlRuntime xml, RegexLimits regexLimits, Supplier<Run> folds, Runnable check) {
        return xpath(ast, text, context, Collation.CODEPOINT, DecimalFormats.STANDARD, globals, names, xml, regexLimits, folds, check);
    }

    /** {@link #xpath}, with {@code collation} the default collation and {@code formats} the decimal formats. */
    public static Compiled xpath(Ast ast, String text, StaticContext context, Collation collation, DecimalFormats formats,
                                 List<QName> globals, Names names, XmlRuntime xml, RegexLimits regexLimits, Supplier<Run> folds,
                                 Runnable check) {
        Lower lower = new Lower(Library.INSTANCE::lookup, globals, check);
        Expr e = lower.lower(ast);
        check.run();
        UnaryOperator<String> namespaces = p -> p.isEmpty() ? context.defaultElementNamespace() : context.namespace(p);
        Regexes regexes = new Regexes(regexLimits);
        Compiler compiler = new Compiler(names, namespaces, context.backwardsCompatible(), check, regexes);
        compiler.collation = collation;
        compiler.decimalFormats = formats;
        Env env = new Env(new Sequence[0], BUILD_INSTANT, DateTimeValue.NO_TIMEZONE, null, xml);
        e = new Optimizer(x -> fold(x, compiler, env, folds, check), check).optimize(e);
        check.run();
        Code code = compiler.compile(e);
        long retained = NODE_BYTES * (lower.nodes() + 1) + 2L * text.length() + 16L * globals.size() + regexes.bytes();
        return new Compiled(code, lower.frameSize(), List.copyOf(globals), retained);
    }

    /**
     * The code of {@code e}, an expression lowered elsewhere (by the XSLT front end): optimised, its constant parts
     * evaluated at build as {@link #xpath} evaluates them, then compiled, its constant patterns into {@code regexes}.
     * {@code fn:function-lookup} finds what {@code lookup} gives when the built-in functions have no such function;
     * {@code collation} is the default collation and {@code formats} the decimal formats.
     */
    public static Code code(Expr e, Names names, UnaryOperator<String> namespaces, boolean compatible, Collation collation,
                            DecimalFormats formats, XmlRuntime xml, Supplier<Run> folds, Regexes regexes, Runnable check,
                            BiFunction<QName, Integer, Callable> lookup) {
        Compiler compiler = new Compiler(names, namespaces, compatible, check, regexes);
        compiler.lookup = lookup;
        compiler.collation = collation;
        compiler.decimalFormats = formats;
        Env env = new Env(new Sequence[0], BUILD_INSTANT, DateTimeValue.NO_TIMEZONE, null, xml);
        e = new Optimizer(x -> fold(x, compiler, env, folds, check), check).optimize(e);
        return compiler.compile(e);
    }

    /** The environment of an expression evaluated at build: the build's fixed instant, and {@code globals}. */
    public static Env buildEnv(Sequence[] globals, String staticBaseUri, XmlRuntime xml) {
        return new Env(globals, BUILD_INSTANT, DateTimeValue.NO_TIMEZONE, staticBaseUri, xml);
    }

    /** {@code x} evaluated at build, or null when it fails: an error, a limit, or what only the run knows. */
    private static Sequence fold(Expr x, Compiler compiler, Env env, Supplier<Run> folds, Runnable check) {
        check.run();
        Run run = folds.get();
        try {
            Ctx c = new Ctx(run, env, new Sequence[0]);
            // the fold's numbers are charged to its own run, so a fold past its limits leaves the compile's account whole
            return Charges.within(run, () -> c.hold(compiler.compile(x).iterate(c)));
        } catch (Limit l) {
            if (l.code().equals("CANCELLED")) throw l;
            check.run();
            return null;
        } catch (XdmError | Unavailable | RegexLimit u) {
            return null;
        }
    }

    /** An estimate, fixed at the end of the build, of the bytes the compiled expression holds. */
    public long retainedBytes() { return retainedBytes; }

    /** The external variables it reads, in the order of their values in {@link Env#globals()}. */
    public List<QName> globals() { return globals; }

    /** A context for one evaluation of the expression in {@code run}: its frame, and {@code item} as the focus. */
    public Ctx context(Run run, Env env, Item item) {
        Ctx c = new Ctx(run, env, new Sequence[frameSize]);
        if (item != null) {
            c.item = item;
            c.pos = 1;
            c.size = 1;
        }
        return c;
    }

    /** The items of the expression's value, computed as they are read. */
    public SequenceIterator iterate(Ctx c) { return code.iterate(c); }

    /** The expression's value, as the expression gives it: computed as it is read, or held. */
    public Sequence eval(Ctx c) { return code.eval(c); }

    /** The expression's effective boolean value. */
    public boolean truth(Ctx c) { return code.ebv(c); }
}
