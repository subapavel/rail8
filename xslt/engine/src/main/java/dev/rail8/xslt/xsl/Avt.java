package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.StringValue;

import java.util.ArrayList;
import java.util.List;

/**
 * An attribute or text value template compiled: fixed text and expressions, alternating; its value is one string, each
 * expression's value made simple content with a space between items (only the first item with XSLT 1.0 behaviour).
 */
final class Avt extends Code {

    /** The fixed parts: one more than the expressions. */
    final String[] fixed;
    final Code[] exprs;
    /** XSLT 1.0 behaviour in an attribute value template: an expression gives the string of its first item only. */
    final boolean firstOnly;

    Avt(int at, String[] fixed, Code[] exprs, boolean firstOnly) {
        super(at);
        this.fixed = fixed;
        this.exprs = exprs;
        this.firstOnly = firstOnly;
    }

    /** A template with no expression. */
    static Avt constant(int at, String text) { return new Avt(at, new String[] {text}, new Code[0], false); }

    boolean isConstant() { return exprs.length == 0; }

    String value(Ctx c) {
        if (exprs.length == 0) return fixed[0];
        StringBuilder b = new StringBuilder(fixed[0]);
        for (int i = 0; i < exprs.length; i++) {
            b.append(firstOnly ? Inst.joined(exprs[i].iterate(c), " ", true, exprs[i].at)
                    : Inst.simple(exprs[i].iterate(c), " ", exprs[i].at));
            b.append(fixed[i + 1]);
        }
        return b.toString();
    }

    @Override public Sequence eval(Ctx c) { return StringValue.of(value(c)); }

    /** Whether the expression {@code text} is only whitespace and comments: an empty sequence. */
    static boolean blank(String text) {
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '(' && i + 1 < text.length() && text.charAt(i + 1) == ':') {
                depth++;
                i++;
            } else if (depth > 0 && ch == ':' && i + 1 < text.length() && text.charAt(i + 1) == ')') {
                depth--;
                i++;
            } else if (depth == 0 && ch != ' ' && ch != '\t' && ch != '\n' && ch != '\r') {
                return false;
            }
        }
        return depth == 0;
    }

    /** The string {@code code} gives: an attribute value template's value, or the string of an expression's one item. */
    static String string(Code code, Ctx c) {
        if (code instanceof Avt a) return a.value(c);
        Item i = code.one(c);
        return i == null ? "" : Values.string(i, code.at);
    }

    /** A part of a template's text: fixed text, or the text of an expression and its offset in the template. */
    record Part(String text, boolean expression, int offset) { }

    /**
     * The parts of {@code text}, an attribute value template: {@code {{} and {@code }}} stand for braces, and each
     * expression ends at the {@code }} that closes it, braces in its string literals and comments not counted. A brace
     * that is not closed, or a lone {@code }}, is XTSE0350.
     */
    static List<Part> parse(String text) {
        List<Part> parts = new ArrayList<>();
        StringBuilder lit = new StringBuilder();
        int n = text.length();
        int i = 0;
        while (i < n) {
            char ch = text.charAt(i);
            if (ch == '{') {
                if (i + 1 < n && text.charAt(i + 1) == '{') {
                    lit.append('{');
                    i += 2;
                    continue;
                }
                int end = close(text, i + 1);
                if (end < 0) throw new StaticError("XTSE0350", "an attribute value template has a '{' that is not closed", i);
                parts.add(new Part(lit.toString(), false, -1));
                lit.setLength(0);
                parts.add(new Part(text.substring(i + 1, end), true, i + 1));
                i = end + 1;
            } else if (ch == '}') {
                if (i + 1 < n && text.charAt(i + 1) == '}') {
                    lit.append('}');
                    i += 2;
                    continue;
                }
                throw new StaticError("XTSE0370", "an attribute value template has a '}' that closes nothing", i);
            } else {
                lit.append(ch);
                i++;
            }
        }
        parts.add(new Part(lit.toString(), false, -1));
        return parts;
    }

    /** The index of the {@code }} that ends the expression starting at {@code from}, or −1. */
    private static int close(String text, int from) {
        int depth = 0;
        int n = text.length();
        for (int i = from; i < n; i++) {
            char ch = text.charAt(i);
            if (ch == '"' || ch == '\'') {
                int j = i + 1;
                while (true) {
                    if (j >= n) return -1;
                    if (text.charAt(j) == ch) {
                        if (j + 1 < n && text.charAt(j + 1) == ch) {
                            j += 2;
                            continue;
                        }
                        break;
                    }
                    j++;
                }
                i = j;
            } else if (ch == '(' && i + 1 < n && text.charAt(i + 1) == ':') {
                int level = 1;
                int j = i + 2;
                while (j < n && level > 0) {
                    if (text.startsWith("(:", j)) {
                        level++;
                        j += 2;
                    } else if (text.startsWith(":)", j)) {
                        level--;
                        j += 2;
                    } else j++;
                }
                if (level > 0) return -1;
                i = j - 1;
            } else if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                if (depth == 0) return i;
                depth--;
            }
        }
        return -1;
    }
}
