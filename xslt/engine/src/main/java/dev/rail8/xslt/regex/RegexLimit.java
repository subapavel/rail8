package dev.rail8.xslt.regex;

import java.io.Serial;

/**
 * A bound of matching was reached. The caller maps it to a run error of kind LIMIT with the code
 * {@code Q{urn:rail8:xslt}LIMIT-REGEX}; {@link #detail()} names the bound.
 */
public final class RegexLimit extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String detail;

    RegexLimit(String detail) {
        super("regex limit: " + detail, null, false, false);
        this.detail = detail;
    }

    /** {@code "backtrack steps"} or {@code "stack"}. */
    public String detail() { return detail; }
}
