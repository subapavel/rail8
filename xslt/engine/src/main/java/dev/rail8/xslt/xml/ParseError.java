package dev.rail8.xslt.xml;

/**
 * Why a parse ended: input that is not well-formed or breaks a limit. It carries no stack trace and no cause. Its message
 * is a fixed sentence per reason and rule with the position, and holds no byte of the input; {@link #detail()} may quote
 * up to 64 bytes of it.
 */
public final class ParseError extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The reason, which the engine maps to its public errors. */
    public enum Reason {
        NOT_WELL_FORMED("the input is not well-formed XML"),
        ENCODING("the input's encoding is unknown, contradicts what was detected, or is malformed"),
        EXTERNAL_ENTITY("the input refers to an external entity, which is never read"),
        BYTES("the input is longer than the maximum body"),
        DEPTH("the input nests deeper than its limit"),
        ATTRIBUTES("an element has more attributes than its limit"),
        DEFAULTS("the input's DTD adds more default attributes than its bound"),
        NAME("a name is longer than its limit"),
        ENTITY("entity expansion is over its limit"),
        NAMES("the input has more distinct names than its bound"),
        TREE("the input's tree is larger than its limit"),
        TOKEN("one token of the input is larger than its limit");

        final String sentence;

        Reason(String sentence) { this.sentence = sentence; }
    }

    private final Reason reason;
    private final Rule rule;
    private final long offset;
    private final int line;
    private final int column;
    private final String detail;
    /** Whether a line and column were looked for: then −1 means they could not be counted. */
    final boolean placed;

    ParseError(Reason reason, Rule rule, long offset, int line, int column, String detail) {
        this(reason, rule, offset, line, column, detail, false);
    }

    private ParseError(Reason reason, Rule rule, long offset, int line, int column, String detail, boolean placed) {
        super(null, null, false, false);
        this.placed = placed;
        this.reason = reason;
        this.rule = rule;
        this.offset = offset;
        this.line = line;
        this.column = column;
        this.detail = detail;
    }

    /** The same error at a line and column. */
    ParseError at(int l, int c) { return new ParseError(reason, rule, offset, l, c, detail, true); }

    public Reason reason() { return reason; }

    /** For {@code NOT_WELL_FORMED}: the production or constraint broken; {@link Rule#NONE} otherwise. */
    public Rule rule() { return rule; }

    /** Where the scanner stood, in the UTF-8 form of the input. */
    public long offset() { return offset; }

    /** From 1, in characters; −1 when unknown. */
    public int line() { return line; }

    public int column() { return column; }

    /** What was found, which may quote up to 64 bytes of the input; never part of {@link #getMessage()}. */
    public String detail() { return detail; }

    @Override
    public String getMessage() {
        String what = rule == Rule.NONE ? reason.sentence : reason.sentence + ": " + rule.sentence;
        return line > 0 ? what + " at line " + line + ", column " + column + " (offset " + offset + ")"
                : what + " at offset " + offset;
    }
}
