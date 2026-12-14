/**
 * The engine's regular expressions: the dialects of XPath 3.1 and of XSD 1.0 and 1.1, compiled into a backtracking VM, an
 * expanded program that a linear matcher runs over all paths at once, and automata built ahead for patterns without
 * back-references. Every matcher gives the same answer; every loop is bounded, and the work is charged to the caller's
 * {@link dev.rail8.xslt.regex.Meter}. The package reads only the JDK and does not use {@code java.util.regex}.
 */
package dev.rail8.xslt.regex;
