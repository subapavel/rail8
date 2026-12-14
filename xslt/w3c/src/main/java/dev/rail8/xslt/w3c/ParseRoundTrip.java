package dev.rail8.xslt.w3c;

import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xpath.Ast;
import dev.rail8.xslt.xpath.StaticContext;
import dev.rail8.xslt.xpath.XPathParser;
import org.w3c.dom.Element;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * The QT3 parse round-trip: every applicable QT3 case's expression is parsed, printed as text and parsed again, and the
 * two syntax trees must be equal, offsets aside. A case whose only expected outcome is XPST0003 must fail to parse with
 * XPST0003; a case that allows an error may raise one of its listed codes instead. Prints the counts and every
 * failing case, and exits with 1 when any fails.
 */
public final class ParseRoundTrip {

    private ParseRoundTrip() { }

    /** {@code args}: the root of the QT3 suite. */
    public static void main(String[] args) throws Exception {
        Catalog catalog = Catalog.read(Suite.QT3, Path.of(args[0]));
        int[] counts = new int[4];
        List<String> failures = new ArrayList<>();
        Thread worker = Thread.ofPlatform().stackSize(64L << 20).unstarted(() -> {
            for (Catalog.Case c : catalog.cases()) {
                String failure = check(c, counts);
                if (failure != null) failures.add(c.id() + "\t" + failure);
            }
        });
        worker.start();
        worker.join();
        System.out.printf("parse round-trip: %d parsed and printed back, %d raised an error the case allows, %d not applicable or not set up, %d failed%n",
                counts[0], counts[1], counts[2], failures.size());
        for (String f : failures) System.out.println("FAIL " + f);
        if (!failures.isEmpty()) System.exit(1);
    }

    /** Checks one case; null when it passes, which {@code counts} records: round-tripped, raised, not applicable. */
    static String check(Catalog.Case c, int[] counts) {
        if (!(Profile.applies(c.suite(), Profile.dependencies(c)) instanceof Profile.Applies.Yes)) {
            counts[2]++;
            return null;
        }
        String text;
        StaticContext context;
        try {
            text = EngineCandidate.expression(c);
            context = StaticContext.xpath(EngineCandidate.namespaces(c));
        } catch (Candidate.NotRun e) {
            counts[2]++;
            return null;
        }
        Element result = Catalog.child(c.element(), "result").orElse(null);
        Set<String> codes = new TreeSet<>();
        boolean value = result == null || expectations(result, codes);
        Ast first;
        try {
            first = XPathParser.parse(text, context);
        } catch (XdmError e) {
            String code = e.code().local();
            if (codes.contains(code) || codes.contains("*")) {
                counts[1]++;
                return null;
            }
            return "raised " + code + " (" + e.getMessage() + ") where " + (codes.isEmpty() ? "a result" : codes) + " was expected";
        }
        if (!value && codes.equals(Set.of("XPST0003"))) return "parsed, where only XPST0003 was expected";
        String printed = AstText.of(first);
        Ast second;
        try {
            second = XPathParser.parse(printed, context);
        } catch (XdmError e) {
            return "the print does not parse: " + e.code().local() + " " + e.getMessage() + ": " + printed;
        }
        if (!same(first, second)) return "the print parses to another tree: " + printed;
        counts[0]++;
        return null;
    }

    /**
     * Collects the error codes {@code result} allows into {@code codes}; true when it also allows a value or an error that
     * is not static. A parser may raise a dynamic error that an expression is bound to raise.
     */
    private static boolean expectations(Element result, Set<String> codes) {
        boolean value = false;
        for (Element a : Catalog.children(result)) {
            switch (a.getLocalName()) {
                case "error" -> {
                    String code = a.getAttribute("code");
                    codes.add(code);
                    if (!code.startsWith("XPST") && !code.startsWith("XQST") && !code.equals("*")) value = true;
                }
                case "any-of" -> value |= expectations(a, codes);
                default -> value = true;
            }
        }
        return value;
    }

    /** Whether two parts of syntax trees are equal: their offsets aside, atomic values by type and canonical text. */
    static boolean same(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null || a.getClass() != b.getClass()) return false;
        if (a instanceof AtomicValue x) return x.type() == ((AtomicValue) b).type() && x.stringValue().equals(((AtomicValue) b).stringValue());
        if (a instanceof List<?> x) {
            List<?> y = (List<?>) b;
            if (x.size() != y.size()) return false;
            for (int i = 0; i < x.size(); i++) if (!same(x.get(i), y.get(i))) return false;
            return true;
        }
        if (!a.getClass().isRecord()) return a.equals(b);
        for (RecordComponent rc : a.getClass().getRecordComponents()) {
            if (rc.getName().equals("at")) continue;
            try {
                if (!same(rc.getAccessor().invoke(a), rc.getAccessor().invoke(b))) return false;
            } catch (IllegalAccessException | InvocationTargetException e) {
                throw new IllegalStateException(e);
            }
        }
        return true;
    }
}
