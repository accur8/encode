package io.accur8.encode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;

/**
 * Writes the values of one message in the msgpack form (spec/README.md, section 3), in the order the message's schema
 * has them:
 *
 * <pre>
 *   Str, Int, Bool   msgpack str, int, bool
 *   Bytes            msgpack bin
 *   null             msgpack nil
 *   a list           msgpack array
 *   a record         msgpack array of the record's fields, in the order of the fields' names in lower case
 *   a Map            msgpack map
 *   an enum's case   the case's index, the cases in the order of their names in lower case; a case with fields
 *                    is the array [index, the case's fields as a record]
 *   a union          the array [index, value], the members in the order of their names in lower case
 * </pre>
 *
 * A field's name is not on the wire: the writer and the reader hold the same schema hash, which says they agree on
 * the fields and their order.
 */
public final class Writer {
  final Buf buf;
  /** What the writer's defaults may still add to the message a Transcoder writes; null for any other Writer. */
  DefaultsRoom room;

  public Writer() {
    this(new Buf());
  }

  public Writer(Buf buf) {
    this.buf = buf;
  }

  public Buf buf() {
    return buf;
  }

  public byte[] toByteArray() {
    return buf.toByteArray();
  }

  public void nil() {
    buf.put(0xc0);
  }

  public void bool(boolean v) {
    buf.put(v ? 0xc3 : 0xc2);
  }

  /** i in the shortest msgpack integer that holds i. */
  public void integer(long i) {
    if (i >= -32 && i < 128) buf.put((int) i);
    else if (i >= 0) {
      if (i < (1L << 8)) buf.put(0xcc, (int) i);
      else if (i < (1L << 16)) sized(0xcd, i, 2);
      else if (i < (1L << 32)) sized(0xce, i, 4);
      else sized(0xd3, i, 8);
    } else if (i >= Byte.MIN_VALUE) buf.put(0xd0, (int) i);
    else if (i >= Short.MIN_VALUE) sized(0xd1, i, 2);
    else if (i >= Integer.MIN_VALUE) sized(0xd2, i, 4);
    else sized(0xd3, i, 8);
  }

  private void sized(int opening, long v, int size) {
    buf.put(opening);
    buf.putBigEndian(v, size);
  }

  /** How many bytes open a str of n bytes. */
  private static int strOpening(int n) {
    return n < 32 ? 1 : n < (1 << 8) ? 2 : n < (1 << 16) ? 3 : 5;
  }

  public void str(String s) {
    // The opening holds the count of bytes, which is the count of chars unless a char is not ASCII: the opening is
    // given the room the count of chars takes, and the text moves over when the bytes take a longer one.
    int gap = strOpening(s.length());
    int at = buf.reserve(gap);
    int n = buf.putUtf8(s);
    int opening = strOpening(n);
    if (opening != gap) buf.shift(at + gap, opening - gap);
    switch (opening) {
      case 1 -> buf.set(at, 0xa0 | n);
      case 2 -> { buf.set(at, 0xd9); buf.set(at + 1, n); }
      case 3 -> { buf.set(at, 0xda); buf.setBigEndian(at + 1, n, 2); }
      default -> { buf.set(at, 0xdb); buf.setBigEndian(at + 1, n, 4); }
    }
  }

  public void bytes(byte[] v) {
    int n = v.length;
    if (n < (1 << 8)) buf.put(0xc4, n);
    else if (n < (1 << 16)) sized(0xc5, n, 2);
    else sized(0xc6, n, 4);
    buf.put(v);
  }

  /** Opens an array of n values: a list of n elements, or a record of n fields. */
  public void arrayLen(int n) {
    if (n < 16) buf.put(0x90 | n);
    else if (n < (1 << 16)) sized(0xdc, n, 2);
    else sized(0xdd, n, 4);
  }

  /** Opens a map of n entries: n keys, each followed by its value. */
  public void mapLen(int n) {
    if (n < 16) buf.put(0x80 | n);
    else if (n < (1 << 16)) sized(0xde, n, 2);
    else sized(0xdf, n, 4);
  }

  /**
   * The Num as an array of two: the coefficient and the scale. The coefficient is an int when 64 bits hold the
   * coefficient, else a bin: the coefficient in two's complement, the high byte first, in the fewest bytes.
   */
  public void num(BigDecimal n) {
    arrayLen(2);
    coefficientScale(n);
  }

  /** A Num's coefficient and scale, the two values of a Num's array. */
  private void coefficientScale(BigDecimal n) {
    BigInteger c = n.unscaledValue();
    if (c.bitLength() <= 63) integer(c.longValue());
    else bytes(c.toByteArray());
    integer(n.scale());
  }

  /** A Timestamp: one outside the years 0000 to 9999 is refused. */
  public void timestamp(Instant t) {
    integer(Prims.timestampWritten(t));
  }

  public void duration(Duration d) {
    integer(Prims.millis(d));
  }

  /** The Date as an int: days since 1970-01-01. A Date outside the years 0000 to 9999 is refused. */
  public void date(LocalDate d) {
    integer(Prims.dateDays(d));
  }

  /** The Time as an int: milliseconds since midnight. */
  public void time(LocalTime t) {
    integer(Prims.timeMillis(t));
  }

  /**
   * The Money as an array of three: the amount's coefficient and scale, as a Num writes them, then the currency, a
   * str.
   */
  public void money(Money m) {
    arrayLen(3);
    coefficientScale(m.amount());
    str(m.currency());
  }

  /** The JSON text. */
  public void json(Json j) {
    str(j == null || j.text().isEmpty() ? "null" : j.text());
  }
}
