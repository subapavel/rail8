package dev.rail8.core.record;

import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

import org.jspecify.annotations.Nullable;

/**
 * The scheme of the adapter a failure came out of, kept beside the failure and never in it: where the runtime calls an
 * adapter's build, start or send, a failure whose phrase is a component's is stamped with that adapter's scheme, so a
 * screen looks the phrase's texts up under it. The failure itself is left unchanged.
 *
 * <p>A failure is held weakly: a stamp goes when nothing else holds its failure. A failure is told apart by its
 * {@code equals}, which a failure does not override.
 */
public final class Stamps {

    private static final Map<Throwable, String> SCHEMES = Collections.synchronizedMap(new WeakHashMap<>());

    private Stamps() {
    }

    /**
     * Stamps {@code failure} with {@code scheme} when its phrase is a component's and it has no stamp yet: the first adapter
     * it came out of keeps it. A failure without a phrase, or with the platform's, is not stamped.
     *
     * @return {@code failure}
     */
    public static <T extends Throwable> T stamp(T failure, String scheme) {
        if (failure instanceof Phrased phrased && scheme != null && !scheme.isEmpty()) {
            Phrase phrase = phrased.phrase();
            if (phrase != null && Phrase.COMPONENT.equals(phrase.namespace())) SCHEMES.putIfAbsent(failure, scheme);
        }
        return failure;
    }

    /** The scheme {@code failure} was stamped with; null when it has none. */
    public static @Nullable String scheme(@Nullable Throwable failure) {
        return failure == null ? null : SCHEMES.get(failure);
    }

    /** Gives {@code copy} the stamp of {@code original}, when it has one and the copy has none. */
    public static void carry(Throwable original, Throwable copy) {
        String scheme = SCHEMES.get(original);
        if (scheme != null) SCHEMES.putIfAbsent(copy, scheme);
    }
}
