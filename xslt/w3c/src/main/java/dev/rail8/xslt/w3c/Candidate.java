package dev.rail8.xslt.w3c;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A processor the runner measures: it runs a case and answers the questions the case's expected result asks of what it
 * produced. The engine is one candidate; Saxon-HE, the baseline, is another, in the test tree only.
 */
public interface Candidate {

    /** The name the report's header line carries. */
    String name();

    /** Runs a QT3 case's expression in its environment. */
    Outcome xpath(Catalog.Case c) throws NotRun;

    /** Runs an XSLT 3.0 case's transformation in its environment. */
    Outcome xslt(Catalog.Case c) throws NotRun;

    /**
     * Runs an XSD case: a schema test answers whether its schema documents make a valid schema, an instance test whether
     * its instance is valid against the schema of its group's schema test, or against the instance's own schema hints when
     * the group has none.
     */
    Outcome xsd(Catalog.Case c) throws NotRun;

    /** The runner cannot set this case up for the candidate: the case is reported {@link Verdict#NOT_RUN}. */
    final class NotRun extends Exception {
        private static final long serialVersionUID = 1L;

        public NotRun(String why) { super(why, null, false, false); }
    }

    /** What running a case gave: a result, an error, or the candidate's own statement that it cannot do the case. */
    sealed interface Outcome permits Outcome.Raised, Outcome.Incapable, Outcome.Validity, Result {

        /** An error with its code: a QName's local part, or an EQName. */
        record Raised(String code, String message) implements Outcome { }

        /** The candidate cannot do what the case needs (Saxon-HE and schema awareness, say): a failure, never an error code. */
        record Incapable(String what) implements Outcome { }

        /** An XSD case's answer: valid or not, and what the candidate reported when it was not. */
        record Validity(boolean valid, String why) implements Outcome { }
    }

    /** A successful run's result, asked by the assertions. */
    non-sealed interface Result extends Outcome {

        /**
         * The effective boolean value of the XPath expression {@code xpath}, with {@code $result} bound to the result (and,
         * for an XSLT case, the result document as its context item), the {@code strings} bound as string variables, and
         * {@code namespaces} in scope; false when it raises an error.
         */
        boolean holds(String xpath, Map<String, String> namespaces, Map<String, String> strings);

        /** The result serialized as the case's output asks, or the error code serialization raised. */
        Serialized serialized();

        /** Whether the result is the XML {@code xml}, a sequence of nodes as text, compared as the suites ask. */
        boolean isXml(String xml);

        /** An XSLT case's secondary result written to {@code href}, resolved against the principal's output URI. */
        default Optional<Result> secondary(String href) { return Optional.empty(); }

        /** An XSLT case's messages, each as a result. */
        default List<Result> messages() { return List.of(); }
    }

    /** A serialization: its text, or the code of the error it raised. */
    record Serialized(String text, String errorCode) { }
}
