package dev.rail8.runtime.copies;

import dev.rail8.runtime.git.CopiesCache;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * A file's content, whole and immutable: at most {@link #MAX_BYTES}, with its tag, git's blob id of the bytes, and its size.
 *
 * @since 0.1
 */
public final class Content {

    /** The most bytes a file of a copy holds. */
    public static final long MAX_BYTES = 1L << 20;

    private final byte[] bytes;
    /** Computed on first use, on the thread that asks: the copies compute it on threads of their own. */
    private volatile String tag;

    private Content(byte[] bytes) {
        this.bytes = bytes;
    }

    /**
     * The content {@code bytes}, copied.
     *
     * @throws CopyRefused 413 {@code too-large} above {@link #MAX_BYTES}
     */
    public static Content of(byte[] bytes) throws CopyRefused {
        if (bytes.length > MAX_BYTES) throw CopyRefused.tooLarge(MAX_BYTES);
        return new Content(bytes.clone());
    }

    /** {@code bytes} as they are, not copied: the caller hands them over. */
    static Content wrap(byte[] bytes) {
        if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("a file of a copy holds at most " + MAX_BYTES + " bytes");
        return new Content(bytes);
    }

    /** The bytes themselves, which the caller does not change. */
    byte[] raw() {
        return bytes;
    }

    /** The bytes, a copy each time. */
    public byte[] bytes() {
        return bytes.clone();
    }

    /** Git's blob id of the bytes: the path's tag when this is its content at work. */
    public String tag() {
        String known = tag;
        if (known == null) {
            known = CopiesCache.blobId(bytes);
            tag = known;
        }
        return known;
    }

    public long size() {
        return bytes.length;
    }

    /** The bytes as text when they are UTF-8; empty when they are not. */
    public Optional<String> text() {
        try {
            return Optional.of(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString());
        } catch (CharacterCodingException e) {
            return Optional.empty();
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Content that && tag().equals(that.tag());
    }

    @Override
    public int hashCode() {
        return tag().hashCode();
    }

    @Override
    public String toString() {
        return "Content[" + tag() + ", " + bytes.length + " bytes]";
    }
}
