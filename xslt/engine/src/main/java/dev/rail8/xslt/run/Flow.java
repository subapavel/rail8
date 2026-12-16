package dev.rail8.xslt.run;

import dev.rail8.xslt.ir.Expr;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;

/** {@code for}/{@code let}, {@code some}/{@code every} and {@code if}. */
final class Flow {

    private Flow() { }

    static Code flwor(Compiler k, Expr.Flwor f) {
        int n = f.clauses().size();
        boolean[] let = new boolean[n];
        int[] slots = new int[n];
        Code[] values = new Code[n];
        for (int i = 0; i < n; i++) {
            Expr.Clause c = f.clauses().get(i);
            let[i] = c.let();
            slots[i] = c.slot();
            values[i] = k.compile(c.value());
        }
        return new Flwor(f.at(), let, slots, values, k.compile(f.result()));
    }

    /** Clauses bound in nested loops kept in an array: a {@code for} clause's iterator per level, no recursion. */
    static final class Flwor extends Code {
        final boolean[] let;
        final int[] slots;
        final Code[] values;
        final Code result;
        final boolean allLet;

        Flwor(int at, boolean[] let, int[] slots, Code[] values, Code result) {
            super(at);
            this.let = let;
            this.slots = slots;
            this.values = values;
            this.result = result;
            boolean all = true;
            for (boolean l : let) all &= l;
            this.allLet = all;
        }

        private void bindLets(Ctx c) {
            for (int i = 0; i < values.length; i++) {
                c.run.tick();
                c.slots[slots[i]] = c.hold(values[i].iterate(c));
            }
        }

        @Override
        public SequenceIterator iterate(Ctx c) {
            if (allLet) {
                bindLets(c);
                return result.iterate(c);
            }
            return new Tuples(c) {
                private SequenceIterator current;

                @Override
                public Item next() {
                    while (true) {
                        if (current != null) {
                            Item x = current.next();
                            if (x != null) return x;
                            current = null;
                        }
                        if (!advance()) return null;
                        current = result.iterate(c);
                    }
                }
            };
        }

        @Override
        public boolean tails() { return allLet && result.tails(); }

        @Override
        public Sequence tail(Ctx c) {
            if (!allLet) return eval(c);
            bindLets(c);
            return result.tail(c);
        }

        /** The tuples of the clauses: {@link #advance()} binds the next one. */
        private abstract class Tuples implements SequenceIterator {
            final Ctx c;
            final SequenceIterator[] its = new SequenceIterator[values.length];
            private boolean started;
            private boolean done;

            Tuples(Ctx c) { this.c = c; }

            /** Binds the next tuple; false when there is none. */
            boolean advance() {
                if (done) return false;
                int k;
                if (!started) {
                    started = true;
                    k = 0;
                } else {
                    k = back(values.length - 1);
                }
                while (k >= 0 && k < values.length) {
                    c.run.tick();
                    if (let[k]) {
                        c.slots[slots[k]] = c.hold(values[k].iterate(c));
                        k++;
                        continue;
                    }
                    its[k] = values[k].iterate(c);
                    Item x = its[k].next();
                    if (x == null) {
                        k = back(k - 1);
                        continue;
                    }
                    c.slots[slots[k]] = x;
                    k++;
                }
                if (k < 0) {
                    done = true;
                    return false;
                }
                return true;
            }

            /** Moves the innermost {@code for} clause at or before {@code j} that has another item on; -1 when none has. */
            private int back(int j) {
                for (; j >= 0; j--) {
                    if (let[j]) continue;
                    Item x = its[j].next();
                    if (x != null) {
                        c.slots[slots[j]] = x;
                        return j + 1;
                    }
                }
                return -1;
            }
        }
    }

    static Code quantified(Compiler k, Expr.Quantified q) {
        int n = q.clauses().size();
        int[] slots = new int[n];
        Code[] values = new Code[n];
        for (int i = 0; i < n; i++) {
            slots[i] = q.clauses().get(i).slot();
            values[i] = k.compile(q.clauses().get(i).value());
        }
        return new Quantified(q.at(), q.every(), slots, values, k.compile(q.test()));
    }

    /** {@code some} or {@code every}: the bindings in nested loops kept in an array, stopping at the first that decides. */
    static final class Quantified extends Code {
        final boolean every;
        final int[] slots;
        final Code[] values;
        final Code test;

        Quantified(int at, boolean every, int[] slots, Code[] values, Code test) {
            super(at);
            this.every = every;
            this.slots = slots;
            this.values = values;
            this.test = test;
        }

        @Override
        public boolean ebv(Ctx c) {
            int n = values.length;
            SequenceIterator[] its = new SequenceIterator[n];
            int k = 0;
            while (true) {
                if (k == n) {
                    c.run.tick();
                    if (test.ebv(c) != every) return !every;
                    k = n - 1;
                }
                if (its[k] == null) its[k] = values[k].iterate(c);
                Item x = its[k].next();
                if (x == null) {
                    its[k] = null;
                    if (k == 0) return every;
                    k--;
                    continue;
                }
                c.slots[slots[k]] = x;
                k++;
            }
        }

        @Override public Sequence eval(Ctx c) { return dev.rail8.xslt.xdm.BooleanValue.of(ebv(c)); }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }
    }

    static final class If extends Code {
        final Code condition;
        final Code then;
        final Code otherwise;

        If(int at, Code condition, Code then, Code otherwise) {
            super(at);
            this.condition = condition;
            this.then = then;
            this.otherwise = otherwise;
        }

        private Code branch(Ctx c) {
            c.run.tick();
            return condition.ebv(c) ? then : otherwise;
        }

        @Override public SequenceIterator iterate(Ctx c) { return branch(c).iterate(c); }

        @Override public Sequence eval(Ctx c) { return branch(c).eval(c); }

        @Override public boolean ebv(Ctx c) { return branch(c).ebv(c); }

        @Override
        public Sequence tail(Ctx c) {
            Code b = branch(c);
            return b.tails() ? b.tail(c) : b.eval(c);
        }

        @Override public boolean tails() { return then.tails() || otherwise.tails(); }
    }
}
