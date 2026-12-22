package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.rail8.xslt.tree.Names;
import dev.rail8.xslt.tree.Tree;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

/** The scratch sets that tree parses borrow: what a set keeps between parses, what a tree takes, and what a failure leaves. */
class ScratchTest {

    private static final long K0 = 0x3333L, K1 = 0x4444L;
    private static final InputLimits D = InputLimits.defaults(1L << 30, 1L << 30);

    private static XmlRuntime runtime(Names names, ScratchPool pool) {
        return new XmlRuntime(K0, K1, names, pool, XmlRuntime.Bounds.FIXED);
    }

    private static Tree parse(XmlRuntime rt, byte[] b, Docs.Counting m) {
        return Xml.parse(Docs.source(b), Shape.DOCUMENT, Docs.env(rt, D, m));
    }

    private static Tree parse(XmlRuntime rt, byte[] b) { return parse(rt, b, new Docs.Counting()); }

    /** A document of {@code n} elements with attributes, namespaces, text, comments and PIs. */
    private static byte[] doc(int n, String tag) {
        StringBuilder d = new StringBuilder("<r xmlns='urn:d' xmlns:p='urn:p'>");
        for (int i = 0; i < n; i++) {
            d.append('<').append(tag).append(i % 97).append(" a='").append(i).append("' p:b='x'>text ").append(i)
                    .append("<!--c").append(i % 5).append("--><?pi d?></").append(tag).append(i % 97).append('>');
        }
        return Docs.utf8(d.append("</r>").toString());
    }

    /** Equal array by array, each to its length. */
    private static void sameArrays(Tree a, Tree b) {
        assertThat(a.nodes).isEqualTo(b.nodes);
        assertThat(a.kind).isEqualTo(b.kind);
        assertThat(a.name).isEqualTo(b.name);
        assertThat(a.parent).isEqualTo(b.parent);
        assertThat(a.end).isEqualTo(b.end);
        assertThat(a.data).isEqualTo(b.data);
        assertThat(a.attributes).isEqualTo(b.attributes);
        assertThat(a.attrOwner).isEqualTo(b.attrOwner);
        assertThat(a.attrName).isEqualTo(b.attrName);
        assertThat(a.attrStart).isEqualTo(b.attrStart);
        assertThat(a.attrLength).isEqualTo(b.attrLength);
        assertThat(a.attrFlags).isEqualTo(b.attrFlags);
        assertThat(a.namespaces).isEqualTo(b.namespaces);
        assertThat(a.nsOwner).isEqualTo(b.nsOwner);
        assertThat(a.nsPrefix).isEqualTo(b.nsPrefix);
        assertThat(a.nsUri).isEqualTo(b.nsUri);
        assertThat(a.text).isEqualTo(b.text);
        assertThat(Docs.dump(a)).isEqualTo(Docs.dump(b));
    }

    /** Every array of the tree at its exact length. */
    private static void exact(Tree t) {
        assertThat(t.kind.length).isEqualTo(t.nodes);
        assertThat(t.name.length).isEqualTo(t.nodes);
        assertThat(t.attrOwner.length).isEqualTo(t.attributes);
        assertThat(t.nsOwner.length).isEqualTo(t.namespaces);
    }

    /** Every array of the tree with slack of at most one eighth of what it holds. */
    private static void slackAtMostAnEighth(Tree t) {
        assertThat(t.kind.length - t.nodes).isLessThanOrEqualTo(t.nodes / 8);
        assertThat(t.name.length - t.nodes).isLessThanOrEqualTo(t.nodes / 8);
        assertThat(t.data.length - t.nodes).isLessThanOrEqualTo(t.nodes / 8);
        assertThat(t.attrOwner.length - t.attributes).isLessThanOrEqualTo(t.attributes / 8);
        assertThat(t.nsOwner.length - t.namespaces).isLessThanOrEqualTo(t.namespaces / 8);
    }

    /**
     * The arrays, of length one or more, reachable from {@code root} through the fields of the engine's own classes and
     * through arrays of objects; the runtime and its name table, which every parse shares, are not entered.
     */
    private static Set<Object> arrays(Object root) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Object> out = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Object> todo = new ArrayDeque<>();
        todo.push(root);
        while (!todo.isEmpty()) {
            Object o = todo.pop();
            if (!seen.add(o)) continue;
            Class<?> c = o.getClass();
            if (c.isArray()) {
                if (java.lang.reflect.Array.getLength(o) > 0) out.add(o);
                if (o instanceof Object[] objects) {
                    for (Object e : objects) if (e != null) todo.push(e);
                }
                continue;
            }
            if (o instanceof XmlRuntime || o instanceof Names || o instanceof Enum<?> || !engine(c)) continue;
            for (Class<?> k = c; k != null && engine(k); k = k.getSuperclass()) {
                for (Field f : k.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                    f.setAccessible(true);
                    try {
                        Object v = f.get(o);
                        if (v != null) todo.push(v);
                    } catch (IllegalAccessException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        }
        return out;
    }

    private static boolean engine(Class<?> c) { return c.getName().startsWith("dev.rail8.xslt."); }

    /** No array reachable from {@code t} is reachable from a set that {@code pool} holds. */
    private static void sharesNoArrayWith(Tree t, ScratchPool pool) {
        assertThat(pool.free()).as("the pool holds a set").isPositive();
        Set<Object> fromTree = arrays(t);
        assertThat(fromTree).as("the tree's arrays").isNotEmpty();
        try {
            Field free = ScratchPool.class.getDeclaredField("free");
            free.setAccessible(true);
            for (Object set : (ArrayDeque<?>) free.get(pool)) {
                Set<Object> fromSet = arrays(set);
                fromSet.retainAll(fromTree);
                assertThat(fromSet).as("arrays both the tree and a set of the pool hold").isEmpty();
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Copies of every array of the tree, and its dump. */
    private static Object[] copyOf(Tree t) {
        return new Object[] {t.kind.clone(), t.name.clone(), t.parent.clone(), t.end.clone(), t.data.clone(), t.attrOwner.clone(),
                t.attrName.clone(), t.attrStart.clone(), t.attrLength.clone(), t.attrFlags.clone(), t.nsOwner.clone(),
                t.nsPrefix.clone(), t.nsUri.clone(), t.text.clone(), t.wideNode.clone(), t.widePrefix.clone(),
                t.wideAttr.clone(), t.wideAttrPrefix.clone(), Docs.dump(t)};
    }

    @Test
    void a_finished_tree_shares_no_array_with_the_pool() {
        // the pool keeps the grown set, and the tree holds exact copies
        ScratchPool kept = new ScratchPool(1, 64L << 20, 4L << 20);
        XmlRuntime rt = runtime(new Names(K0, K1), kept);
        parse(rt, Docs.utf8("<r/>"));
        sharesNoArrayWith(parse(rt, doc(3000, "e")), kept);
        // the pool does not keep it, and the tree keeps the grown arrays
        ScratchPool notKept = new ScratchPool(1, 64L << 20, 4L << 20);
        XmlRuntime big = runtime(new Names(K0, K1), notKept);
        parse(big, Docs.utf8("<r/>"));
        sharesNoArrayWith(parse(big, doc(60_000, "e")), notKept);
        // a temporary set, while the pool's one set is lent out
        ScratchPool lentOut = new ScratchPool(1, 64L << 20, 4L << 20);
        XmlRuntime temp = runtime(new Names(K0, K1), lentOut);
        parse(temp, Docs.utf8("<r/>"));
        ScratchPool.Set lent = lentOut.take();
        Tree t = parse(temp, doc(500, "e"));
        lentOut.give(lent, true);
        sharesNoArrayWith(t, lentOut);
        // with a pool of one set, a tree stays as it was when the next parse uses that set
        for (byte[] first : List.of(doc(40, "a"), doc(3000, "b"))) {
            ScratchPool one = new ScratchPool(1, 64L << 20, 4L << 20);
            XmlRuntime r = runtime(new Names(K0, K1), one);
            Tree before = parse(r, first);
            Object[] copy = copyOf(before);
            parse(r, doc(3000, "c"));
            assertThat(copyOf(before)).isEqualTo(copy);
        }
    }

    @Test
    void a_document_after_a_larger_one_equals_the_same_document_on_fresh_scratch() {
        Names names = new Names(K0, K1);
        ScratchPool one = new ScratchPool(1, 64L << 20, 4L << 20);
        XmlRuntime rt = runtime(names, one);
        byte[] a = doc(3000, "big");
        byte[] b = doc(40, "small");
        parse(rt, a);
        Tree afterA = parse(rt, b);
        Tree fresh = parse(runtime(names, new ScratchPool(1, 64L << 20, 4L << 20)), b);
        sameArrays(afterA, fresh);
        assertThat(one.sets()).isEqualTo(1);
        assertThat(one.free()).isEqualTo(1);
    }

    @Test
    void a_document_after_one_with_many_more_names_holds_names_tables_of_its_own_size() {
        Names names = new Names(K0, K1);
        ScratchPool one = new ScratchPool(1, 64L << 20, 4L << 20);
        XmlRuntime rt = runtime(names, one);
        StringBuilder many = new StringBuilder("<r>");
        for (int i = 0; i < 4000; i++) many.append("<n").append(i).append(" a").append(i).append("='x'/>");
        long before = one.total();
        parse(rt, Docs.utf8(many.append("</r>").toString()));
        // the set grew for the many names and was kept
        assertThat(one.total()).isGreaterThan(before);
        byte[] b = doc(40, "small");
        Tree afterMany = parse(rt, b);
        Tree fresh = parse(runtime(names, new ScratchPool(1, 64L << 20, 4L << 20)), b);
        sameArrays(afterMany, fresh);
        assertThat(afterMany.docNames.bytes()).isEqualTo(fresh.docNames.bytes());
        assertThat(afterMany.bytes()).isEqualTo(fresh.bytes());
        assertThat(one.sets()).isEqualTo(1);
    }

    @Test
    void a_set_that_grew_within_the_pools_bounds_comes_back_grown_and_the_tree_holds_exact_copies() {
        ScratchPool one = new ScratchPool(1, 64L << 20, 4L << 20);
        XmlRuntime rt = runtime(new Names(K0, K1), one);
        parse(rt, Docs.utf8("<r/>"));
        long before = one.total();
        Tree t = parse(rt, doc(3000, "e"));
        exact(t);
        assertThat(one.total()).isGreaterThan(before);
        assertThat(one.total()).isLessThanOrEqualTo(4L << 20);
        // the grown set serves the next parse without growing again
        long grown = one.total();
        Docs.Counting m = new Docs.Counting();
        Tree u = parse(rt, doc(3000, "e"), m);
        exact(u);
        assertThat(one.total()).isEqualTo(grown);
        assertThat(m.held.get()).isEqualTo(u.bytes());
    }

    @Test
    void a_set_above_four_mebibytes_is_not_kept_and_the_tree_keeps_arrays_with_slack_of_at_most_an_eighth() {
        ScratchPool one = new ScratchPool(1, 64L << 20, 4L << 20);
        XmlRuntime rt = runtime(new Names(K0, K1), one);
        parse(rt, Docs.utf8("<r/>"));
        long before = one.total();
        Docs.Counting m = new Docs.Counting();
        Tree t = parse(rt, doc(60_000, "e"), m);
        slackAtMostAnEighth(t);
        // the writer's arrays go back as lent; a scanner that grew is replaced by a new one, which holds less
        assertThat(one.total()).isLessThanOrEqualTo(before);
        assertThat(one.sets()).isEqualTo(1);
        assertThat(m.held.get()).isEqualTo(t.bytes());
        // the set came back as it was lent: the next small parse equals one on fresh scratch
        byte[] b = doc(10, "s");
        sameArrays(parse(rt, b), parse(runtime(rt.names(), new ScratchPool(1, 64L << 20, 4L << 20)), b));
    }

    @Test
    void a_set_that_would_take_the_pool_over_its_total_is_not_kept() {
        ScratchPool tight = new ScratchPool(2, ScratchPool.SET_BYTES + (64 << 10), 4L << 20);
        XmlRuntime rt = runtime(new Names(K0, K1), tight);
        parse(rt, Docs.utf8("<r/>"));
        long before = tight.total();
        Tree t = parse(rt, doc(3000, "e"));
        slackAtMostAnEighth(t);
        assertThat(tight.total()).isLessThanOrEqualTo(before);
        assertThat(tight.total()).isLessThanOrEqualTo(ScratchPool.SET_BYTES + (64 << 10));
    }

    @Test
    void a_reset_clears_no_more_slots_than_the_parse_used() {
        ScratchPool one = new ScratchPool(1, 64L << 20, 4L << 20);
        XmlRuntime rt = runtime(new Names(K0, K1), one);
        StringBuilder many = new StringBuilder("<r>");
        for (int i = 0; i < 5000; i++) many.append("<n").append(i).append("/>");
        parse(rt, Docs.utf8(many.append("</r>").toString()));
        ScratchPool.Set s = one.take();
        long qn = s.scanner.qnames().cleared();
        long locals = s.scanner.docNames().localTable().cleared();
        long pairs = s.scanner.docNames().nameTable().cleared();
        one.give(s, true);
        parse(rt, Docs.utf8("<r><a/><b/></r>"));
        s = one.take();
        // three names were used, and each table cleared those and no more
        assertThat(s.scanner.qnames().cleared() - qn).isEqualTo(3);
        assertThat(s.scanner.docNames().localTable().cleared() - locals).isEqualTo(3);
        assertThat(s.scanner.docNames().nameTable().cleared() - pairs).isEqualTo(3);
        one.give(s, true);
    }

    @Test
    void with_no_set_free_a_parse_gives_the_same_tree_from_a_temporary_set() {
        Names names = new Names(K0, K1);
        byte[] b = doc(500, "e");
        ScratchPool none = new ScratchPool(0, 0, 0);
        Docs.Counting m = new Docs.Counting();
        Tree temporary = parse(runtime(names, none), b, m);
        Tree pooled = parse(runtime(names, new ScratchPool(1, 64L << 20, 4L << 20)), b);
        assertThat(Docs.dump(temporary)).isEqualTo(Docs.dump(pooled));
        assertThat(temporary.nodes).isEqualTo(pooled.nodes);
        assertThat(m.held.get()).isEqualTo(temporary.bytes());
        assertThat(m.peak.get()).isGreaterThan(ScratchPool.SET_BYTES / 2);
        assertThat(none.sets()).isZero();
        slackAtMostAnEighth(temporary);
        // a pool whose sets are all lent out
        ScratchPool one = new ScratchPool(1, 64L << 20, 4L << 20);
        XmlRuntime rt = runtime(names, one);
        ScratchPool.Set lent = one.take();
        assertThat(Docs.dump(parse(rt, b))).isEqualTo(Docs.dump(pooled));
        assertThat(one.sets()).isEqualTo(1);
        one.give(lent, true);
    }

    @Test
    void a_temporary_set_for_a_body_of_known_size_has_a_window_of_that_size() {
        Names names = new Names(K0, K1);
        ScratchPool none = new ScratchPool(0, 0, 0);
        byte[] b = doc(3, "e");
        Docs.Counting m = new Docs.Counting();
        Tree small = parse(runtime(names, none), b, m);
        assertThat(Docs.dump(small)).isEqualTo(Docs.dump(parse(runtime(names, new ScratchPool(1, 64L << 20, 4L << 20)), b)));
        // the scanner's tables, a window of the body and the writer's arrays: far less than a window of 64 KiB
        assertThat(m.peak.get()).isLessThan(XmlScanner.BASE_BYTES + (16 << 10));
        assertThat(m.held.get()).isEqualTo(small.bytes());
        // a body whose UTF-8 is longer than its UTF-16 bytes: a token larger than the window grows it, as in any scanner
        String d = "<r a='" + "中".repeat(1000) + "'>" + "中".repeat(3000) + "</r>";
        byte[] utf16 = d.getBytes(java.nio.charset.StandardCharsets.UTF_16);
        Docs.Counting m16 = new Docs.Counting();
        Tree wide = parse(runtime(names, none), utf16, m16);
        assertThat(Docs.dump(wide)).isEqualTo(Docs.dump(parse(runtime(names, none), Docs.utf8(d))));
        assertThat(m16.held.get()).isEqualTo(wide.bytes());
    }

    @Test
    void a_temporary_set_grows_from_the_density_of_its_body_and_its_arrays_stay_near_the_tree() {
        Names names = new Names(K0, K1);
        ScratchPool none = new ScratchPool(0, 0, 0);
        // denser in nodes than a typical body, and sparser: each grows from what the body has shown
        for (byte[] b : List.of(Docs.utf8("<r>" + "<e/>".repeat(40_000) + "</r>"), doc(1500, "e"),
                Docs.utf8("<r>" + ("<e a='" + "x".repeat(200) + "'>" + "y".repeat(400) + "</e>").repeat(300) + "</r>"))) {
            Docs.Counting m = new Docs.Counting();
            Tree t = parse(runtime(names, none), b, m);
            assertThat(Docs.dump(t)).isEqualTo(Docs.dump(parse(runtime(names, new ScratchPool(1, 64L << 20, 4L << 20)), b)));
            // the scanner, a window, the writer's arrays at most an eighth over the tree, and the tree charged at finish
            assertThat(m.peak.get()).isLessThanOrEqualTo(XmlScanner.BASE_BYTES + (64 << 10) + 2 * t.bytes() + t.bytes() / 8);
            slackAtMostAnEighth(t);
        }
    }

    @Test
    void a_body_grows_its_node_arrays_once_and_its_text_once_and_its_tree_takes_them_as_they_grew() {
        // an invoice's lines with numbers of one width after a note, so its text per byte is even but a little more at
        // the start, and with numbers that lengthen, so its text per byte at the end is more than at the start
        for (boolean even : new boolean[] {true, false}) {
            StringBuilder d = new StringBuilder("<Invoice>" + (even ? "<Note>" + "x".repeat(1000) + "</Note>" : "") + "<Lines>");
            for (int n = 0; d.length() < 10_000_000; n++) {
                d.append("<Line><Sku>SKU-").append(even ? String.format("%07d", n) : String.valueOf(n)).append("</Sku><Qty>")
                        .append(1 + n % 5).append("</Qty><Price>").append(10 + n % 90).append(".50</Price></Line>");
            }
            byte[] b = Docs.utf8(d.append("</Lines></Invoice>").toString());
            XmlRuntime rt = runtime(new Names(K0, K1), new ScratchPool(1, 64L << 20, 4L << 20));
            parse(rt, Docs.utf8("<r/>"));
            List<Long> charges = new java.util.ArrayList<>();
            Meter m = new Meter() {
                @Override
                public void charge(long bytes) { charges.add(bytes); }

                @Override
                public void release(long bytes) { }
            };
            Tree t = Xml.parse(Docs.source(b), Shape.DOCUMENT, Docs.env(rt, D, m));
            // the node arrays, then the text, then the tree
            assertThat(charges).as("even " + even).hasSize(3);
            assertThat(charges.getLast()).isEqualTo(t.bytes());
            assertThat((long) t.kind.length).as("even " + even).isEqualTo(4096 + charges.getFirst() / 17);
            assertThat((long) t.text.length).as("even " + even).isEqualTo((64 << 10) + charges.get(1));
        }
    }

    /** A source whose stream {@code fails} once {@code after} bytes are read. */
    private static ByteSource failing(byte[] b, int after, Supplier<RuntimeException> fails) {
        return new ByteSource(() -> new InputStream() {
            int at;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
            }

            @Override
            public int read(byte[] dst, int off, int len) throws IOException {
                if (at >= after) {
                    RuntimeException e = fails.get();
                    if (e instanceof UncheckedIOException u) throw u.getCause();
                    throw e;
                }
                int n = Math.min(Math.min(len, after - at), 4096);
                System.arraycopy(b, at, dst, off, n);
                at += n;
                return n;
            }
        }, -1, "urn:test");
    }

    @Test
    void a_parse_that_throws_leaves_the_meter_at_zero_and_the_set_reset_for_each_kind_of_exception() {
        byte[] big = doc(3000, "e");
        byte[] small = doc(10, "s");
        Names names = new Names(K0, K1);
        Tree reference = parse(runtime(names, new ScratchPool(1, 64L << 20, 4L << 20)), small);
        record Kind(String what, Class<? extends Throwable> type, java.util.function.Function<XmlRuntime, Runnable> run,
                    Docs.Counting meter) { }
        Docs.Counting[] meters = new Docs.Counting[5];
        for (int i = 0; i < meters.length; i++) meters[i] = new Docs.Counting();
        meters[1] = new Docs.Counting(60_000);
        Kind[] kinds = {
            new Kind("a parse error", ParseError.class, rt -> () -> Xml.parse(Docs.source(Docs.utf8(
                    new String(big, java.nio.charset.StandardCharsets.UTF_8).replace("</r>", "</q>"))), Shape.DOCUMENT,
                    Docs.env(rt, D, meters[0])), meters[0]),
            new Kind("the meter's error", IllegalStateException.class,
                    rt -> () -> Xml.parse(Docs.source(big), Shape.DOCUMENT, Docs.env(rt, D, meters[1])), meters[1]),
            new Kind("the checkpoint's", IllegalStateException.class, rt -> () -> {
                int[] calls = {0};
                Xml.parse(Docs.source(big), Shape.DOCUMENT, new ParseEnv(rt, D, meters[2], () -> {
                    if (++calls[0] == 2) throw new IllegalStateException("cancelled");
                }));
            }, meters[2]),
            new Kind("a stream that reports more than it read", IOException.class, rt -> () -> Xml.parse(
                    new ByteSource(() -> new InputStream() {
                        @Override
                        public int read() { return '<'; }

                        @Override
                        public int read(byte[] dst, int off, int len) { return len + 1; }
                    }, -1, "urn:test"), Shape.DOCUMENT, Docs.env(rt, D, meters[4])), meters[4]),
            new Kind("the stream's", IOException.class, rt -> () -> Xml.parse(failing(big, 100_000,
                    () -> new UncheckedIOException(new IOException("gone"))), Shape.DOCUMENT, Docs.env(rt, D, meters[3])),
                    meters[3]),
        };
        for (Kind k : kinds) {
            ScratchPool one = new ScratchPool(1, 64L << 20, 4L << 20);
            XmlRuntime rt = runtime(names, one);
            parse(rt, Docs.utf8("<r/>"));
            Throwable t = assertThrows(Throwable.class, () -> k.run.apply(rt).run());
            assertThat(t).as(k.what).isInstanceOf(k.type);
            assertThat(k.meter.held.get()).as(k.what).isZero();
            assertThat(one.sets()).as(k.what).isEqualTo(1);
            assertThat(one.free()).as(k.what).isEqualTo(1);
            sameArrays(parse(rt, small), reference);
            // and a temporary set the same way
            ScratchPool none = new ScratchPool(0, 0, 0);
            assertThat(assertThrows(Throwable.class, () -> k.run.apply(runtime(names, none)).run())).as(k.what)
                    .isInstanceOf(k.type);
            assertThat(k.meter.held.get()).as(k.what).isZero();
            assertThat(none.sets()).isZero();
            assertThat(k.meter.peak.get()).as(k.what).isPositive();
        }
        // any other exception drops the set: here an environment without limits
        ScratchPool one = new ScratchPool(1, 64L << 20, 4L << 20);
        XmlRuntime rt = runtime(names, one);
        parse(rt, Docs.utf8("<r/>"));
        Docs.Counting m = new Docs.Counting();
        assertThrows(NullPointerException.class,
                () -> Xml.parse(Docs.source(small), Shape.DOCUMENT, new ParseEnv(rt, null, m, () -> { })));
        assertThat(m.held.get()).isZero();
        assertThat(one.sets()).isZero();
        assertThat(one.total()).isZero();
        sameArrays(parse(rt, small), reference);
        assertThat(one.sets()).isEqualTo(1);
    }
}
