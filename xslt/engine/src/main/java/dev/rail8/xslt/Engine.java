package dev.rail8.xslt;

import dev.rail8.xslt.regex.RegexLimits;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.run.Collation;
import dev.rail8.xslt.run.Compiled;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.DecimalFormats;
import dev.rail8.xslt.run.Limit;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.xdm.Charges;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xml.XmlRuntime;
import dev.rail8.xslt.xsl.Build;
import dev.rail8.xslt.xsl.Sheet;
import dev.rail8.xslt.xsl.StaticError;
import dev.rail8.xslt.xpath.Ast;
import dev.rail8.xslt.xpath.StaticContext;
import dev.rail8.xslt.xpath.XPathParser;

import javax.xml.namespace.QName;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** Compiles sources into programs. Thread-safe; one per node. */
public final class Engine {

    static {
        Classes.initialize();
    }

    private final Host host;
    private final Limits limits;
    private final RegexLimits regexLimits;
    private final XmlRuntime xml = XmlRuntime.create();

    /** An engine for {@code host}, under {@code limits}. */
    public Engine(Host host, Limits limits) {
        this(host, limits, RegexLimits.defaults());
    }

    /** An engine for {@code host}, under {@code limits}, whose programs compile and match patterns under {@code regexLimits}. */
    Engine(Host host, Limits limits, RegexLimits regexLimits) {
        this.host = Objects.requireNonNull(host, "host");
        this.limits = Objects.requireNonNull(limits, "limits");
        this.regexLimits = Objects.requireNonNull(regexLimits, "regexLimits");
    }

    /**
     * The program of {@code source}. A static error in it, or a compile limit it reaches, is a {@link BuildError} that
     * says where; so is an interrupt of the compiling thread, as {@code CANCELLED}. A variable the expression does not
     * bind itself is XPST0008. Listed documents are not read yet: a source that lists one is refused with an
     * {@link UnsupportedOperationException}.
     */
    public Program compile(Source source) {
        return switch (source) {
            case XPathSource s -> compile(s, List.of());
            case StylesheetSource s -> compile(s);
        };
    }

    /** The program of a stylesheet. */
    private Program compile(StylesheetSource source) {
        if (!source.documents().names().isEmpty()) {
            throw new UnsupportedOperationException("listed documents are not read yet");
        }
        Limits lowered = limits.lower(source.options().limits());
        Where start = new Where(source.principal(), 1, 1);
        long begin = nanos();
        long budget = lowered.compileTime().toNanos();
        Runnable check = () -> {
            if (Thread.currentThread().isInterrupted()) {
                throw new BuildError(engineCode("CANCELLED"), start, "the compile was cancelled", List.of());
            }
            if (nanos() - begin > budget) {
                throw new BuildError(engineCode("LIMIT-COMPILE"), start,
                        "the compile took longer than " + budget / 1_000_000 + " ms", List.of());
            }
        };
        Regexes foldRegexes = new Regexes(regexLimits);
        Supplier<Run> folds = () -> new Run(host.clock(), lowered.fuel(),
                Math.max(0, Math.min(lowered.deadline().toNanos(), budget - (nanos() - begin))), lowered.frames(),
                lowered.builtBytes(), lowered.ioStall().toNanos(), foldRegexes);
        return Charges.within(folds.get(), () -> {
            try {
                Map<dev.rail8.xslt.xdm.QName, Sequence> statics = new LinkedHashMap<>();
                for (Map.Entry<String, String> p : source.options().staticParams().entrySet()) {
                    statics.put(Program.eqName(p.getKey()), staticValue(p.getKey(), p.getValue(), folds, start));
                }
                Sheet sheet = Build.compile(source.principal(), source.modules(), statics, source.options().assertions(), xml, folds,
                        new Regexes(regexLimits), check, lowered.sourceBytes());
                return new Program(this, sheet, lowered);
            } catch (StaticError e) {
                dev.rail8.xslt.xdm.QName code = e.code();
                throw new BuildError(new QName(code.uri(), code.local()), e.where() == null ? start : e.where(), e.getMessage(), List.of());
            } catch (XdmError e) {
                dev.rail8.xslt.xdm.QName code = e.code();
                throw new BuildError(new QName(code.uri(), code.local()), start, e.getMessage(), List.of());
            } catch (Limit l) {
                throw new BuildError(engineCode(l.code()), start, l.getMessage(), List.of());
            } catch (StackOverflowError e) {
                throw new BuildError(engineCode("LIMIT-DEPTH"), start, "the stylesheet nests deeper than the thread's stack allows", List.of());
            }
        });
    }

    /**
     * The value of the static parameter {@code name}'s {@code expression}, evaluated with no context item in a run of
     * {@code folds}, which also gives each fold in it a run of its own.
     * An error in it, static or dynamic, is placed in that expression, in the module {@code binding:} and the name, or at
     * {@code start} when it has no offset.
     */
    private Sequence staticValue(String name, String expression, Supplier<Run> folds, Where start) {
        Run run = folds.get();
        try {
            StaticContext context = StaticContext.xpath(Map.of());
            Compiled value = Compiled.xpath(XPathParser.parse(expression, context), expression, context, List.of(), xml.names(),
                    xml, regexLimits, folds, run::check);
            Ctx c = value.context(run, Compiled.buildEnv(new Sequence[0], null, xml), null);
            return Charges.within(run, () -> c.hold(value.iterate(c)));
        } catch (XdmError x) {
            dev.rail8.xslt.xdm.QName code = x.code();
            Where at = x.offset() < 0 ? start : where("binding:" + name, expression, x.offset());
            throw new BuildError(new QName(code.uri(), code.local()), at, x.getMessage(), List.of());
        }
    }

    /** The program of {@code xpath}, whose free variables may be {@code externals}, bound at each run. */
    Program compile(XPathSource xpath, List<dev.rail8.xslt.xdm.QName> externals) {
        return compile(xpath, externals, Collation.CODEPOINT, DecimalFormats.STANDARD, false);
    }

    /**
     * {@link #compile(XPathSource, List)}, with {@code collation} the default collation, {@code formats} the decimal
     * formats, and XPath 1.0 compatibility mode on when {@code compatible}.
     */
    Program compile(XPathSource xpath, List<dev.rail8.xslt.xdm.QName> externals, Collation collation, DecimalFormats formats,
                    boolean compatible) {
        if (!xpath.documents().names().isEmpty()) {
            throw new UnsupportedOperationException("listed documents are not read yet");
        }
        String text = xpath.text();
        Limits lowered = limits.lower(xpath.options().limits());
        long max = lowered.sourceBytes();
        if (utf8Length(text, max) > max) {
            throw new BuildError(engineCode("LIMIT-SOURCE"), new Where(Where.EXPRESSION, 1, 1),
                    "the source is longer than " + max + " bytes", List.of());
        }
        StaticContext context = StaticContext.xpath(xpath.namespaces()).backwardsCompatible(compatible);
        long start = nanos();
        long budget = lowered.compileTime().toNanos();
        Runnable check = () -> {
            if (Thread.currentThread().isInterrupted()) {
                throw new BuildError(engineCode("CANCELLED"), new Where(Where.EXPRESSION, 1, 1), "the compile was cancelled", List.of());
            }
            if (nanos() - start > budget) {
                throw new BuildError(engineCode("LIMIT-COMPILE"), new Where(Where.EXPRESSION, 1, 1),
                        "the compile took longer than " + budget / 1_000_000 + " ms", List.of());
            }
        };
        Regexes foldRegexes = new Regexes(regexLimits);
        Supplier<Run> folds = () -> new Run(host.clock(), lowered.fuel(),
                Math.max(0, Math.min(lowered.deadline().toNanos(), budget - (nanos() - start))), lowered.frames(),
                lowered.builtBytes(), lowered.ioStall().toNanos(), foldRegexes);
        return Charges.within(folds.get(), () -> {
            try {
                Ast ast = XPathParser.parse(text, context);
                check.run();
                Compiled compiled = Compiled.xpath(ast, text, context, collation, formats, externals, xml.names(), xml, regexLimits,
                        folds, check);
                return new Program(this, compiled, text, lowered);
            } catch (XdmError e) {
                dev.rail8.xslt.xdm.QName code = e.code();
                throw new BuildError(new QName(code.uri(), code.local()), where(text, e.offset()), e.getMessage(), List.of());
            } catch (Limit l) {
                throw new BuildError(engineCode(l.code()), new Where(Where.EXPRESSION, 1, 1), l.getMessage(), List.of());
            } catch (StackOverflowError e) {
                // the compile shares only the engine's table of names, which an overflow leaves as it was
                throw new BuildError(engineCode("LIMIT-DEPTH"), new Where(Where.EXPRESSION, 1, 1),
                        "the expression nests deeper than the thread's stack allows", List.of());
            }
        });
    }

    /** The place of {@code offset} in {@code text}: its start when the offset is not known. */
    static Where where(String text, int offset) {
        return where(Where.EXPRESSION, text, offset);
    }

    /** The place of {@code offset} in {@code text}, the text of {@code module}: its start when the offset is not known. */
    static Where where(String module, String text, int offset) {
        int[] at = XPathParser.lineAndColumn(text, Math.max(offset, 0));
        return new Where(module, at[0], at[1]);
    }

    static QName engineCode(String local) { return new QName(XmlError.ENGINE_CODES, local); }

    private long nanos() {
        Instant now = host.clock().instant();
        return now.getEpochSecond() * 1_000_000_000L + now.getNano();
    }

    /** The XML runtime of the engine: its names, and the trees it builds. */
    XmlRuntime xml() { return xml; }

    /** The limits the engine was made with. */
    Limits limits() { return limits; }

    /** The host the engine was made for. */
    Host host() { return host; }

    /** The bounds its programs compile and match patterns under. */
    RegexLimits regexLimits() { return regexLimits; }

    /** The length of {@code text} in UTF-8, counted up to just past {@code max}. */
    private static long utf8Length(String text, long max) {
        if ((long) text.length() * 3 <= max) return text.length();
        long bytes = 0;
        for (int i = 0; i < text.length() && bytes <= max; i++) {
            char c = text.charAt(i);
            if (c < 0x80) bytes++;
            else if (c < 0x800) bytes += 2;
            else if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else bytes += 3;
        }
        return bytes;
    }
}
