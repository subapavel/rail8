package dev.rail8.core.key;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The names people give objects, their descriptions, the fold that decides whether two names are the same, and the key segment
 * a name gives.
 *
 * <ul>
 *   <li>A <b>name</b> is trimmed and put in Unicode NFC, then holds 1 to {@value #MAX_NAME} characters (code points) and no
 *   control character (Cc), format character (Cf) or unpaired surrogate.</li>
 *   <li>A <b>description</b> is trimmed and put in NFC; an empty one is none. It holds at most {@value #MAX_DESCRIPTION}
 *   characters, and no control character but a line feed, no format character and no unpaired surrogate.</li>
 *   <li>The <b>fold</b> of a name is its NFKC form, lower-cased with {@link Locale#ROOT}, each run of white space one space,
 *   trimmed: two names are the same name when their folds are equal.</li>
 *   <li>The <b>slug</b> of a name is a key segment: NFKD with its marks dropped, lower-cased, each run of characters outside
 *   {@code [a-z0-9]} one {@code -}, without a {@code -} at either end, cut to {@value #MAX_SLUG} characters; a slug that would
 *   not start with a letter, or a first segment that is a reserved word, starts with {@code x-}.</li>
 * </ul>
 *
 * <p>Pure: no state, no I/O. A refusal is an {@link IllegalArgumentException} saying the rule it breaks, never quoting the text.
 *
 * @since 0.4
 */
public final class Names {

    /** The most characters a name holds. */
    public static final int MAX_NAME = 100;
    /** The most characters a description holds. */
    public static final int MAX_DESCRIPTION = 1_000;
    /** The most characters of a slug. */
    public static final int MAX_SLUG = 40;

    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern NOT_SLUG = Pattern.compile("[^a-z0-9]+");
    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}]+");

    private Names() {}

    /**
     * {@code text} as a name: trimmed and in NFC.
     *
     * @throws IllegalArgumentException when it is empty once trimmed, longer than {@value #MAX_NAME} characters, or holds a
     *                                  control or format character or an unpaired surrogate
     */
    public static String name(String text) {
        Objects.requireNonNull(text, "name");
        String name = Normalizer.normalize(text.strip(), Normalizer.Form.NFC);
        int length = name.codePointCount(0, name.length());
        if (length < 1 || length > MAX_NAME) throw new IllegalArgumentException("a name holds 1 to " + MAX_NAME + " characters");
        refuseHidden(name, false, "a name");
        return name;
    }

    /**
     * {@code text} as a description: trimmed and in NFC, or none when it is null or empty once trimmed.
     *
     * @throws IllegalArgumentException when it is longer than {@value #MAX_DESCRIPTION} characters, or holds a control character
     *                                  other than a line feed, a format character or an unpaired surrogate
     */
    public static Optional<String> description(String text) {
        if (text == null) return Optional.empty();
        String description = Normalizer.normalize(text.strip(), Normalizer.Form.NFC);
        if (description.isEmpty()) return Optional.empty();
        if (description.codePointCount(0, description.length()) > MAX_DESCRIPTION) {
            throw new IllegalArgumentException("a description holds at most " + MAX_DESCRIPTION + " characters");
        }
        refuseHidden(description, true, "a description");
        return Optional.of(description);
    }

    /** The fold of the name {@code name}: two names are the same when their folds are equal. */
    public static String fold(String name) {
        Objects.requireNonNull(name, "name");
        String folded = Normalizer.normalize(name, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return SPACES.matcher(folded).replaceAll(" ").strip();
    }

    /**
     * The key segment the name {@code name} gives, before any suffix that makes it free: a first segment ({@code first}) that is
     * a reserved word starts with {@code x-}, as does any slug that would not start with a letter.
     */
    public static String slug(String name, boolean first) {
        Objects.requireNonNull(name, "name");
        String plain = MARKS.matcher(Normalizer.normalize(name, Normalizer.Form.NFKD)).replaceAll("").toLowerCase(Locale.ROOT);
        String slug = trimDashes(NOT_SLUG.matcher(plain).replaceAll("-"));
        if (slug.isEmpty() || !Character.isLetter(slug.charAt(0)) || first && Keys.RESERVED_FIRST.contains(slug)) slug = "x-" + slug;
        return trimDashes(slug.length() > MAX_SLUG ? slug.substring(0, MAX_SLUG) : slug);
    }

    private static String trimDashes(String text) {
        int from = 0;
        int to = text.length();
        while (from < to && text.charAt(from) == '-') from++;
        while (to > from && text.charAt(to - 1) == '-') to--;
        return text.substring(from, to);
    }

    private static void refuseHidden(String text, boolean lineFeeds, String what) {
        for (int i = 0; i < text.length(); ) {
            int c = text.codePointAt(i);
            int type = Character.getType(c);
            if (type == Character.SURROGATE) throw new IllegalArgumentException(what + " holds no unpaired surrogate");
            if (type == Character.FORMAT) throw new IllegalArgumentException(what + " holds no format character");
            if (type == Character.CONTROL && !(lineFeeds && c == '\n')) throw new IllegalArgumentException(what + " holds no control character");
            i += Character.charCount(c);
        }
    }
}
