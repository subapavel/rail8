package dev.rail8.xslt.xpath;

import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xdm.XmlChars;

/**
 * The XPath 3.1 tokenizer: a cursor over the expression's text that holds one token at a time, as a kind and offsets,
 * with no object per token. Whitespace and comments between tokens are skipped. Names are read whole: an NCName, a
 * QName, an EQName and the three wildcards; whether a name is a keyword, an operator or a name is the parser's to decide.
 * A malformed token is XPST0003 at its offset.
 */
final class Lexer {

    /** The namespace of namespace declarations, which no expanded name may be in. */
    private static final String XMLNS = "http://www.w3.org/2000/xmlns/";


    static final int EOF = 0;
    /** An NCName or a lexical QName; {@link #colon} is the offset of its colon, or -1. */
    static final int NAME = 1;
    /** {@code Q{uri}local}: {@link #uri} and the local part from {@link #localStart}. */
    static final int EQNAME = 2;
    /** {@code *}: a wildcard or the multiplication operator. */
    static final int STAR = 3;
    /** {@code prefix:*} (its prefix before {@link #colon}) or {@code Q{uri}*} ({@link #uri}). */
    static final int NS_WILDCARD = 4;
    /** {@code *:local}: the local part from {@link #localStart}. */
    static final int LOCAL_WILDCARD = 5;
    static final int INTEGER = 6;
    static final int DECIMAL = 7;
    static final int DOUBLE = 8;
    /** A string literal; {@link #string()} is its value. */
    static final int STRING = 9;
    static final int DOLLAR = 10;
    static final int LPAR = 11;
    static final int RPAR = 12;
    static final int LBRACKET = 13;
    static final int RBRACKET = 14;
    static final int LBRACE = 15;
    static final int RBRACE = 16;
    static final int COMMA = 17;
    static final int COLON = 18;
    static final int ASSIGN = 19;
    static final int AXIS = 20;
    static final int DOT = 21;
    static final int DOTDOT = 22;
    static final int AT = 23;
    static final int SLASH = 24;
    static final int SLASHSLASH = 25;
    static final int BAR = 26;
    static final int CONCAT = 27;
    static final int PLUS = 28;
    static final int MINUS = 29;
    static final int EQUALS = 30;
    static final int NOT_EQUALS = 31;
    static final int LESS = 32;
    static final int LESS_EQUALS = 33;
    static final int GREATER = 34;
    static final int GREATER_EQUALS = 35;
    static final int PRECEDES = 36;
    static final int FOLLOWS = 37;
    static final int ARROW = 38;
    static final int BANG = 39;
    static final int QUESTION = 40;
    static final int HASH = 41;

    private static final String[] SPELLING = {"end of expression", "name", "EQName", "*", "wildcard", "wildcard", "integer",
        "decimal", "double", "string", "$", "(", ")", "[", "]", "{", "}", ",", ":", ":=", "::", ".", "..", "@", "/", "//",
        "|", "||", "+", "-", "=", "!=", "<", "<=", ">", ">=", "<<", ">>", "=>", "!", "?", "#"};

    final String text;
    private final int length;
    /** Where scanning resumes: the end of the current token. */
    private int pos;

    /** The current token: its kind and its offsets in the text, from inclusive, to exclusive. */
    int kind;
    int start;
    int end;
    /** For NAME and NS_WILDCARD written with a prefix: the colon's offset; otherwise -1. */
    int colon;
    /** For EQNAME and NS_WILDCARD written as {@code Q{uri}*}: the URI, its whitespace collapsed; otherwise null. */
    String uri;
    /** For EQNAME and LOCAL_WILDCARD: where the local part starts. */
    int localStart;

    Lexer(String text) {
        this.text = text;
        this.length = text.length();
    }

    /** The spelling of a token kind, for messages. */
    static String spelling(int kind) { return SPELLING[kind]; }

    /** The current token's text. */
    String token() { return text.substring(start, end); }

    /** Whether the current token is the unprefixed name {@code word}. */
    boolean is(String word) {
        return kind == NAME && colon < 0 && end - start == word.length() && text.startsWith(word, start);
    }

    /** Advances to the next token. */
    void next() {
        skipSpace();
        start = pos;
        colon = -1;
        uri = null;
        localStart = -1;
        if (pos >= length) {
            kind = EOF;
            end = pos;
            return;
        }
        char c = text.charAt(pos);
        switch (c) {
            case '$' -> single(DOLLAR);
            case '(' -> single(LPAR);
            case ')' -> single(RPAR);
            case '[' -> single(LBRACKET);
            case ']' -> single(RBRACKET);
            case '{' -> single(LBRACE);
            case '}' -> single(RBRACE);
            case ',' -> single(COMMA);
            case '@' -> single(AT);
            case '+' -> single(PLUS);
            case '-' -> single(MINUS);
            case '?' -> single(QUESTION);
            case '#' -> single(HASH);
            case ':' -> pair('=', ASSIGN, ':', AXIS, COLON);
            case '/' -> pair('/', SLASHSLASH, '\0', 0, SLASH);
            case '|' -> pair('|', CONCAT, '\0', 0, BAR);
            case '=' -> pair('>', ARROW, '\0', 0, EQUALS);
            case '!' -> pair('=', NOT_EQUALS, '\0', 0, BANG);
            case '<' -> pair('=', LESS_EQUALS, '<', PRECEDES, LESS);
            case '>' -> pair('=', GREATER_EQUALS, '>', FOLLOWS, GREATER);
            case '"', '\'' -> string(c);
            case '*' -> star();
            case '.' -> {
                if (pos + 1 < length && text.charAt(pos + 1) >= '0' && text.charAt(pos + 1) <= '9') number();
                else pair('.', DOTDOT, '\0', 0, DOT);
            }
            default -> {
                if (c >= '0' && c <= '9') {
                    number();
                } else if (c == 'Q' && pos + 1 < length && text.charAt(pos + 1) == '{') {
                    braced();
                } else if (XmlChars.isNameStart(text.codePointAt(pos))) {
                    name();
                } else {
                    throw error("XPST0003", "unexpected character '" + new String(Character.toChars(text.codePointAt(pos))) + "'", pos);
                }
            }
        }
    }

    /** The kind of the token after the current one, the current one kept. */
    int peek() {
        int savedPos = pos;
        int savedKind = kind;
        int savedStart = start;
        int savedEnd = end;
        int savedColon = colon;
        String savedUri = uri;
        int savedLocal = localStart;
        next();
        int peeked = kind;
        pos = savedPos;
        kind = savedKind;
        start = savedStart;
        end = savedEnd;
        colon = savedColon;
        uri = savedUri;
        localStart = savedLocal;
        return peeked;
    }

    private void single(int k) {
        kind = k;
        end = ++pos;
    }

    /** A token of one character, or of two when the second is {@code second1} or {@code second2}. */
    private void pair(char second1, int kind1, char second2, int kind2, int alone) {
        char next = pos + 1 < length ? text.charAt(pos + 1) : '\0';
        if (next != '\0' && next == second1) {
            kind = kind1;
            pos += 2;
        } else if (next != '\0' && next == second2) {
            kind = kind2;
            pos += 2;
        } else {
            kind = alone;
            pos++;
        }
        end = pos;
    }

    private void skipSpace() {
        while (pos < length) {
            char c = text.charAt(pos);
            if (XmlChars.isSpace(c)) {
                pos++;
            } else if (c == '(' && pos + 1 < length && text.charAt(pos + 1) == ':') {
                comment();
            } else {
                return;
            }
        }
    }

    /** A comment, nested ones within it. */
    private void comment() {
        int from = pos;
        int depth = 0;
        while (pos < length) {
            if (text.startsWith("(:", pos)) {
                depth++;
                pos += 2;
            } else if (text.startsWith(":)", pos)) {
                depth--;
                pos += 2;
                if (depth == 0) return;
            } else {
                pos++;
            }
        }
        throw error("XPST0003", "a comment is not closed", from);
    }

    private void string(char quote) {
        int i = pos + 1;
        while (true) {
            if (i >= length) throw error("XPST0003", "a string literal is not closed", start);
            if (text.charAt(i) == quote) {
                if (i + 1 < length && text.charAt(i + 1) == quote) {
                    i += 2;
                    continue;
                }
                break;
            }
            i++;
        }
        kind = STRING;
        pos = i + 1;
        end = pos;
    }

    /** The value of the current string literal: its content, each doubled delimiter one. */
    String string() {
        char quote = text.charAt(start);
        String content = text.substring(start + 1, end - 1);
        return content.indexOf(quote) < 0 ? content : content.replace(String.valueOf(quote) + quote, String.valueOf(quote));
    }

    private void star() {
        pos++;
        if (pos + 1 < length && text.charAt(pos) == ':' && XmlChars.isNameStart(text.codePointAt(pos + 1))) {
            localStart = pos + 1;
            pos = ncname(pos + 1);
            kind = LOCAL_WILDCARD;
        } else {
            kind = STAR;
        }
        end = pos;
    }

    private void number() {
        int i = pos;
        while (i < length && digit(i)) i++;
        int k = INTEGER;
        if (i < length && text.charAt(i) == '.') {
            i++;
            while (i < length && digit(i)) i++;
            k = DECIMAL;
        }
        if (i < length && (text.charAt(i) == 'e' || text.charAt(i) == 'E')) {
            int e = i;
            i++;
            if (i < length && (text.charAt(i) == '+' || text.charAt(i) == '-')) i++;
            if (i >= length || !digit(i)) throw error("XPST0003", "an exponent has no digits", e);
            while (i < length && digit(i)) i++;
            k = DOUBLE;
        }
        // a numeric literal must be delimited from a name that follows it (XPath 3.1 A.2.2)
        if (i < length && (XmlChars.isNameStart(text.codePointAt(i)) || text.charAt(i) == '.')) {
            throw error("XPST0003", "a numeric literal runs into what follows it", i);
        }
        kind = k;
        pos = i;
        end = i;
    }

    private boolean digit(int i) { return text.charAt(i) >= '0' && text.charAt(i) <= '9'; }

    /** {@code Q{uri}local} or {@code Q{uri}*}. */
    private void braced() {
        int close = pos + 2;
        while (close < length && text.charAt(close) != '}') {
            if (text.charAt(close) == '{') throw error("XPST0003", "'{' inside a braced URI literal", close);
            close++;
        }
        if (close >= length) throw error("XPST0003", "a braced URI literal is not closed", pos);
        uri = XmlChars.collapse(text.substring(pos + 2, close));
        if (uri.equals(XMLNS)) throw error("XQST0070", "no name is in the namespace " + XMLNS, pos);
        int i = close + 1;
        if (i < length && text.charAt(i) == '*') {
            kind = NS_WILDCARD;
            pos = i + 1;
        } else if (i < length && XmlChars.isNameStart(text.codePointAt(i))) {
            localStart = i;
            pos = ncname(i);
            kind = EQNAME;
        } else {
            throw error("XPST0003", "a braced URI literal is not followed by a local name or '*'", i);
        }
        end = pos;
    }

    /** An NCName, then a colon and a second NCName or {@code *}. */
    private void name() {
        int i = ncname(pos);
        kind = NAME;
        if (i + 1 < length && text.charAt(i) == ':') {
            char after = text.charAt(i + 1);
            if (after == '*') {
                colon = i;
                kind = NS_WILDCARD;
                i += 2;
            } else if (XmlChars.isNameStart(text.codePointAt(i + 1))) {
                colon = i;
                i = ncname(i + 1);
            }
        }
        pos = i;
        end = i;
    }

    /** The end of the NCName that starts at {@code i}. */
    private int ncname(int i) {
        i += Character.charCount(text.codePointAt(i));
        while (i < length) {
            int c = text.codePointAt(i);
            if (!XmlChars.isName(c)) break;
            i += Character.charCount(c);
        }
        return i;
    }

    /** A static error with code {@code local} at {@code offset}. */
    static XdmError error(String local, String message, int offset) { return XdmError.at(local, message, offset); }
}
