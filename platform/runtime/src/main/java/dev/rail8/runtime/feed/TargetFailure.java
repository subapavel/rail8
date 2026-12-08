package dev.rail8.runtime.feed;

import java.util.Set;

/**
 * A request ClickHouse did not carry out: a refused or broken connection, a time-out, or an answer that is not a 200 or that
 * carries an exception code.
 */
public final class TargetFailure extends RuntimeException {

    /**
     * ClickHouse's exception codes that refuse the rows themselves: text it cannot parse or a value of the wrong type. Every other
     * failure, a wrong password and a missing table included, is ClickHouse's or the connection's and is retried as it is.
     */
    static final Set<Integer> REFUSING = Set.of(
            6,     // CANNOT_PARSE_TEXT
            25,    // CANNOT_PARSE_ESCAPE_SEQUENCE
            26,    // CANNOT_PARSE_QUOTED_STRING
            27,    // CANNOT_PARSE_INPUT_ASSERTION_FAILED
            38,    // CANNOT_PARSE_DATE
            41,    // CANNOT_PARSE_DATETIME
            53,    // TYPE_MISMATCH
            70,    // CANNOT_CONVERT_TYPE
            72,    // CANNOT_PARSE_NUMBER
            117,   // INCORRECT_DATA
            130,   // CANNOT_READ_ARRAY_FROM_TEXT
            131,   // TOO_LARGE_STRING_SIZE
            321,   // VALUE_IS_OUT_OF_RANGE_OF_DATA_TYPE
            349,   // CANNOT_INSERT_NULL_IN_ORDINARY_COLUMN
            467);  // CANNOT_PARSE_BOOL

    private final int exceptionCode;

    /**
     * @param message       what failed, with ClickHouse's own message when it sent one
     * @param exceptionCode ClickHouse's {@code X-ClickHouse-Exception-Code}; 0 when it sent none
     */
    public TargetFailure(String message, int exceptionCode) {
        super(message, null, false, false);
        this.exceptionCode = exceptionCode;
    }

    /** ClickHouse's exception code; 0 when the failure carried none (a connection, a time-out). */
    public int exceptionCode() {
        return exceptionCode;
    }

    /** Whether ClickHouse refused the rows themselves (see {@link #REFUSING}): sending them again fails again. */
    public boolean refused() {
        return REFUSING.contains(exceptionCode);
    }
}
