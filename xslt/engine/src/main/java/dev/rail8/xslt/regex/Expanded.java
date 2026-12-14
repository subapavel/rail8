package dev.rail8.xslt.regex;

/**
 * A pattern with every quantifier written out, spans included: only SET, SPLIT, JMP, SAVE, the four assertions and
 * MATCH, one instruction per index. The linear matcher runs it with captures; the automata are built from it without
 * them, and the reverse automaton from the tree with every concatenation reversed.
 */
final class Expanded {

    final int[] op;
    final int[] a;
    final int[] b;
    final CharSet[] sets;
    final int size;

    private Expanded(Ints op, Ints a, Ints b, CharSet[] sets) {
        this.op = op.toArray();
        this.a = a.toArray();
        this.b = b.toArray();
        this.sets = sets;
        this.size = op.n;
    }

    long bytes() {
        long s = 48L + 12L * size + 16L * sets.length;
        for (CharSet c : sets) s += c.bytes();
        return s;
    }

    /** The expanded program of {@code tree}; {@code saves} keeps the capturing groups, {@code reverse} reverses it. */
    static Expanded of(Node tree, boolean saves, boolean reverse, Code.SetTable table, Work work) {
        Builder bld = new Builder(saves, reverse, table, work);
        bld.emit(tree);
        bld.add(Code.MATCH, 0, 0);
        return new Expanded(bld.op, bld.a, bld.b, table.sets.toArray(CharSet[]::new));
    }

    private static final class Builder {
        final Ints op = new Ints(64);
        final Ints a = new Ints(64);
        final Ints b = new Ints(64);
        final boolean saves;
        final boolean reverse;
        final Code.SetTable table;
        final Work work;

        Builder(boolean saves, boolean reverse, Code.SetTable table, Work work) {
            this.saves = saves;
            this.reverse = reverse;
            this.table = table;
            this.work = work;
        }

        int add(int o, int x, int y) {
            op.add(o);
            a.add(x);
            b.add(y);
            work.add(1);
            return op.n - 1;
        }

        void emit(Node n) {
            switch (n.kind) {
                case Node.CHAR -> add(Code.SET, table.of(new int[] {n.value, n.value}), 0);
                case Node.SET -> add(Code.SET, table.of(n.set), 0);
                case Node.BOL -> add(Code.BOL, 0, 0);
                case Node.EOL -> add(Code.EOL, 0, 0);
                case Node.MBOL -> add(Code.MBOL, 0, 0);
                case Node.MEOL -> add(Code.MEOL, 0, 0);
                case Node.GROUP -> {
                    boolean save = saves && n.value > 0;
                    if (save) add(Code.SAVE, 2 * n.value, 0);
                    emit(n.kids[0]);
                    if (save) add(Code.SAVE, 2 * n.value + 1, 0);
                }
                case Node.CAT -> {
                    if (reverse) for (int i = n.kids.length - 1; i >= 0; i--) emit(n.kids[i]);
                    else for (Node k : n.kids) emit(k);
                }
                case Node.ALT -> {
                    int[] jumps = new int[n.kids.length - 1];
                    for (int i = 0; i < n.kids.length - 1; i++) {
                        int split = add(Code.SPLIT, op.n + 1, 0);
                        emit(n.kids[i]);
                        jumps[i] = add(Code.JMP, 0, 0);
                        b.a[split] = op.n;
                    }
                    emit(n.kids[n.kids.length - 1]);
                    for (int j : jumps) a.a[j] = op.n;
                }
                case Node.REP -> {
                    Node body = n.kids[0];
                    for (int i = 0; i < n.min; i++) emit(body);
                    if (n.max == Node.UNBOUNDED) {
                        int split = add(Code.SPLIT, 0, 0);
                        int at = op.n;
                        emit(body);
                        add(Code.JMP, split, 0);
                        targets(split, at, op.n, n.flag);
                    } else {
                        int[] splits = new int[n.max - n.min];
                        for (int i = 0; i < splits.length; i++) {
                            splits[i] = add(Code.SPLIT, op.n + 1, 0);
                            emit(body);
                        }
                        for (int s : splits) targets(s, s + 1, op.n, n.flag);
                    }
                }
                default -> throw new IllegalStateException("a back-reference has no expanded program");
            }
        }

        private void targets(int split, int body, int exit, boolean greedy) {
            a.a[split] = greedy ? body : exit;
            b.a[split] = greedy ? exit : body;
        }
    }
}
