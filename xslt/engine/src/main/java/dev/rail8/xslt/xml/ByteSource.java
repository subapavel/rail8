package dev.rail8.xslt.xml;

import java.io.InputStream;
import java.util.function.Supplier;

/**
 * The bytes of one input. {@code open} gives a fresh stream from the first byte each time it is called; {@code size} is the
 * number of bytes when known, −1 otherwise; {@code systemId} names the input in the tree and is never opened.
 */
public record ByteSource(Supplier<InputStream> open, long size, String systemId) { }
