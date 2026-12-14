package dev.rail8.xslt.xml;

/**
 * The bounds of one input; every one is finite.
 *
 * @param maxBytes    source bytes read from the stream ({@code BYTES})
 * @param treeBytes   source bytes read on the tree path ({@code TREE}); not applied by {@link Xml#scan}
 * @param depth       open elements, and the nesting of groups in a content model ({@code DEPTH})
 * @param attributes  one element's attributes: written, defaulted and namespace declarations together ({@code ATTRIBUTES})
 * @param nameBytes   the UTF-8 bytes of one name as written ({@code NAME})
 * @param entityBytes replacement text entered, per document ({@code ENTITY})
 * @param entityDepth entity references in progress ({@code ENTITY})
 * @param tokenBytes  the bytes of one token that must be whole in the window; text is exempt ({@code TOKEN}). On the tree
 *                    path {@code treeBytes} takes its place.
 */
public record InputLimits(long maxBytes, long treeBytes, int depth, int attributes, long nameBytes,
                          long entityBytes, int entityDepth, long tokenBytes) {

    /** The largest window: one token is at most this many bytes, whatever the limits say. */
    public static final long MAX_TOKEN = Integer.MAX_VALUE - 64L;

    public InputLimits {
        if (maxBytes < 0 || treeBytes < 0 || depth < 1 || attributes < 0 || nameBytes < 1 || entityBytes < 0
                || entityDepth < 0 || tokenBytes < 1) {
            throw new IllegalArgumentException("a limit is out of range");
        }
    }

    /** The engine's defaults under a flow's maximum body and the store's tree limit; tokens of 16 MiB for a scan. */
    public static InputLimits defaults(long maxBytes, long treeBytes) {
        return new InputLimits(maxBytes, treeBytes, 1_000, 10_000, 64L << 10, 1L << 20, 16, 16L << 20);
    }
}
