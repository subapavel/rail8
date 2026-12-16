package dev.rail8.jq.internal.value;

import static java.nio.charset.StandardCharsets.UTF_8;

import dev.rail8.jq.internal.json.Printer;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.value.JqString;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A string built at run time, such as jq's error texts: UTF-8 bytes {@code [0, length)} of {@code bytes}. Public only
 * so the kind can permit it.
 *
 * <p>A string made by an append in a loop that owns its run sits in a buffer that records how far it is filled and the
 * owner it carries. A later append under the same owner may write past the string's end in that buffer, without a
 * copy, but only while the string ends where the buffer is filled: then no other string reads those bytes. Each append
 * returns a new string and leaves the bytes {@code [0, length)} of every string as they were, so a string, once made,
 * never changes. Only an append asks for the buffer; the string is never {@link dev.rail8.jq.query.run.Owned}.
 */
public final class BuiltString implements JqString {
  private final byte[] bytes;
  private final int length;

  /** The buffer {@code bytes} belongs to, for a string an append may grow; null for any other string. */
  private final Buffer buffer;

  private BuiltString(byte[] bytes, int length, Buffer buffer) {
    this.bytes = bytes;
    this.length = length;
    this.buffer = buffer;
  }

  /** The string of {@code text}'s UTF-8 bytes. */
  public static BuiltString of(String text) {
    return of(text.getBytes(UTF_8));
  }

  /** The string of {@code utf8}, well-formed UTF-8 that it keeps: the caller never writes the array again. */
  public static BuiltString of(byte[] utf8) {
    return new BuiltString(utf8, utf8.length, null);
  }

  /**
   * The string of the bytes {@code [0, length)} of {@code buffer}, well-formed UTF-8, in a buffer filled to {@code
   * length} that carries {@code o}: the caller writes the array again only through {@link #append}.
   */
  public static BuiltString owned(byte[] buffer, int length, Owner o) {
    return new BuiltString(buffer, length, new Buffer(o, length));
  }

  /**
   * Whether an append under {@code o} may write past this string's end without a copy: its buffer carries {@code o}
   * and is filled exactly to this string's end.
   */
  public boolean grows(Owner o) {
    return buffer != null && buffer.owner == o && buffer.fill == length;
  }

  /** The number of bytes this string's array holds, its end and the room after it. */
  public int capacity() {
    return bytes.length;
  }

  /**
   * This string followed by {@code tail}, written past this string's end in its own array, which has the room: only for
   * a string that {@link #grows} under its buffer's owner. The bytes are written first and the buffer's fill last, and
   * the result is a new string over the same buffer; this one keeps its length, so it never changes.
   */
  public BuiltString append(MemorySegment tail) {
    int n = (int) tail.byteSize();
    MemorySegment.copy(tail, ValueLayout.JAVA_BYTE, 0, bytes, length, n);
    buffer.fill = length + n;
    return new BuiltString(bytes, length + n, buffer);
  }

  /** jq's compact text, re-escaped as jq does. */
  @Override
  public String toJson() {
    return Printer.json(this);
  }

  /** The array holding the UTF-8 bytes, {@code [0, byteLength())} of it, which are never written again. */
  public byte[] bytes() {
    return bytes;
  }

  /** The number of UTF-8 bytes. */
  public int byteLength() {
    return length;
  }

  @Override
  public String value() {
    return new String(bytes, 0, length, UTF_8);
  }

  /** A read-only slice of the bytes, without a copy. */
  @Override
  public MemorySegment utf8() {
    return MemorySegment.ofArray(bytes).asSlice(0, length).asReadOnly();
  }

  /**
   * The buffer of a string an append may grow: the owner it carries, stamped once, and how far its array is filled,
   * written only by an append under that owner.
   */
  private static final class Buffer {
    private final Owner owner;
    private int fill;

    Buffer(Owner owner, int fill) {
      this.owner = owner;
      this.fill = fill;
    }
  }
}
