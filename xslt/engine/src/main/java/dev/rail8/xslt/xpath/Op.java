package dev.rail8.xslt.xpath;

/** The binary operators, with the precedence level the grammar gives each: higher binds tighter. */
public enum Op {
    OR("or", 1),
    AND("and", 2),
    GENERAL_EQ("=", 3),
    GENERAL_NE("!=", 3),
    GENERAL_LT("<", 3),
    GENERAL_LE("<=", 3),
    GENERAL_GT(">", 3),
    GENERAL_GE(">=", 3),
    EQ("eq", 3),
    NE("ne", 3),
    LT("lt", 3),
    LE("le", 3),
    GT("gt", 3),
    GE("ge", 3),
    IS("is", 3),
    PRECEDES("<<", 3),
    FOLLOWS(">>", 3),
    CONCAT("||", 4),
    TO("to", 5),
    PLUS("+", 6),
    MINUS("-", 6),
    MULTIPLY("*", 7),
    DIV("div", 7),
    IDIV("idiv", 7),
    MOD("mod", 7),
    UNION("union", 8),
    INTERSECT("intersect", 9),
    EXCEPT("except", 9),
    /** The simple map operator {@code !}. */
    MAP("!", 20),
    /** The path operator {@code /}. */
    SLASH("/", 21);

    private final String spelling;
    private final int level;

    Op(String spelling, int level) {
        this.spelling = spelling;
        this.level = level;
    }

    /** The operator as written. */
    public String spelling() { return spelling; }

    /** Its precedence level. */
    int level() { return level; }

    /** Whether a second operator of its level may not follow it unparenthesized: comparisons and {@code to}. */
    boolean nonAssociative() { return level == 3 || level == 5; }
}
