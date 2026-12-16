package dev.rail8.xslt;

/**
 * What a run that serialized its result wrote.
 *
 * @param bytes     the number of bytes written to the stream
 * @param mediaType the media type of the output: the media-type parameter, or the output method's own
 */
public record Serialized(long bytes, String mediaType) { }
