package dev.rail8.xslt;

/**
 * Where an error was found: the module, as its {@link Files} spelling, {@code "expression"} for the text of an XPath
 * source or {@code "binding:"} and the parameter's EQName for the expression a {@link Bindings} binds to it, and the line
 * and column in it, both counted from 1, the column in characters.
 */
public record Where(String module, int line, int column) {

    /** The module name of an XPath source's text. */
    public static final String EXPRESSION = "expression";

    @Override
    public String toString() { return module + ":" + line + ":" + column; }
}
