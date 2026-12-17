package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A lookup that read a chain's head and is continued after inserts, drops, a doubling of the index and a repair ends
 * within 16 patterns and returns a pattern of the asked key or none; on a chain longer than 16 it stops at the 16th.
 */
class StalledLookupTest {

    private static final long HASH = 0;

    @Test
    void aWalkContinuedAfterTheCacheChangedEndsAndIsRight() throws RegexError {
        Caches.Cut cut = new Caches.Cut(5);
        int[] armed = {-1};
        Regexes regexes = Caches.make(Caches.limits(12, RegexLimits.defaults().cacheBytes()), 0L, point -> {
            if (point == armed[0]) {
                armed[0] = -1;
                throw cut;
            }
        });
        for (int i = 0; i < 6; i++) regexes.computed("a" + i, "", Dialect.XPATH, Probe.FREE);
        Regex stalled = regexes.head(HASH);
        assertThat(stalled.pattern).isEqualTo("a5");
        // inserts, a doubling of the index, drops, a cut-short insert and the repair after it
        for (int i = 0; i < 14; i++) regexes.computed("b" + i, "", Dialect.XPATH, Probe.FREE);
        armed[0] = 5;
        try {
            regexes.computed("c", "", Dialect.XPATH, Probe.FREE);
        } catch (Caches.Cut expected) {
            // the repair comes with the next call
        }
        regexes.computed("d", "", Dialect.XPATH, Probe.FREE);
        assertThat(regexes.audit()).isNull();
        List<String> asked = new ArrayList<>();
        for (int i = 0; i < 6; i++) asked.add("a" + i);
        for (int i = 0; i < 14; i++) asked.add("b" + i);
        asked.addAll(List.of("c", "d", "none"));
        for (String k : asked) {
            Regex r = Regexes.walk(stalled, HASH, Dialect.XPATH, "", k);
            if (r != null) assertThat(r.pattern).isEqualTo(k);
        }
        assertThat(Regexes.walk(stalled, HASH, Dialect.XPATH, "", "a5")).isSameAs(stalled);
    }

    @Test
    void aWalkStopsAtThe16thPatternOfALongerChain() throws RegexError {
        Regexes regexes = Caches.make(RegexLimits.defaults(), 0L, null);
        List<Regex> chain = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            Regex r = Regex.compile("e" + i, "", Dialect.XPATH, HASH, regexes, false, new Ctx(Probe.FREE, RegexLimits.defaults()));
            if (!chain.isEmpty()) chain.getLast().next = r;
            chain.add(r);
        }
        for (int i = 0; i < 16; i++) assertThat(Regexes.walk(chain.getFirst(), HASH, Dialect.XPATH, "", "e" + i)).isSameAs(chain.get(i));
        for (int i = 16; i < 40; i++) assertThat(Regexes.walk(chain.getFirst(), HASH, Dialect.XPATH, "", "e" + i)).isNull();
    }
}
