package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The keyed hash spreads keys that differ in a regular way: under 1 000 process keys drawn from a fixed seed, 1 024 keys
 * of each of four families fill no chain beyond 12 in an index of 1 024 slots. The hash and the slot are those of a
 * slow model of their definition: NH over the words of the key's message under the process key, the mixing step, and
 * the top bits of the hash times the odd multiplier.
 */
class KeyedHashSpreadTest {

    private record Key(Dialect dialect, String flags, String pattern) {}

    /** The four families: a running number as suffix, equal String.hashCode, one unit changed, flags and dialects. */
    private static List<List<Key>> families() {
        List<Key> running = new ArrayList<>();
        for (int i = 0; i < 1024; i++) running.add(new Key(Dialect.XPATH, "", "item-" + i));
        List<Key> equalHash = new ArrayList<>();
        for (int i = 0; i < 1024; i++) {
            StringBuilder s = new StringBuilder();
            for (int b = 0; b < 10; b++) s.append((i >> b & 1) == 0 ? "Aa" : "BB");
            equalHash.add(new Key(Dialect.XPATH, "", s.toString()));
        }
        assertThat(equalHash.stream().map(k -> k.pattern().hashCode()).distinct().count()).isOne();
        List<Key> oneUnit = new ArrayList<>();
        String base = "[a-z]+@[a-z]+\\.(com|org|net)-0123456789-abcdefghijklmnopqrstuvwxyz";
        for (int at = 0; at < 64; at++) {
            for (int v = 0; v < 16; v++) {
                char[] c = base.toCharArray();
                c[at] = (char) ('A' + v);
                oneUnit.add(new Key(Dialect.XPATH, "", new String(c)));
            }
        }
        List<Key> flags = new ArrayList<>();
        Dialect[] dialects = Dialect.values();
        for (int i = 0; i < 1024; i++) {
            StringBuilder f = new StringBuilder();
            for (int b = 0; b < 5; b++) f.append("imsx".charAt(i >> 2 * b & 3));
            flags.add(new Key(dialects[i % dialects.length], f.toString(), "abc"));
        }
        return List.of(running, equalHash, oneUnit, flags);
    }

    @Test
    void noFamilyFillsAChainBeyond12() {
        List<List<Key>> families = families();
        Random seeds = new Random(20_261_217L);
        int worst = 0;
        for (int k = 0; k < 1000; k++) {
            long seed = seeds.nextLong();
            Regexes regexes = new Regexes(RegexLimits.defaults(), Caches.key(seed), Caches.mult(seed), -1L, null);
            for (List<Key> family : families) {
                int[] chains = new int[1024];
                for (Key key : family) {
                    int s = regexes.slot(regexes.hash(key.dialect(), key.flags(), key.pattern()), 1024);
                    worst = Math.max(worst, ++chains[s]);
                }
            }
        }
        assertThat(worst).isLessThanOrEqualTo(12);
    }

    /** The hash by its definition, word by word. */
    private static long model(int[] key, Dialect dialect, String flags, String pattern) {
        List<Integer> words = new ArrayList<>();
        words.add(flags.length() + (dialect.ordinal() << 16));
        words.add(pattern.length());
        for (String part : new String[] {flags, pattern}) {
            for (int i = 0; i < part.length(); i += 2) {
                int lo = part.charAt(i);
                int hi = i + 1 < part.length() ? part.charAt(i + 1) : 0;
                words.add(lo | hi << 16);
            }
        }
        if (words.size() % 2 == 1) words.add(0);
        long sum = 0;
        for (int i = 0; i < words.size(); i += 2) {
            long a = (words.get(i) + (long) key[i]) % (1L << 32);
            long b = (words.get(i + 1) + (long) key[i + 1]) % (1L << 32);
            if (a < 0) a += 1L << 32;
            if (b < 0) b += 1L << 32;
            sum += a * b;
        }
        long h = sum;
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }

    @Test
    void theHashAndTheSlotAreThoseOfTheirDefinition() {
        Random rnd = new Random(7);
        List<Key> keys = new ArrayList<>();
        for (List<Key> family : families()) keys.addAll(family.subList(0, 64));
        keys.add(new Key(Dialect.XPATH, "", ""));
        keys.add(new Key(Dialect.XSD11, "i", ""));
        keys.add(new Key(Dialect.XPATH, "", "\ud834\udd1e"));
        keys.add(new Key(Dialect.XPATH, "q".repeat(Regexes.MAX_FLAGS), "z".repeat(Regexes.MAX_PATTERN)));
        for (int n = 0; n < 200; n++) {
            char[] p = new char[rnd.nextInt(40)];
            for (int i = 0; i < p.length; i++) p[i] = (char) rnd.nextInt(0x10000);
            char[] f = new char[rnd.nextInt(5)];
            for (int i = 0; i < f.length; i++) f[i] = "imsxq".charAt(rnd.nextInt(5));
            keys.add(new Key(Dialect.values()[rnd.nextInt(Dialect.values().length)], new String(f), new String(p)));
        }
        long seed = 99;
        int[] key = Caches.key(seed);
        long mult = Caches.mult(seed);
        Regexes regexes = new Regexes(RegexLimits.defaults(), key, mult, -1L, null);
        for (Key k : keys) {
            long h = model(key, k.dialect(), k.flags(), k.pattern());
            assertThat(regexes.hash(k.dialect(), k.flags(), k.pattern())).as(k.toString()).isEqualTo(h);
            for (int bits = 3; bits <= 20; bits++) {
                assertThat(regexes.slot(h, 1 << bits)).isEqualTo((int) ((h * mult) >>> (64 - bits)));
            }
        }
    }
}
