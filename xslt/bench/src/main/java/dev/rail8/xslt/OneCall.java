package dev.rail8.xslt;

import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.StringValue;

import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * An XPath expression of the engine, compiled once, whose variable {@code $s} is bound to a string at each call: one
 * run per call, its result held, as the W3C runner reads a run. It sits in the engine's package because a run binds
 * {@code $s} to the string itself only there; a public binding is the text of an expression, parsed at each run.
 */
public final class OneCall {

    private static final QName S = QName.of("", "s");
    private static final Engine ENGINE = new Engine(new Host(InstantSource.system(), ZoneOffset.UTC, Diagnostics.discard()),
            Limits.defaults());

    private final Program program;
    private final Map<QName, Function<Run, Sequence>> values;
    private String subject;

    /** The program of {@code expression}, whose one free variable is {@code $s}. */
    public OneCall(String expression) {
        program = ENGINE.compile((XPathSource) Source.xpath(expression, Map.of(), Files.none(), Options.defaults()), List.of(S));
        values = Map.of(S, run -> StringValue.of(subject));
    }

    /** The value of the expression with {@code $s} bound to {@code s}. */
    public Sequence call(String s) {
        subject = s;
        return program.value(Input.absent(), Bindings.none(), values);
    }

    /** The string values of the result's items, for checking that both processors give the same answer. */
    public static List<String> strings(Sequence value) {
        List<String> out = new ArrayList<>();
        SequenceIterator it = value.iterate();
        for (Item item; (item = it.next()) != null; ) out.add(((AtomicValue) item).stringValue());
        return out;
    }
}
