package dev.rail8.xslt.regex;

import java.util.ArrayList;
import java.util.List;

/**
 * A parsed replacement string of {@code fn:replace}: a list of parts, each a text or a group. {@code \\} stands for a
 * backslash, {@code \$} for a dollar sign, and {@code $} followed by digits for a group: the first digit always, each
 * further digit while the number stays at or below the group count. A group above the count stands for the empty string.
 * Immutable.
 */
public final class Replacement {

    private final int[] groups;
    private final String[] texts;
    private final boolean usesGroups;

    private Replacement(int[] groups, String[] texts) {
        this.groups = groups;
        this.texts = texts;
        boolean any = false;
        for (int g : groups) any |= g > 0;
        this.usesGroups = any;
    }

    /** Parses {@code replacement}; {@code literal} is true under the {@code q} flag. Throws REPLACEMENT when it is wrong. */
    public static Replacement parse(String replacement, boolean literal, int groupCount) throws RegexError {
        if (literal) return new Replacement(new int[] {-1}, new String[] {replacement});
        List<String> texts = new ArrayList<>();
        Ints groups = new Ints(8);
        StringBuilder text = new StringBuilder();
        int n = replacement.length();
        int i = 0;
        while (i < n) {
            char c = replacement.charAt(i);
            if (c == '\\') {
                char d = i + 1 < n ? replacement.charAt(i + 1) : 0;
                if (d != '\\' && d != '$') {
                    throw new RegexError(RegexError.Kind.REPLACEMENT,
                            "a backslash in a replacement string is followed by \\ or $", i);
                }
                text.append(d);
                i += 2;
            } else if (c == '$') {
                if (i + 1 >= n || !isDigit(replacement.charAt(i + 1))) {
                    throw new RegexError(RegexError.Kind.REPLACEMENT,
                            "a dollar sign in a replacement string is followed by a digit", i);
                }
                int g = replacement.charAt(i + 1) - '0';
                i += 2;
                while (i < n && isDigit(replacement.charAt(i)) && g * 10 + (replacement.charAt(i) - '0') <= groupCount) {
                    g = g * 10 + (replacement.charAt(i) - '0');
                    i++;
                }
                if (!text.isEmpty()) {
                    texts.add(text.toString());
                    groups.add(-1);
                    text.setLength(0);
                }
                if (g <= groupCount) {
                    texts.add(null);
                    groups.add(g);
                }
            } else {
                text.append(c);
                i++;
            }
        }
        if (!text.isEmpty()) {
            texts.add(text.toString());
            groups.add(-1);
        }
        return new Replacement(groups.toArray(), texts.toArray(new String[0]));
    }

    private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }

    /** False when no part is a group above 0. */
    public boolean usesGroups() { return usesGroups; }

    /** The number of parts. */
    public int parts() { return groups.length; }

    /** -1 for a text part, else the group, 0 to the group count. */
    public int group(int part) { return groups[part]; }

    /** The text of a text part. */
    public String text(int part) { return texts[part]; }
}
