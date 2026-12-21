package dev.rail8.xslt;

import dev.rail8.xslt.regex.RegexLimit;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.run.Compiled;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.Env;
import dev.rail8.xslt.run.Limit;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.ser.OutputFailed;
import dev.rail8.xslt.ser.Params;
import dev.rail8.xslt.ser.Serializer;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xml.ParseError;
import dev.rail8.xslt.xpath.StaticContext;
import dev.rail8.xslt.xpath.XPathParser;
import dev.rail8.xslt.xsl.Sheet;

import javax.xml.namespace.QName;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** A compiled source. Thread-safe, so concurrent runs share one; it keeps the patterns its runs compute. */
public final class Program {

    private final Engine engine;
    private final Compiled compiled;
    private final String text;
    private final Limits limits;
    /** The compiled stylesheet, or null for an XPath program. */
    private final Sheet sheet;
    /** The patterns this object's runs compute, kept between its runs. */
    private final Regexes computed;

    Program(Engine engine, Compiled compiled, String text, Limits limits) {
        this.engine = engine;
        this.computed = new Regexes(engine.regexLimits());
        this.compiled = compiled;
        this.text = text;
        this.limits = limits;
        this.sheet = null;
    }

    Program(Engine engine, Sheet sheet, Limits limits) {
        this.engine = engine;
        this.computed = new Regexes(engine.regexLimits());
        this.compiled = null;
        this.text = null;
        this.limits = limits;
        this.sheet = sheet;
    }

    /**
     * Runs the program on {@code input}, its document node the context item, and gives back what {@code want} asks for.
     * The current dateTime is the host clock's reading when the run starts. An error, a limit reached, an input that is
     * not well-formed and an interrupt of the running thread ({@code CANCELLED}) are each a {@link RunError}; a function
     * the engine does not implement yet is an {@link UnsupportedOperationException}. A write to the output stream that
     * throws ends the run with an {@link UncheckedIOException} whose cause is the stream's exception, and one that stalls
     * ({@link java.io.InterruptedIOException}) with {@code LIMIT-IO}. A thread whose stack ends before the
     * limit of frames is reached ends the run as that limit does ({@code LIMIT-FRAMES}). A run that wants its result
     * serialized writes it as it is made, output made deep in its templates once the run comes back up, so one that ends
     * with any of these may have written part of it already.
     */
    public <R> R run(Input input, Want<R> want, Bindings bindings) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(want, "want");
        Objects.requireNonNull(bindings, "bindings");
        if (sheet != null) return transform(input, want, bindings);
        Run run = start();
        try {
            Ctx c = context(run, input, bindings, Map.of());
            Object result = switch (want.kind()) {
                case TRUTH -> compiled.truth(c);
                case STRINGS -> strings(compiled.iterate(c), want.max());
                case SERIALIZED -> serialized(run, compiled.iterate(c), want);
                case PARTS -> parts(run, compiled.iterate(c), want);
            };
            @SuppressWarnings("unchecked")
            R r = (R) result;
            return r;
        } catch (Exception e) {
            throw error(e);
        } catch (StackOverflowError e) {
            throw stack();
        }
    }

    /** A run of the stylesheet: its principal result as {@code want} asks. */
    private <R> R transform(Input input, Want<R> want, Bindings bindings) {
        Run run = start();
        try {
            if (want.kind() == Want.Kind.SERIALIZED && sheet.streams()) {
                // the principal result goes to the stream as it is made: no tree of it is held
                Serializer s = Serializer.open(sheet::output, want.out(), want.maxBytes(), run);
                execute(run, input, bindings, null, true, s);
                Serializer.Written w = s.close();
                @SuppressWarnings("unchecked")
                R out = (R) new Serialized(w.bytes(), w.mediaType());
                return out;
            }
            Sheet.Result r = execute(run, input, bindings, null, want.kind() == Want.Kind.SERIALIZED, null);
            SequenceIterator it = r.principal().iterate();
            Object result = switch (want.kind()) {
                case TRUTH -> Values.ebv(it, -1);
                case STRINGS -> strings(it, want.max());
                case SERIALIZED -> {
                    Serializer.Written w = Serializer.write(it, sheet.output(r.principal()), want.out(), want.maxBytes(), run);
                    yield new Serialized(w.bytes(), w.mediaType());
                }
                case PARTS -> parts(run, it, want);
            };
            @SuppressWarnings("unchecked")
            R out = (R) result;
            return out;
        } catch (Exception e) {
            throw error(e);
        } catch (StackOverflowError e) {
            throw stack();
        }
    }

    /**
     * Runs the stylesheet in {@code run} on {@code input} with {@code bindings}: by default the input's document node is
     * both the global context item and the initial match selection, and with neither an initial template, mode, function
     * nor input, the template {@code xsl:initial-template} is called.
     */
    Sheet.Result execute(Run run, Input input, Bindings b) { return execute(run, input, b, null, false, null); }

    /**
     * As {@link #execute(Run, Input, Bindings)}, the initial match selection, when {@code inputSelect} is not null, the
     * value of that expression with the input's document node its context item, and the global context item its first
     * item, absent when it is empty. With {@code stream}, the principal result goes to it as it is made.
     */
    Sheet.Result execute(Run run, Input input, Bindings b, String inputSelect, boolean serialize, Serializer stream) {
        if (!b.collections().isEmpty()) throw new UnsupportedOperationException("collections are not read yet");
        if (b.secondaryResults() != null) throw new UnsupportedOperationException("secondary results are not written yet");
        Env base = env(run);
        Item doc = input.isAbsent() ? null : NodeItem.of(sheet.source(input.tree(engine.xml(), run), run, engine.xml()), 0);
        Map<dev.rail8.xslt.xdm.QName, Sequence> params = values(b.params(), run, base);
        Map<dev.rail8.xslt.xdm.QName, Sequence> templateParams = values(b.templateParams(), run, base);
        Map<dev.rail8.xslt.xdm.QName, Sequence> tunnelParams = values(b.tunnelParams(), run, base);
        dev.rail8.xslt.xdm.QName template = b.initialTemplate() == null ? null : eqName(b.initialTemplate());
        dev.rail8.xslt.xdm.QName function = b.initialFunction() == null ? null : eqName(b.initialFunction());
        String m = b.initialMode();
        dev.rail8.xslt.xdm.QName mode = m == null || m.equals("#default") ? null : m.equals("#unnamed") ? Sheet.UNNAMED_MODE : eqName(m);
        List<Sequence> args = new ArrayList<>();
        for (String a : b.functionArgs()) args.add(evaluate("argument", a, run, base));
        Sequence selection = inputSelect != null ? evaluate("selection", inputSelect, run, base, doc)
                : b.initialMatchSelection() != null ? evaluate("selection", b.initialMatchSelection(), run, base) : doc;
        Item global = inputSelect == null ? doc : selection.count() == 0 ? null : selection.itemAt(0);
        if (b.globalContextItem() != null) {
            Sequence g = evaluate("global-context-item", b.globalContextItem(), run, base);
            global = g.count() == 0 ? null : g.itemAt(0);
        }
        if (template == null && function == null && selection == null && mode == null) template = Sheet.INITIAL_TEMPLATE;
        Sheet.Start start = new Sheet.Start(template, mode, function, args, selection, global, params, templateParams, tunnelParams,
                serialize, stream);
        return sheet.run(run, base, start, engine.host().diagnostics());
    }

    private Map<dev.rail8.xslt.xdm.QName, Sequence> values(Map<String, String> bound, Run run, Env env) {
        Map<dev.rail8.xslt.xdm.QName, Sequence> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, String> p : bound.entrySet()) out.put(eqName(p.getKey()), evaluate(p.getKey(), p.getValue(), run, env));
        return out;
    }

    /** The stylesheet, or null for an XPath program. */
    Sheet sheet() { return sheet; }

    /** Whether a run for {@code kind} with {@code bindings} can take the streaming path: none can yet. */
    public boolean streamable(Want.Kind kind, Bindings bindings) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(bindings, "bindings");
        return false;
    }

    /** A run that starts now, under the program's limits. */
    Run start() {
        return new Run(engine.host().clock(), limits.fuel(), limits.deadline().toNanos(), limits.frames(),
                limits.builtBytes(), limits.ioStall().toNanos(), computed);
    }

    /**
     * The context of a run on {@code input} with {@code bindings}, every binding evaluated, and the external variables
     * named in {@code values} bound to what each gives in the run.
     */
    Ctx context(Run run, Input input, Bindings bindings, Map<dev.rail8.xslt.xdm.QName, Function<Run, Sequence>> values) {
        Env env = env(run, bindings, values);
        Item item = input.isAbsent() ? null : NodeItem.of(input.tree(engine.xml(), run), 0);
        return compiled.context(run, env, item);
    }

    /** The value of a run, held: what the W3C runner's assertions read. Errors as {@link #run}. */
    Sequence value(Input input, Bindings bindings, Map<dev.rail8.xslt.xdm.QName, Function<Run, Sequence>> values) {
        Run run = start();
        try {
            Ctx c = context(run, input, bindings, values);
            return c.hold(compiled.eval(c));
        } catch (Exception e) {
            throw error(e);
        } catch (StackOverflowError e) {
            throw stack();
        }
    }

    /** The value of a run with {@code item} its context item, held: what the W3C runner's assertions read. */
    Sequence value(Item item, Map<dev.rail8.xslt.xdm.QName, Function<Run, Sequence>> values) {
        Run run = start();
        try {
            Ctx c = compiled.context(run, env(run, Bindings.none(), values), item);
            return c.hold(compiled.iterate(c));
        } catch (Exception e) {
            throw error(e);
        } catch (StackOverflowError e) {
            throw stack();
        }
    }

    /** The engine that compiled the program. */
    Engine engine() { return engine; }

    /** The environment of a run with no global variables: its current dateTime and implicit zone. */
    private Env env(Run run) {
        Instant now = run.started();
        int zone = engine.host().implicitZone().getRules().getOffset(now).getTotalSeconds() / 60;
        if (Math.abs(zone) > 14 * 60) {
            throw XdmError.of("FODT0003", "the implicit timezone " + engine.host().implicitZone() + " is " + zone / 60 + " hours from UTC"
                    + " at " + now + ", beyond the 14 hours a timezone may be");
        }
        LocalDateTime t = LocalDateTime.ofInstant(now, ZoneOffset.ofTotalSeconds(zone * 60));
        DateTimeValue current = DateTimeValue.of(BuiltInType.DATE_TIME_STAMP, t.getYear(), t.getMonthValue(), t.getDayOfMonth(),
                t.getHour(), t.getMinute(), t.getSecond(), t.getNano(), zone);
        return new Env(new Sequence[0], current, zone, null, engine.xml());
    }

    private Env env(Run run, Bindings bindings, Map<dev.rail8.xslt.xdm.QName, Function<Run, Sequence>> raw) {
        Env bare = env(run);
        DateTimeValue current = bare.now();
        int zone = bare.implicitZone();
        List<dev.rail8.xslt.xdm.QName> globals = compiled.globals();
        Sequence[] values = new Sequence[globals.size()];
        for (Map.Entry<String, String> p : bindings.params().entrySet()) {
            int i = globals.indexOf(eqName(p.getKey()));
            if (i >= 0) values[i] = evaluate(p.getKey(), p.getValue(), run, bare);
        }
        for (var v : raw.entrySet()) {
            int i = globals.indexOf(v.getKey());
            if (i >= 0) values[i] = v.getValue().apply(run);
        }
        return new Env(values, current, zone, null, engine.xml());
    }

    /**
     * The value of the expression bound to {@code name}, compiled and evaluated in {@code run} with no focus. An error in
     * it, static or dynamic, is placed in that expression, the module {@code binding:} and the name.
     */
    private Sequence evaluate(String name, String expression, Run run, Env env) { return evaluate(name, expression, run, env, null); }

    private Sequence evaluate(String name, String expression, Run run, Env env, Item item) {
        try {
            StaticContext context = StaticContext.xpath(Map.of());
            Compiled value = Compiled.xpath(XPathParser.parse(expression, context), expression, context, List.of(),
                    engine.xml().names(), engine.xml(), engine.regexLimits(), () -> run, run::check);
            Ctx c = value.context(run, env, item);
            return c.hold(value.iterate(c));
        } catch (XdmError x) {
            throw error(x, "binding:" + name, expression);
        }
    }

    /** {@code Q{uri}local}, or a local name in no namespace. */
    static dev.rail8.xslt.xdm.QName eqName(String s) {
        if (s.startsWith("Q{")) {
            int close = s.indexOf('}');
            if (close < 0) throw new IllegalArgumentException("not an EQName: " + s);
            return dev.rail8.xslt.xdm.QName.of(s.substring(2, close), s.substring(close + 1));
        }
        return dev.rail8.xslt.xdm.QName.of("", s);
    }

    /** The string values of the first {@code max} + 1 items. */
    private static List<String> strings(SequenceIterator it, int max) {
        List<String> out = new ArrayList<>();
        for (Item i; out.size() <= max && (i = it.next()) != null; ) out.add(Values.string(i, -1));
        return out;
    }

    /** The output parameters of the program: the xml method without an XML declaration. */
    static final Params OUTPUT = Params.DEFAULTS.with("omit-xml-declaration", true);

    /** The result serialized to the wanted stream. */
    private static Serialized serialized(Run run, SequenceIterator it, Want<?> want) {
        Serializer.Written w = Serializer.write(it, OUTPUT, want.out(), want.maxBytes(), run);
        return new Serialized(w.bytes(), w.mediaType());
    }

    /** Each item, a node, serialized to a stream of its own; the number of parts. */
    private static Integer parts(Run run, SequenceIterator it, Want<?> want) {
        int n = 0;
        for (Item i; (i = it.next()) != null; n++) {
            if (!(i instanceof NodeItem node)) throw XdmError.of("XPTY0004", "a part is not a node");
            if (n == want.max()) throw new Limit("LIMIT-PARTS", "the result has more than " + want.max() + " parts");
            Serializer.write(node.iterate(), OUTPUT, want.part().apply(n), want.maxBytes(), run);
        }
        return n;
    }

    /** The public error for what ended a run; an exception of no kind of the run's own as it is. */
    RuntimeException error(Exception e) {
        return switch (e) {
            case XdmError x -> sheet != null ? error(x, sheet.where(x.offset())) : error(x, Where.EXPRESSION, text);
            case Limit l when l.code().equals("INTERNAL") ->
                    new RunError(RunError.Kind.INTERNAL, Engine.engineCode("INTERNAL"), null, l.getMessage(), null);
            case Limit l -> limit(l.code(), l.getMessage());
            case RegexLimit r -> limit("LIMIT-REGEX", "a regular expression reached its limit");
            case ParseError p -> new RunError(RunError.Kind.INPUT, Engine.engineCode("INPUT"), null, p.getMessage(), p.detail());
            case IOException io -> io(io);
            case UncheckedIOException u -> io(u.getCause());
            case OutputFailed o -> new UncheckedIOException(o.getMessage(), o.cause());
            case RuntimeException r -> r;
            default -> new IllegalStateException(e);
        };
    }

    /** The error {@code x} raised in {@code source}, the text of {@code module}. */
    private static RunError error(XdmError x, String module, String source) {
        return error(x, x.offset() < 0 ? null : Engine.where(module, source, x.offset()));
    }

    /** The error {@code x}, raised at {@code where}. */
    private static RunError error(XdmError x, Where where) {
        String local = x.code().local();
        RunError.Kind kind = local.startsWith("XPTY") || local.startsWith("XTTE")
                ? RunError.Kind.TYPE : RunError.Kind.DYNAMIC;
        String sort = local.startsWith("XPST") ? "static" : kind == RunError.Kind.TYPE ? "type" : "dynamic";
        return new RunError(kind, new QName(x.code().uri(), local), where, "a " + sort + " error", x.getMessage());
    }

    /** The run's thread ran out of stack before the limit of frames: the run ends as at that limit. */
    static RunError stack() {
        return limit("LIMIT-FRAMES", "the calls nest deeper than the thread's stack allows");
    }

    private static RunError limit(String code, String message) {
        return new RunError(RunError.Kind.LIMIT, Engine.engineCode(code), null, message, null);
    }

    /** A failed read of the input: its stream stalled (LIMIT-IO), the run was cancelled, or the stream failed. */
    static RunError io(IOException e) {
        if (Thread.currentThread().isInterrupted()) return limit("CANCELLED", "the run was cancelled");
        if (e instanceof InterruptedIOException) return limit("LIMIT-IO", "a read of the input blocked longer than its limit");
        return new RunError(RunError.Kind.INPUT, Engine.engineCode("INPUT"), null, "the input could not be read", null);
    }
}
