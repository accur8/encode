package io.accur8.encode;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** The bytes a writer has written so far. */
public final class Buf {
  private byte[] a;
  private int n = 0;
  // The chars of the string being written: a loop over an array is several times faster than one over a String.
  private char[] scratch = new char[64];

  public Buf() {
    this(64);
  }

  public Buf(int initial) {
    a = new byte[Math.max(initial, 16)];
  }

  public int length() {
    return n;
  }

  /** Nothing is written: the Buf is used again for the next message, with the room it has grown to. */
  public void reset() {
    n = 0;
  }

  public byte[] toByteArray() {
    return Arrays.copyOf(a, n);
  }

  @Override
  public String toString() {
    return new String(a, 0, n, StandardCharsets.UTF_8);
  }

  private void room(int more) {
    if (a.length - n < more) a = Arrays.copyOf(a, Math.max(a.length * 2, n + more));
  }

  public void put(int b) {
    room(1);
    a[n++] = (byte) b;
  }

  public void put(int b0, int b1) {
    room(2);
    a[n] = (byte) b0;
    a[n + 1] = (byte) b1;
    n += 2;
  }

  public void put(byte[] bytes) {
    put(bytes, 0, bytes.length);
  }

  public void put(byte[] bytes, int from, int count) {
    room(count);
    System.arraycopy(bytes, from, a, n, count);
    n += count;
  }

  /** The byte at {@code at} becomes b. */
  public void set(int at, int b) {
    a[at] = (byte) b;
  }

  /** v in {@code size} bytes, the high byte first. */
  public void putBigEndian(long v, int size) {
    room(size);
    for (int shift = (size - 1) * 8; shift >= 0; shift -= 8) a[n++] = (byte) (v >>> shift);
  }

  /** Text that is ASCII, as a number's digits are. */
  public void putAscii(String s) {
    int count = s.length();
    room(count);
    for (int i = 0; i < count; i++) a[n++] = (byte) s.charAt(i);
  }

  /** Room for k bytes that are written later, by set: the answer is where they are. */
  int reserve(int k) {
    room(k);
    int at = n;
    n += k;
    return at;
  }

  /** The bytes from {@code from} to the end move by {@code by} places, toward the end when by is more than zero. */
  void shift(int from, int by) {
    if (by > 0) room(by);
    System.arraycopy(a, from, a, from + by, n - from);
    n += by;
  }

  /** v in {@code size} bytes at {@code at}, the high byte first. */
  void setBigEndian(int at, long v, int size) {
    for (int k = 0; k < size; k++) a[at + k] = (byte) (v >>> ((size - 1 - k) * 8));
  }

  /** v in decimal. */
  public void putDecimal(long v) {
    if (v == Long.MIN_VALUE) {
      putAscii("-9223372036854775808");
      return;
    }
    room(20);
    long x = v;
    if (v < 0) {
      a[n++] = '-';
      x = -v;
    }
    int digits = 1;
    for (long t = x; t >= 10; t /= 10) digits++;
    int p = n + digits;
    n = p;
    for (; digits > 0; digits--) {
      a[--p] = (byte) ('0' + (x % 10));
      x /= 10;
    }
  }

  /** v, which is zero or more, in {@code width} decimal digits, zeros before. */
  void putDigits(int v, int width) {
    room(width);
    int x = v;
    int p = n + width;
    n = p;
    for (int k = 0; k < width; k++) {
      a[--p] = (byte) ('0' + (x % 10));
      x /= 10;
    }
  }

  /** The chars of s, in an array that is good until the next call. */
  char[] chars(String s) {
    int count = s.length();
    if (scratch.length < count) scratch = new char[Math.max(count, scratch.length * 2)];
    s.getChars(0, count, scratch, 0);
    return scratch;
  }

  /**
   * s in UTF-8: the answer is how many bytes. Half of a surrogate pair with no other half is written as U+FFFD.
   */
  public int putUtf8(String s) {
    int start = n;
    putUtf8(chars(s), 0, s.length());
    return n - start;
  }

  /** The chars from {@code from} up to {@code to} in UTF-8. */
  void putUtf8(char[] cs, int from, int to) {
    room((to - from) * 3);
    byte[] out = a;
    int p = n;
    int i = from;
    while (i < to && cs[i] < 0x80) out[p++] = (byte) cs[i++];
    for (; i < to; i++) {
      char c = cs[i];
      if (c < 0x80) out[p++] = (byte) c;
      else if (c < 0x800) {
        out[p++] = (byte) (0xc0 | (c >> 6));
        out[p++] = (byte) (0x80 | (c & 0x3f));
      } else if (Character.isHighSurrogate(c) && i + 1 < to && Character.isLowSurrogate(cs[i + 1])) {
        int cp = Character.toCodePoint(c, cs[i + 1]);
        out[p++] = (byte) (0xf0 | (cp >> 18));
        out[p++] = (byte) (0x80 | ((cp >> 12) & 0x3f));
        out[p++] = (byte) (0x80 | ((cp >> 6) & 0x3f));
        out[p++] = (byte) (0x80 | (cp & 0x3f));
        i++;
      } else {
        int u = Character.isSurrogate(c) ? 0xfffd : c;
        out[p++] = (byte) (0xe0 | (u >> 12));
        out[p++] = (byte) (0x80 | ((u >> 6) & 0x3f));
        out[p++] = (byte) (0x80 | (u & 0x3f));
      }
    }
    n = p;
  }
}
