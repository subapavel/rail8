package dev.rail8.steps.xslt;

import net.sf.saxon.trans.XPathException;

/**
 * What the module refused on the calling thread while a compilation or an evaluation of a flow's code was open: the
 * first refusal of each, which decides the build or the message whatever the processor did with it afterwards.
 *
 * <p>A scope is thread-local because the processor's configuration is shared: a compilation, a transformation and an
 * evaluation each run on one thread, and two of them at once on two threads see their own scope each. A refusal made
 * on a thread without a scope is refused all the same and recorded nowhere.
 */
final class Refusals {

    private Refusals() { }

    /** A request or a value the module refuses, each with the fixed sentence that names its kind and never its value. */
    enum Kind {
        READ("a request to read was refused"),
        COLLECTION("a request for a collection was refused"),
        ENCODING("an encoding that is not on the list was refused"),
        METHOD("an output method that is not on the list was refused"),
        PARAMETER("a serialization parameter that is not on the list was refused"),
        COLLATION("a collation that is not on the list was refused"),
        JAVA_TYPE("a type name of Java types was refused"),
        LOAD("a request to load a class or a resource was refused");

        final String sentence;

        Kind(String sentence) { this.sentence = sentence; }
    }

    /**
     * One refusal: the module it happened in, by its spelling ({@code null} in an expression and at a message), and what
     * was refused: a {@link Kind}'s sentence, or the name of a function, element or attribute that is not available.
     */
    record Refusal(String module, String what) { }

    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    /** The scope open on this thread; {@code null} when none is. */
    static Scope current() { return CURRENT.get(); }

    /**
     * Records the refusal of {@code kind} in the scope open on this thread, if any, and answers the exception the
     * refusing hook throws, whose text is the kind's sentence alone.
     */
    static XPathException refuse(Kind kind) { return refuse(kind, null); }

    /** {@link #refuse(Kind)} in {@code module}, a spelling ({@code null}: the module the scope is in). */
    static XPathException refuse(Kind kind, String module) {
        record(module, kind.sentence);
        return new XPathException(kind.sentence);
    }

    /** Records that {@code module} (a spelling, or {@code null} when unknown) uses {@code what}, which is not available. */
    static void unavailable(String module, String what) { record(module, "uses " + what + ", which is not available"); }

    /**
     * Records that {@code module} uses {@code what}, which is not available, as found in its text rather than where the
     * processor binds it: this decides only when the scope records nothing else.
     */
    static void unavailableInText(String module, String what) {
        Scope scope = CURRENT.get();
        if (scope != null) scope.recordInText(new Refusal(scope.module(module), "uses " + what + ", which is not available"));
    }

    /** Records {@code what} happened in {@code module} (a spelling, or {@code null} when unknown) in the scope open on this thread, if any. */
    static void record(String module, String what) {
        Scope scope = CURRENT.get();
        if (scope != null) scope.record(new Refusal(scope.module(module), what));
    }

    /** A compilation's or an evaluation's record of refusals on one thread, open until closed. */
    abstract static class Scope implements AutoCloseable {

        private Refusal first;
        private Refusal inText;
        private final Scope outer;

        Scope() {
            outer = CURRENT.get();
            CURRENT.set(this);
        }

        /** The first refusal recorded, or else the first found in a module's text; {@code null} while none is. */
        final Refusal first() { return first != null ? first : inText; }

        final void record(Refusal refusal) {
            if (first == null) first = refusal;
        }

        final void recordInText(Refusal refusal) {
            if (inText == null) inText = refusal;
        }

        /** The module a refusal is placed in, given the one its caller names ({@code null}: none). */
        abstract String module(String named);

        @Override
        public void close() {
            if (outer == null) CURRENT.remove();
            else CURRENT.set(outer);
        }
    }

    /**
     * The parse of a message's body, also inside an evaluation: what it refuses makes the body malformed, as its failure
     * says, and is not the flow's code's refusal.
     */
    static final class Body extends Scope {
        @Override String module(String named) { return null; }
    }

    /** An evaluation of a flow's code for one message: a transformation, or an expression. */
    static final class Run extends Scope {
        @Override String module(String named) { return null; }
    }
}
