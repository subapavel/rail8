package dev.rail8.xslt.regex;

/** A node of a pattern's syntax tree. */
final class Node {

    static final int CHAR = 0;
    static final int SET = 1;
    static final int BOL = 2;
    static final int EOL = 3;
    static final int MBOL = 4;
    static final int MEOL = 5;
    static final int BACKREF = 6;
    static final int GROUP = 7;
    static final int CAT = 8;
    static final int ALT = 9;
    static final int REP = 10;

    /** Unbounded, as the maximum of a quantifier. */
    static final int UNBOUNDED = -1;

    final int kind;
    /** CHAR: the code point; BACKREF: the group; GROUP: the capturing group's number, 0 when it does not capture. */
    final int value;
    /** SET: the code points. */
    final int[] set;
    /** GROUP and REP: one child; CAT and ALT: the items or branches. */
    final Node[] kids;
    final int min;
    final int max;
    /** REP: greedy; BACKREF: case-insensitive. */
    final boolean flag;

    private Node(int kind, int value, int[] set, Node[] kids, int min, int max, boolean flag) {
        this.kind = kind;
        this.value = value;
        this.set = set;
        this.kids = kids;
        this.min = min;
        this.max = max;
        this.flag = flag;
    }

    static Node chr(int c) { return new Node(CHAR, c, null, null, 0, 0, false); }

    static Node set(int[] ranges) { return new Node(SET, 0, ranges, null, 0, 0, false); }

    static Node anchor(int kind) { return new Node(kind, 0, null, null, 0, 0, false); }

    static Node backref(int group, boolean caseInsensitive) { return new Node(BACKREF, group, null, null, 0, 0, caseInsensitive); }

    static Node group(int number, Node body) { return new Node(GROUP, number, null, new Node[] {body}, 0, 0, false); }

    static Node cat(Node... items) { return new Node(CAT, 0, null, items, 0, 0, false); }

    static Node alt(Node... branches) { return new Node(ALT, 0, null, branches, 0, 0, false); }

    static Node rep(Node body, int min, int max, boolean greedy) { return new Node(REP, 0, null, new Node[] {body}, min, max, greedy); }

    /** One character or one character group: a quantifier over it becomes one span. */
    boolean single() { return kind == CHAR || kind == SET; }

    boolean assertion() { return kind >= BOL && kind <= MEOL; }

    /**
     * Whether this node matches the zero-length string at some position: an assertion and a back-reference count as
     * matching it, since one of each does at some position of some subject.
     */
    boolean matchesEmpty() {
        return switch (kind) {
            case CHAR, SET -> false;
            case BOL, EOL, MBOL, MEOL, BACKREF -> true;
            case GROUP -> kids[0].matchesEmpty();
            case CAT -> {
                for (Node k : kids) if (!k.matchesEmpty()) yield false;
                yield true;
            }
            case ALT -> {
                for (Node k : kids) if (k.matchesEmpty()) yield true;
                yield false;
            }
            default -> min == 0 || kids[0].matchesEmpty();
        };
    }
}
