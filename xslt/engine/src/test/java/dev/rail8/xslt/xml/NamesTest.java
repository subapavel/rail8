package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.tree.Names;
import dev.rail8.xslt.tree.Tree;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

/** The engine-wide names table and a parse's snapshot of it: what a tree's codes mean, and what a program can test. */
class NamesTest {

    private static final long K0 = 0x1111L, K1 = 0x2222L;

    private static XmlRuntime runtime(Names names) {
        return new XmlRuntime(K0, K1, names, ScratchPool.standard(), XmlRuntime.Bounds.FIXED);
    }

    private static Tree parse(XmlRuntime rt, byte[] b) {
        return Xml.parse(Docs.source(b), Shape.DOCUMENT, Docs.env(rt, InputLimits.defaults(1L << 30, 1L << 30),
                new Docs.Counting()));
    }

    /** A source that hands out {@code first} bytes, then runs {@code between} once, then hands out the rest. */
    private static ByteSource latched(byte[] b, int first, Runnable between) {
        return new ByteSource(() -> new InputStream() {
            int at;
            boolean ran;

            @Override
            public int read() {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
            }

            @Override
            public int read(byte[] dst, int off, int len) {
                if (len == 0) return 0;
                if (at == first && !ran) {
                    ran = true;
                    between.run();
                }
                if (at >= b.length) return -1;
                int n = Math.min(len, (at < first ? first : b.length) - at);
                System.arraycopy(b, at, dst, off, n);
                at += n;
                return n;
            }
        }, b.length, "urn:test");
    }

    /** The name words of the tree's elements, in document order. */
    private static List<Integer> elementNames(Tree t) {
        List<Integer> r = new ArrayList<>();
        for (int n = 0; n < t.nodes; n++) if (t.kindOf(n) == Tree.ELEMENT) r.add(Tree.code(t.name[n]));
        return r;
    }

    @Test
    void a_name_interned_while_a_parse_runs_does_not_exist_for_it_in_any_of_the_three_spaces() {
        Names names = new Names(K0, K1);
        XmlRuntime rt = runtime(names);
        // before the parse: the namespace urn:x and the local name b exist, the name {urn:x}b does not
        int pre = names.intern("urn:x", "pre");
        int other = names.intern("urn:other", "b");
        String first = "<r xmlns='urn:x' xmlns:n='urn:new'><b/><n:c/><late/>";
        String doc = first + "<b/><n:c/><late/></r>";
        byte[] b = Docs.utf8(doc);
        int[] after = new int[3];
        Tree t = Xml.parse(latched(b, first.length(), () -> {
            after[0] = names.intern("urn:x", "b");      // a new name of two old parts
            after[1] = names.intern("urn:new", "c");    // a new namespace
            after[2] = names.intern("urn:x", "late");   // a new local name
        }), Shape.DOCUMENT, Docs.env(rt, InputLimits.defaults(1L << 30, 1L << 30), new Docs.Counting()));
        for (int c : after) assertThat(c).isGreaterThanOrEqualTo(t.at.names());

        List<Integer> el = elementNames(t);   // r, b, c, late, b, c, late
        assertThat(el.get(1)).isEqualTo(el.get(4));
        assertThat(el.get(2)).isEqualTo(el.get(5));
        assertThat(el.get(3)).isEqualTo(el.get(6));
        // {urn:x}b: both parts engine-wide, the name itself document-local
        assertThat(el.get(1)).isGreaterThanOrEqualTo(Names.LOCAL_BASE);
        assertThat(t.uriCode(el.get(1))).isEqualTo(names.uriCode(pre));
        assertThat(t.localCode(el.get(1))).isEqualTo(names.localCode(other));
        // {urn:new}c: the namespace is document-local, and so the name
        assertThat(t.uriCode(el.get(2))).isGreaterThanOrEqualTo(Names.LOCAL_BASE);
        assertThat(el.get(2)).isGreaterThanOrEqualTo(Names.LOCAL_BASE);
        // {urn:x}late: the local name is document-local
        assertThat(t.localCode(el.get(3))).isGreaterThanOrEqualTo(Names.LOCAL_BASE);
        assertThat(t.uriCode(el.get(3))).isEqualTo(names.uriCode(pre));

        // a program's codes, interned after the parse, resolve to the tree's own
        assertThat(t.codeOf(after[0])).isEqualTo(el.get(1));
        assertThat(t.codeOf(after[1])).isEqualTo(el.get(2));
        assertThat(t.codeOf(after[2])).isEqualTo(el.get(3));
        assertThat(t.uriCodeOf(names.uriCode(after[1]))).isEqualTo(t.uriCode(el.get(2)));
        assertThat(t.localCodeOf(names.localCode(after[2]))).isEqualTo(t.localCode(el.get(3)));
        // codes below the snapshot are themselves; names no node has are −1
        assertThat(t.codeOf(pre)).isEqualTo(pre);
        assertThat(t.uriCodeOf(names.uriCode(pre))).isEqualTo(names.uriCode(pre));
        int absent = names.intern("urn:absent", "nowhere");
        assertThat(t.codeOf(absent)).isEqualTo(-1);
        assertThat(t.uriCodeOf(names.uriCode(absent))).isEqualTo(-1);
        assertThat(t.localCodeOf(names.localCode(absent))).isEqualTo(-1);
        assertThat(t.codeOf(names.intern("urn:x", "nowhere"))).isEqualTo(-1);

        // a later parse, under a later snapshot, uses the engine-wide codes
        Tree u = parse(rt, b);
        List<Integer> later = elementNames(u);
        assertThat(later.get(1)).isEqualTo(after[0]);
        assertThat(later.get(2)).isEqualTo(after[1]);
        assertThat(later.get(3)).isEqualTo(after[2]);
        assertThat(u.codeOf(after[0])).isEqualTo(after[0]);
    }

    @Test
    void the_snapshot_reads_names_before_their_parts_so_every_name_below_it_has_both_parts_below() {
        Names names = new Names(K0, K1);
        for (int i = 0; i < 2000; i++) {
            int c = names.intern("urn:" + i % 37, "l" + i);
            Names.Snapshot s = names.snapshot();
            assertThat(c).isLessThan(s.names());
            for (int n = 0; n < s.names(); n += 97) {
                assertThat(names.uriCode(n)).isLessThan(s.uris());
                assertThat(names.localCode(n)).isLessThan(s.locals());
            }
        }
    }

    @Test
    void a_full_table_returns_minus_one_for_a_new_name_and_its_codes_for_an_old_one() {
        Names few = new Names(K0, K1, 20, 1L << 20);
        int last = 0;
        int i = 0;
        for (; ; i++) {
            int c = few.intern("urn:a", "n" + i);
            if (c < 0) break;
            last = c;
        }
        assertThat(last).isEqualTo(19);
        assertThat(few.intern("urn:a", "n0")).isGreaterThanOrEqualTo(0);
        assertThat(few.intern("urn:a", "n" + (i + 1))).isEqualTo(-1);
        // the bytes bound
        Names small = new Names(K0, K1, 1 << 20, 200);
        int added = 0;
        while (small.intern("urn:b", "x".repeat(20) + added) >= 0) added++;
        assertThat(added).isBetween(1, 10);
        assertThat(small.intern("urn:b", "x".repeat(20) + 0)).isGreaterThanOrEqualTo(0);
    }

    @Test
    void interning_from_one_thread_while_others_parse_leaves_every_tree_as_read() throws Exception {
        Names names = new Names(K0, K1);
        XmlRuntime rt = runtime(names);
        StringBuilder d = new StringBuilder("<r xmlns:p='urn:p'>");
        for (int i = 0; i < 400; i++) d.append("<p:e").append(i % 50).append(" a").append(i % 7).append("='v'/><f").append(i % 30).append("/>");
        d.append("</r>");
        byte[] b = Docs.utf8(d.toString());
        String expected = Docs.dump(parse(runtime(new Names(K0, K1)), b));
        AtomicBoolean stop = new AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            Future<Integer> writer = pool.submit(() -> {
                int n = 0;
                while (!stop.get() && n < 200_000) {
                    names.intern(n % 3 == 0 ? "urn:p" : "urn:q" + n % 11, (n % 2 == 0 ? "e" : "f") + n);
                    n++;
                }
                return n;
            });
            List<Future<Integer>> readers = new ArrayList<>();
            for (int r = 0; r < 4; r++) {
                readers.add(pool.submit(() -> {
                    int ok = 0;
                    for (int k = 0; k < 200; k++) {
                        Tree t = parse(rt, b);
                        if (Docs.dump(t).equals(expected)) ok++;
                    }
                    return ok;
                }));
            }
            for (Future<Integer> f : readers) assertThat(f.get(2, TimeUnit.MINUTES)).isEqualTo(200);
            stop.set(true);
            assertThat(writer.get(2, TimeUnit.MINUTES)).isPositive();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void the_engine_tables_count_only_interning_and_switch_to_the_keyed_hash_under_collisions() {
        Names names = new Names(K0, K1);
        byte[] b = Docs.utf8("<r><a/><b/><c/></r>");
        for (int i = 0; i < 2000; i++) parse(runtime(names), b);
        assertThat(names.sip(0)).isFalse();
        assertThat(names.sip(1)).isFalse();
        assertThat(names.sip(2)).isFalse();
        // local names whose fast hashes share their low bits make the probes pass the bound
        long target = fastLow(Docs.utf8("k0"));
        int found = 0;
        for (long i = 1; found < 3000; i++) {
            byte[] name = Docs.utf8("k" + i);
            if (fastLow(name) == target) {
                names.intern("", "k" + i);
                found++;
            }
        }
        assertThat(names.sip(1)).isTrue();
    }

    private static long fastLow(byte[] b) {
        long h = dev.rail8.xslt.tree.Hashing.fast(b, 0, b.length, K0, K1);
        return (int) (h ^ (h >>> 32)) & 0xFFF;
    }

    @Test
    void a_name_read_where_another_came_before_is_read_whole() {
        // each name follows one that is a prefix of it, or that it is a prefix of, so a guess from the last order is wrong
        String doc = "<r><a/><ab/><a/><ab/><a b='1' bc='2' b:c='3' xmlns:b='u'/><ab bc='4' b='5'/><a\u00e9/><a/><abc/>"
                + "<ab/></r>";
        String expected = "S r\nS a\nE\nS ab\nE\nS a\nE\nS ab\nE\nS a\n  N b=u\n  A b=\"1\"\n  A bc=\"2\"\n"
                + "  A b:c{u}=\"3\"\nE\nS ab\n  A bc=\"4\"\n  A b=\"5\"\nE\nS a\u00e9\nE\nS a\nE\nS abc\nE\nS ab\nE\nE\n";
        for (int round = 0; round < 3; round++) {
            assertThat(Docs.dump(Docs.parse(doc))).as("round %d", round).isEqualTo(expected);
        }
    }
}
