package dev.rail8.xslt.w3c;

import dev.rail8.xslt.w3c.Candidate.Outcome;
import dev.rail8.xslt.w3c.Candidate.Result;
import org.w3c.dom.Element;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Checks an outcome against a case's {@code result} element, the same way for every candidate. Each assertion the suites
 * use becomes a question to the candidate's {@link Result}: most as an XPath expression over {@code $result}, so the
 * candidate's own XPath decides them, as the suites' guides describe. An error case passes on any code its
 * {@code error} elements permit, {@code *} on any code.
 */
public final class Verdicts {

    /** A verdict on one case and what decided it. */
    public record Checked(Verdict verdict, String detail) { }

    /** The namespace of the XSLT 3.0 suite's catalog. */
    private static final String XSLT_CATALOG = "http://www.w3.org/2012/10/xslt-test-catalog";

    private Verdicts() { }

    /**
     * The verdict on {@code outcome} for the expected {@code result} element, whose files resolve against {@code base}.
     * When {@code serialized} is true the case serializes its result, and an error the serialization raises is an error
     * the case may expect.
     */
    public static Checked check(Element result, Outcome outcome, Path base, boolean serialized) throws Candidate.NotRun {
        Element assertion = Catalog.children(result).stream().findFirst()
                .orElseThrow(() -> new Candidate.NotRun("the result element holds no assertion"));
        if (outcome instanceof Outcome.Incapable i) return new Checked(Verdict.FAIL, "incapable: " + i.what());
        Optional<String> wrong = wrong(assertion, outcome, base, serialized);
        return wrong.isEmpty() ? new Checked(Verdict.PASS, "") : new Checked(Verdict.FAIL, wrong.get());
    }

    /**
     * The verdict on an XSD case's {@code outcome}: the case's {@code expected} validity for an XSD 1.1 processor, its
     * unversioned one when it has none for 1.1. An indeterminate validity takes either answer.
     */
    public static Checked xsd(Element test, Outcome outcome) throws Candidate.NotRun {
        Element expected = null;
        for (Element e : Catalog.children(test, "expected")) {
            if (e.getAttribute("version").isEmpty() ? expected == null : Profile.xsdVersion(e.getAttribute("version"))) expected = e;
        }
        if (expected == null) throw new Candidate.NotRun("no expected validity for an XSD 1.1 processor");
        String validity = expected.getAttribute("validity");
        return switch (outcome) {
            case Outcome.Incapable i -> new Checked(Verdict.FAIL, "incapable: " + i.what());
            case Outcome.Raised r -> new Checked(Verdict.FAIL, "raised " + r.code() + ": " + oneLine(r.message()));
            case Result r -> new Checked(Verdict.FAIL, "a result where a validity was expected");
            case Outcome.Validity v -> switch (validity) {
                case "indeterminate" -> new Checked(Verdict.PASS, "");
                case "valid", "invalid" -> v.valid() == validity.equals("valid") ? new Checked(Verdict.PASS, "")
                        : new Checked(Verdict.FAIL, "expected " + validity + ", got " + (v.valid() ? "valid" : "invalid: " + oneLine(v.why())));
                default -> throw new Candidate.NotRun("the runner does not check validity " + validity);
            };
        };
    }

    /** Empty when {@code outcome} meets {@code a}; else what was wrong. */
    static Optional<String> wrong(Element a, Outcome outcome, Path base, boolean serialized) throws Candidate.NotRun {
        String name = a.getLocalName();
        switch (name) {
            case "any-of" -> {
                String last = "any-of holds no assertion";
                for (Element e : Catalog.children(a)) {
                    Optional<String> w = wrong(e, outcome, base, serialized);
                    if (w.isEmpty()) return w;
                    last = w.get();
                }
                return Optional.of("none of any-of: " + last);
            }
            case "all-of" -> {
                for (Element e : Catalog.children(a)) {
                    Optional<String> w = wrong(e, outcome, base, serialized);
                    if (w.isPresent()) return w;
                }
                return Optional.empty();
            }
            case "not" -> {
                Element inner = Catalog.children(a).getFirst();
                return wrong(inner, outcome, base, serialized).isPresent() ? Optional.empty() : Optional.of("not: " + inner.getLocalName() + " held");
            }
            case "error" -> {
                String code = a.getAttribute("code");
                String raised = outcome instanceof Outcome.Raised r ? r.code()
                        : serialized && outcome instanceof Result r ? r.serialized().errorCode() : null;
                if (raised == null) return Optional.of("expected error " + code + ", got a result");
                return code.equals("*") || sameCode(code, raised) ? Optional.empty()
                        : Optional.of("expected error " + code + ", got " + raised);
            }
            default -> { }
        }
        if (outcome instanceof Outcome.Validity) return Optional.of("a validity where a result was expected");
        if (!(outcome instanceof Result r)) {
            Outcome.Raised raised = (Outcome.Raised) outcome;
            return Optional.of("raised " + raised.code() + ": " + oneLine(raised.message()));
        }
        Map<String, String> ns = Catalog.namespaces(a);
        String text = a.getTextContent();
        return switch (name) {
            case "assert" -> holds(r, text, ns, Map.of(), "assert " + text);
            case "assert-true" -> holds(r, "$result instance of xs:boolean and $result", ns, Map.of(), "assert-true");
            case "assert-false" -> holds(r, "$result instance of xs:boolean and not($result)", ns, Map.of(), "assert-false");
            case "assert-empty" -> holds(r, "empty($result)", ns, Map.of(), "assert-empty");
            case "assert-count" -> holds(r, "count($result) eq " + text.trim(), ns, Map.of(), "assert-count " + text.trim());
            case "assert-type" -> holds(r, "$result instance of " + text, ns, Map.of(), "assert-type " + text);
            case "assert-eq" -> holds(r, "deep-equal($result, (" + text + "))", ns, Map.of(), "assert-eq " + text);
            case "assert-deep-eq" -> holds(r, "deep-equal($result, (" + text + "))", ns, Map.of(), "assert-deep-eq " + text);
            case "assert-permutation" -> holds(r, "let $e := (" + text + ") return count($result) eq count($e)"
                    + " and (every $i in $result satisfies some $j in $e satisfies deep-equal($i, $j))"
                    + " and (every $j in $e satisfies some $i in $result satisfies deep-equal($i, $j))", ns, Map.of(), "assert-permutation " + text);
            case "assert-string-value" -> {
                // the XSLT catalog normalizes by default, the QT3 catalog does not
                String given = a.getAttribute("normalize-space");
                boolean normalize = given.isEmpty() ? XSLT_CATALOG.equals(a.getNamespaceURI()) : given.equals("true") || given.equals("1");
                String actual = "string-join(for $i in $result return string($i), ' ')";
                yield normalize ? holds(r, "normalize-space(" + actual + ") eq normalize-space($expected)", ns, Map.of("expected", text), "assert-string-value")
                        : holds(r, actual + " eq $expected", ns, Map.of("expected", text), "assert-string-value");
            }
            case "assert-xml" -> {
                String xml = a.hasAttribute("file") ? read(base.resolveSibling(a.getAttribute("file"))) : text;
                yield r.isXml(xml) ? Optional.empty() : Optional.of("assert-xml");
            }
            case "serialization-matches" -> {
                Candidate.Serialized s = r.serialized();
                if (s.errorCode() != null) yield Optional.of("serialization raised " + s.errorCode());
                String pattern = a.hasAttribute("file") ? read(base.resolveSibling(a.getAttribute("file"))) : text;
                yield holds(r, "matches($serialized, $pattern, $flags)", ns,
                        Map.of("serialized", s.text(), "pattern", pattern, "flags", a.getAttribute("flags")), "serialization-matches");
            }
            case "assert-serialization" -> {
                Candidate.Serialized s = r.serialized();
                if (s.errorCode() != null) yield Optional.of("serialization raised " + s.errorCode());
                String expected = a.hasAttribute("file") ? read(base.resolveSibling(a.getAttribute("file"))) : text;
                boolean normalize = "true".equals(a.getAttribute("normalize-space"));
                boolean same = normalize ? normalize(s.text()).equals(normalize(expected)) : s.text().equals(expected);
                yield same ? Optional.empty() : Optional.of("assert-serialization");
            }
            case "assert-serialization-error" -> {
                Candidate.Serialized s = r.serialized();
                String code = a.getAttribute("code");
                yield s.errorCode() != null && (code.equals("*") || sameCode(code, s.errorCode())) ? Optional.empty()
                        : Optional.of("expected serialization error " + code + ", got " + (s.errorCode() == null ? "none" : s.errorCode()));
            }
            case "assert-result-document" -> {
                Optional<Result> secondary = r.secondary(a.getAttribute("uri"));
                if (secondary.isEmpty()) yield Optional.of("no result document " + a.getAttribute("uri"));
                yield allOf(Catalog.children(a), secondary.get(), base, "result document " + a.getAttribute("uri"));
            }
            case "assert-message" -> {
                List<Result> messages = r.messages();
                String last = "no message";
                for (Result m : messages) {
                    Optional<String> w = allOf(Catalog.children(a), m, base, "message");
                    if (w.isEmpty()) yield w;
                    last = w.get();
                }
                yield Optional.of(last);
            }
            case "assert-posture-and-sweep" -> Optional.of("assert-posture-and-sweep: the candidate reports no posture or sweep");
            default -> throw new Candidate.NotRun("the runner does not check " + name);
        };
    }

    private static Optional<String> allOf(List<Element> assertions, Result r, Path base, String where) throws Candidate.NotRun {
        for (Element e : assertions) {
            Optional<String> w = wrong(e, r, base, false);
            if (w.isPresent()) return Optional.of(where + ": " + w.get());
        }
        return Optional.empty();
    }

    private static Optional<String> holds(Result r, String xpath, Map<String, String> ns, Map<String, String> strings, String what) {
        return r.holds(xpath, ns, strings) ? Optional.empty() : Optional.of(oneLine(what));
    }

    /** Whether the expected code (a local name, or an EQName) names the same error as the code raised. */
    static boolean sameCode(String expected, String raised) {
        return local(expected).equals(local(raised));
    }

    private static String local(String code) {
        int brace = code.lastIndexOf('}');
        if (brace >= 0) return code.substring(brace + 1);
        int colon = code.lastIndexOf(':');
        return colon >= 0 ? code.substring(colon + 1) : code;
    }

    private static String normalize(String s) { return s.strip().replaceAll("\\s+", " "); }

    static String oneLine(String s) {
        String one = s == null ? "" : s.replaceAll("\\s+", " ").strip();
        return one.length() > 200 ? one.substring(0, 200) + "…" : one;
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
