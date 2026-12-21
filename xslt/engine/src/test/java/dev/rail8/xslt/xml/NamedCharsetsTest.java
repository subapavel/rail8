package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.run.Limit;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/** How {@link XmlRuntime#named} looks up and initializes a charset the first time in the JVM that one is named. */
class NamedCharsetsTest {

    /** Every other charset of the JDK, from the first ({@code half} 0) or the second (1): each test names its own. */
    private static List<Charset> half(int half) {
        List<Charset> out = new ArrayList<>();
        int i = 0;
        for (Charset c : Charset.availableCharsets().values()) if (i++ % 2 == half) out.add(c);
        return out;
    }

    /** The threads of the JVM that look a charset up. */
    private static List<Thread> helpersAlive() {
        List<Thread> alive = new ArrayList<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("rail8-xslt-charset")) alive.add(t);
        return alive;
    }

    @Test
    void the_first_uses_of_a_charset_at_once_start_one_thread_that_none_outlives() throws InterruptedException {
        XmlRuntime.forgetForTest();
        int start = XmlRuntime.helpers();
        int fresh = 0;
        for (Charset c : half(0)) {
            List<String> spellings = new ArrayList<>(List.of(c.name(), c.name().toLowerCase(Locale.ROOT),
                    c.name().toUpperCase(Locale.ROOT)));
            spellings.addAll(c.aliases());
            int before = XmlRuntime.helpers();
            CountDownLatch go = new CountDownLatch(1);
            Charset[] got = new Charset[16];
            Thread[] threads = new Thread[got.length];
            for (int i = 0; i < got.length; i++) {
                int n = i;
                threads[i] = Thread.ofVirtual().start(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    got[n] = XmlRuntime.named(spellings.get(n % spellings.size()));
                });
            }
            go.countDown();
            for (Thread t : threads) t.join();
            int started = XmlRuntime.helpers() - before;
            assertThat(started).as(c.name()).isBetween(0, 1);
            fresh += started;
            for (Charset g : got) assertThat(g).as(c.name()).isEqualTo(c);
            assertThat(helpersAlive()).as(c.name()).isEmpty();
        }
        assertThat(fresh).isPositive();
        assertThat(XmlRuntime.helpers() - start).isLessThanOrEqualTo(Charset.availableCharsets().size());
    }

    @Test
    void the_table_of_names_holds_every_name_and_alias_of_the_jdks_charsets_and_no_other() {
        int names = 0;
        for (Charset c : Charset.availableCharsets().values()) {
            String own = c.name().toLowerCase(Locale.ROOT);
            assertThat(CharsetNames.canonical(own)).isEqualTo(own);
            names++;
            for (String a : c.aliases()) {
                assertThat(CharsetNames.canonical(a.toLowerCase(Locale.ROOT))).as(a).isEqualTo(own);
                names++;
            }
        }
        assertThat(CharsetNames.TABLE.split(" ", -1)).hasSize(names + 1);
        assertThat(CharsetNames.canonical("utf")).isNull();
        assertThat(CharsetNames.canonical("8")).isNull();
    }

    @Test
    void a_name_the_jdk_has_no_charset_by_starts_no_thread_and_is_not_kept() {
        XmlRuntime.named("UTF-8");
        int helpers = XmlRuntime.helpers();
        int kept = XmlRuntime.kept();
        for (String name : List.of("no-such-charset", "x".repeat(100_000), "UTF-8\u0000", "../UTF-8", " UTF-8", "",
                "utf-8-but-not")) {
            assertThat(XmlRuntime.named(name)).as(name).isNull();
        }
        assertThat(XmlRuntime.helpers()).isEqualTo(helpers);
        assertThat(XmlRuntime.kept()).isEqualTo(kept);
    }

    @Test
    void a_name_in_the_table_that_this_runtime_has_no_charset_by_is_an_unknown_encoding() {
        assertThat(XmlRuntime.readied("x-no-runtime-has-this-charset")).isNull();
    }

    @Test
    void an_interrupt_while_a_charset_is_initialized_cancels_the_wait_and_the_thread_finishes_for_the_next() {
        XmlRuntime.forgetForTest();
        int cancelled = 0;
        for (Charset c : half(1)) {
            int before = XmlRuntime.helpers();
            Thread.currentThread().interrupt();
            try {
                assertThat(XmlRuntime.named(c.name())).isEqualTo(c);
            } catch (Limit l) {
                assertThat(l.code()).isEqualTo("CANCELLED");
                cancelled++;
            }
            assertThat(Thread.interrupted()).as("the interrupt stays set").isTrue();
            // the next use waits for the same thread, which finished its work
            assertThat(XmlRuntime.named(c.name())).isEqualTo(c);
            assertThat(XmlRuntime.helpers() - before).isBetween(0, 1);
            assertThat(helpersAlive()).isEmpty();
        }
        assertThat(cancelled).isPositive();
    }

    @Test
    void a_name_an_interrupted_thread_asks_for_again_needs_no_new_thread() {
        Charset c = Charset.forName("UTF-16LE");
        XmlRuntime.named(c.name());
        int helpers = XmlRuntime.helpers();
        Thread.currentThread().interrupt();
        // a charset already initialized is no wait
        assertThat(XmlRuntime.named("utf-16le")).isEqualTo(c);
        assertThat(Thread.interrupted()).isTrue();
        assertThat(XmlRuntime.helpers()).isEqualTo(helpers);
    }
}
