package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Keys that differ in the dialect alone, in the flags alone, in one unit of the text, in one unit of a surrogate pair,
 * or in where the same units are split between the flags and the text get different patterns and different hashes.
 * With every hash made equal, each key is still served its own pattern; a chain holds 16, the 17th is served without
 * being cached and is cached once a pattern of its chain was dropped. A key over a limit of the hash is served and not
 * cached.
 */
class KeyCollisionTest {

    private record Key(String pattern, String flags, Dialect dialect) {}

    private static final List<Key> NEAR = List.of(
            new Key("abc", "", Dialect.XPATH), new Key("abc", "", Dialect.XSD10), new Key("abc", "", Dialect.XSD11),
            new Key("abc", "i", Dialect.XPATH), new Key("abc", "ii", Dialect.XPATH), new Key("abc", "s", Dialect.XPATH),
            new Key("abd", "", Dialect.XPATH), new Key("\ud834\udd1e", "", Dialect.XPATH),
            new Key("\ud834\udd1f", "", Dialect.XPATH), new Key("\ud835\udd1e", "", Dialect.XPATH),
            new Key("a", "ix", Dialect.XPATH), new Key("xa", "i", Dialect.XPATH));

    private static Regex served(Regexes regexes, Key k) throws RegexError {
        return regexes.computed(k.pattern(), k.flags(), k.dialect(), Probe.FREE);
    }

    private static void ownPattern(Regex r, Key k) {
        assertThat(r.pattern).isEqualTo(k.pattern());
        assertThat(r.flags).isEqualTo(k.flags());
        assertThat(r.dialect).isEqualTo(k.dialect());
    }

    @Test
    void keysThatDifferInOnePartGetDifferentPatternsAndHashes() throws RegexError {
        Regexes regexes = Caches.make(RegexLimits.defaults(), -1L, null);
        List<Regex> got = new ArrayList<>();
        List<Long> hashes = new ArrayList<>();
        for (Key k : NEAR) {
            Regex r = served(regexes, k);
            ownPattern(r, k);
            got.add(r);
            hashes.add(regexes.hash(k.dialect(), k.flags(), k.pattern()));
        }
        assertThat(got).doesNotHaveDuplicates();
        assertThat(hashes).doesNotHaveDuplicates();
        for (int i = 0; i < NEAR.size(); i++) assertThat(served(regexes, NEAR.get(i))).isSameAs(got.get(i));
        assertThat(regexes.audit()).isNull();
    }

    @Test
    void withEveryHashEqualEachKeyIsServedItsOwnPatternAndAChainHolds16() throws RegexError {
        Regexes probe = Caches.make(RegexLimits.defaults(), 0L, null);
        List<Key> keys = new ArrayList<>(NEAR);
        for (int i = 0; keys.size() < 17; i++) keys.add(new Key("k" + i, "", Dialect.XPATH));
        for (int i = 0; i < 16; i++) served(probe, keys.get(i));
        // a byte bound the 16 fit in, and the automata of one of them do not
        Regexes regexes = Caches.make(Caches.limits(1024, probe.bytes() - 128 + 256), 0L, null);
        List<Regex> cached = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            Regex r = served(regexes, keys.get(i));
            ownPattern(r, keys.get(i));
            assertThat(regexes.holds(r)).isTrue();
            cached.add(r);
        }
        for (int i = 0; i < 16; i++) assertThat(served(regexes, keys.get(i))).isSameAs(cached.get(i));
        Key last = keys.get(16);
        Regex seventeenth = served(regexes, last);
        ownPattern(seventeenth, last);
        assertThat(regexes.holds(seventeenth)).isFalse();
        assertThat(regexes.cached()).isEqualTo(16);
        // the automata of the newest pass the byte bound, which drops the oldest
        RegexRun run = Probe.run();
        run.force = RegexRun.FORCE_DFA;
        cached.getLast().matches("abc", run);
        assertThat(regexes.holds(cached.getFirst())).isFalse();
        Regex now = served(regexes, last);
        ownPattern(now, last);
        assertThat(regexes.holds(now)).isTrue();
        assertThat(regexes.audit()).isNull();
    }

    @Test
    void aKeyOverALimitOfTheHashIsServedAndNotCached() throws RegexError {
        Regexes regexes = Caches.make(RegexLimits.defaults(), -1L, null);
        String flags = "i".repeat(Regexes.MAX_FLAGS + 1);
        Regex a = regexes.computed("abc", flags, Dialect.XPATH, Probe.FREE);
        Regex b = regexes.computed("abc", flags, Dialect.XPATH, Probe.FREE);
        assertThat(a.flags).isEqualTo(flags);
        assertThat(b).isNotSameAs(a);
        assertThat(regexes.holds(a)).isFalse();
        assertThat(regexes.cached()).isZero();
        Regex atTheLimit = regexes.computed("abc", "i".repeat(Regexes.MAX_FLAGS), Dialect.XPATH, Probe.FREE);
        assertThat(regexes.holds(atTheLimit)).isTrue();
    }
}
