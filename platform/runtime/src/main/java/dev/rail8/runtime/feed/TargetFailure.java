package dev.rail8.runtime.feed;

/**
 * A request ClickHouse did not carry out: a refused or broken connection, a time-out, or an answer that is not a 200 or that
 * carries an exception code.
 */
public final class TargetFailure extends RuntimeException {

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
}
