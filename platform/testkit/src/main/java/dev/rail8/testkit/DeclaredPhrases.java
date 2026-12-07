package dev.rail8.testkit;

import dev.rail8.api.adapter.Description;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * The check of a phrase an adapter said against the phrases its description declares, which the contract suite runs on
 * each failure it receives from the adapter. It sees only the phrases the suite's cases reach; the texts case checks every
 * declared template.
 */
final class DeclaredPhrases {

    private DeclaredPhrases() {}

    /**
     * Fails when {@code said}, a well-formed phrase of the component's own namespace, is not declared by {@code d} under its
     * code, or is declared with another template. Checks nothing of a null, a malformed or a platform's phrase, nor of the
     * phrase's cause, which another may have said.
     */
    static void check(Description d, @Nullable Phrase said) {
        if (said == null || said.malformed() || !Phrase.COMPONENT.equals(said.namespace())) return;
        String declared = d.phrases().get(said.code());
        if (declared == null) fail("adapter " + d.type() + " said phrase '" + said.code() + "' it does not declare");
        if (!declared.equals(said.template())) {
            fail("adapter " + d.type() + " said phrase '" + said.code() + "' with the template '" + said.template()
                    + "', not the declared '" + declared + "'");
        }
    }

    /**
     * The phrase {@code failure} says: that of the first {@link Phrased} in its chain of causes, the outermost, or null when
     * there is none or that one carries none. A wrapper that is not {@code Phrased} is looked through.
     */
    static @Nullable Phrase said(@Nullable Throwable failure) {
        List<Throwable> seen = new ArrayList<>();
        for (Throwable t = failure; t != null && !seen.contains(t); t = t.getCause()) {
            if (t instanceof Phrased phrased) return phrased.phrase();
            seen.add(t);
        }
        return null;
    }
}
