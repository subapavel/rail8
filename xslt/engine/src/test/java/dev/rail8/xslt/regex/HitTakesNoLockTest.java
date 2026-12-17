package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * A hit takes no lock and writes nothing that threads share: it returns while another thread holds the monitor of the
 * cache and the pattern's claim, and the fields of the cache and the cache fields of the pattern are the same after it.
 */
class HitTakesNoLockTest {

    private static Object read(Field f, Object o) {
        try {
            f.setAccessible(true);
            Object v = f.get(o);
            return v == null || v instanceof Number || v instanceof Boolean ? v : System.identityHashCode(v);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    private static List<Object> fields(Regexes regexes, Regex r) throws NoSuchFieldException {
        List<Object> out = new ArrayList<>();
        for (Field f : Regexes.class.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) out.add(f.getName() + "=" + read(f, regexes));
        }
        for (String name : List.of("next", "newer", "arrival", "counted")) {
            out.add(name + "=" + read(Regex.class.getDeclaredField(name), r));
        }
        return out;
    }

    @Test
    void aHitReturnsWhileBothMonitorsAreHeldAndWritesNothing() throws Exception {
        Regexes regexes = new Regexes(RegexLimits.defaults());
        for (int i = 0; i < 20; i++) regexes.computed("p" + i, "", Dialect.XPATH, Probe.FREE);
        Regex r = regexes.computed("[a-z]+@x", "i", Dialect.XPATH, Probe.FREE);
        Field claim = Regex.class.getDeclaredField("claim");
        claim.setAccessible(true);
        List<Object> before = fields(regexes, r);
        AtomicReference<Regex> hit = new AtomicReference<>();
        synchronized (regexes) {
            synchronized (claim.get(r)) {
                Thread t = Thread.ofPlatform().start(() -> {
                    try {
                        hit.set(regexes.computed("[a-z]+@x", "i", Dialect.XPATH, Probe.FREE));
                    } catch (RegexError e) {
                        throw new AssertionError(e);
                    }
                });
                // A thread that has returned from the lookup and is ending waits for its own monitor, which
                // Thread.start holds while it starts the thread: that state is BLOCKED too, and is not the hit's. The
                // state is read before the hit, so a BLOCKED read while the hit is still unset is the lookup's own.
                while (t.isAlive()) {
                    Thread.State state = t.getState();
                    if (hit.get() != null) break;
                    assertThat(state).as("the hit waits for a monitor").isNotEqualTo(Thread.State.BLOCKED);
                    Thread.onSpinWait();
                }
            }
        }
        assertThat(hit.get()).isSameAs(r);
        assertThat(fields(regexes, r)).isEqualTo(before);
    }
}
