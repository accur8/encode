package io.accur8.encode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Arrays;

/**
 * Reads the values of one message in the msgpack form, in the order the message's schema has them.
 *
 * <p>The reader counts the arrays and maps that are open, by the values each has left, and refuses one that opens past
 * the limit (MarshalConfig.maxDepth): the code that calls a Reader calls itself for each level of a type that holds
 * itself.
 */
public final class Reader {
  final byte[] b;
  // where the next value starts: a transcoder reads and copies by position (Transcoder)
  int i = 0;
  // The values not read yet of the innermost container. A value read takes one from left and does nothing else, so left
  // goes below zero when the container has ended and values after it have been read: each of those is the container's
  // around it, and open puts that right before the next container opens.
  private int left = 0;
  // How many containers are open, and how many may be; base is those of depth that were open around this reader when it
  // was made (inner), which it does not close.
  private int depth;
  private final int base;
  private final int limit;
  // left of each container around the innermost, the outermost first
  private int[] outer = new int[8];
  // the sum of outer: with left, every value the message still owes
  private long held = 0;

  /** A reader held to the shared context's maxDepth. */
  public Reader(byte[] b) {
    this(b, MarshalContext.SHARED.maxDepth());
  }

  Reader(byte[] b, int limit) {
    this(b, 0, limit, 0);
  }

  private Reader(byte[] b, int i, int limit, int base) {
    this.b = b;
    this.i = i;
    this.limit = limit;
    this.base = base;
    this.depth = base;
  }

  /** How many containers are open: right when one has just opened, and until a value is read. */
  int depth() {
    return depth;
  }

  /**
   * A reader of {@code b} from {@code i} on, of a value that has {@code depth} containers open around it: they count
   * toward the limit, and the reader does not close them.
   */
  Reader inner(byte[] b, int i, int depth) {
    return new Reader(b, i, limit, depth);
  }

  /**
   * Closes each container that has ended, and counts one of n values whose opening, at byte at, has been read. One past
   * the limit is refused, and the reader is left at its opening. One is refused too when its values, with those every
   * container around it still has to come, are more than the bytes left: a value is a byte at the least. Each count
   * alone is held to the bytes left before open, and would let lists inside lists each claim the same bytes.
   */
  private void open(int n, int at) {
    while (left <= 0 && depth > base) {
      int around = outer[--depth - base];
      left += around;
      held -= around;
    }
    if (depth >= limit) {
      i = at;
      throw tooDeep(limit, at);
    }
    left--; // the container is a value of the one around it, which stays open however few that one has left
    if (n == 0) return;
    int k = depth - base;
    if (k == 0) left = 0; // no container is open, and the values read before this one are owed to none
    held += left;
    if (held + n > b.length - i)
      throw new EncodeException((held + n) + " values are still to come at byte " + i + ", and the message has " + (b.length - i) + " bytes left");
    if (k == outer.length) outer = Arrays.copyOf(outer, 2 * k);
    outer[k] = left;
    depth++;
    left = n;
  }

  /** The error of an array, a map or an object that opens past the limit, in both forms. */
  static EncodeException tooDeep(int limit, int at) {
    return new EncodeException("the message nests deeper than the limit of " + limit + " levels at byte " + at);
  }

  /** What the next value on the wire is, for an error to say. */
  private String kindName() {
    if (i >= b.length) return "the end of the message";
    int c = b[i] & 0xff;
    if (c < 0x80 || c >= 0xe0 || (c >= 0xcc && c <= 0xd3)) return "an integer";
    if (opensArray(c)) return "an array";
    if (opensStr(c)) return "a string";
    if (c == 0xc0) return "nil";
    if (c == 0xc2 || c == 0xc3) return "a boolean";
    if (c >= 0xc4 && c <= 0xc6) return "bytes";
    if (opensMap(c)) return "a map";
    if (c == 0xca || c == 0xcb) return "a float";
    return String.format("the msgpack byte 0x%02x", c);
  }

  private static boolean opensArray(int c) {
    return (c & 0xf0) == 0x90 || c == 0xdc || c == 0xdd;
  }

  private static boolean opensStr(int c) {
    return (c & 0xe0) == 0xa0 || (c >= 0xd9 && c <= 0xdb);
  }

  private static boolean opensMap(int c) {
    return (c & 0xf0) == 0x80 || c == 0xde || c == 0xdf;
  }

  private EncodeException not(String wanted) {
    return new EncodeException("expected " + wanted + " and found " + kindName() + " at byte " + i);
  }

  private EncodeException endsInside(String what) {
    return new EncodeException("the message ends inside " + what + " at byte " + i);
  }

  /** A big-endian length of {@code size} bytes that follows the byte at i. */
  private int length(int size, String wanted) {
    if (b.length - i < 1 + size) throw endsInside(wanted);
    long n = 0;
    for (int k = 1; k <= size; k++) n = (n << 8) | (b[i + k] & 0xff);
    i += 1 + size;
    // A length no array of bytes holds is a length the message does not back.
    return n > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) n;
  }

  /** Reads a nil when a nil is next, and says whether one was. */
  public boolean nil() {
    if (i < b.length && b[i] == (byte) 0xc0) {
      i++;
      left--;
      return true;
    }
    return false;
  }

  public boolean bool() {
    if (i < b.length) {
      int c = b[i] & 0xff;
      if (c == 0xc2 || c == 0xc3) {
        i++;
        left--;
        return c == 0xc3;
      }
    }
    throw not("a boolean");
  }

  /** An integer written in any msgpack integer form. An unsigned value past the largest Int is refused. */
  public long integer() {
    if (i >= b.length) throw not("an integer");
    int c = b[i] & 0xff;
    if (c < 0x80) {
      i++;
      left--;
      return c;
    }
    if (c >= 0xe0) {
      i++;
      left--;
      return (byte) c;
    }
    if (c < 0xcc || c > 0xd3) throw not("an integer");
    int size = 1 << ((c - 0xcc) & 3);
    if (b.length - i < 1 + size) throw endsInside("an integer");
    long u = 0;
    for (int k = 1; k <= size; k++) u = (u << 8) | (b[i + k] & 0xff);
    if (c <= 0xcf && u < 0)
      throw new EncodeException("the integer " + Long.toUnsignedString(u) + " at byte " + i + " is past the largest Int");
    i += 1 + size;
    left--;
    if (c <= 0xcf) return u;
    return switch (size) {
      case 1 -> (byte) u;
      case 2 -> (short) u;
      case 4 -> (int) u;
      default -> u;
    };
  }

  public String str() {
    if (i >= b.length) throw not("a string");
    int c = b[i] & 0xff;
    if (!opensStr(c)) throw not("a string");
    int n;
    if (c < 0xc0) {
      i++;
      n = c & 0x1f;
    } else n = length(1 << (c - 0xd9), "a string");
    if (b.length - i < n) throw endsInside("a string of " + n + " bytes");
    String out = new String(b, i, n, StandardCharsets.UTF_8);
    i += n;
    left--;
    return out;
  }

  /** Whether a bin is next. */
  private boolean isBin() {
    return i < b.length && (b[i] & 0xff) >= 0xc4 && (b[i] & 0xff) <= 0xc6;
  }

  /** The opening of the bin that is next: the count of its bytes, which the message has. */
  private int binLen() {
    int n = length(1 << ((b[i] & 0xff) - 0xc4), "bytes");
    if (b.length - i < n) throw endsInside(n + " bytes");
    return n;
  }

  /** A bin. The answer is a copy: the reader's bytes can be used again. */
  public byte[] bytes() {
    if (!isBin()) throw not("bytes");
    int n = binLen();
    byte[] out = Arrays.copyOfRange(b, i, i + n);
    i += n;
    left--;
    return out;
  }

  /**
   * The opening of an array: how many values the array holds. A count greater than the bytes left is refused, so a
   * reader never allocates for a count the message cannot back.
   */
  public int arrayLen() {
    int at = i;
    int n = arrayOpening();
    open(n, at);
    return n;
  }

  /** arrayLen, the array not counted: open is next. */
  private int arrayOpening() {
    if (i >= b.length) throw not("an array");
    int c = b[i] & 0xff;
    if (!opensArray(c)) throw not("an array");
    int n;
    if (c < 0xa0) {
      i++;
      n = c & 0x0f;
    } else n = length(c == 0xdc ? 2 : 4, "an array");
    if (n > b.length - i)
      throw new EncodeException("an array of " + n + " values at byte " + i + ", and the message has " + (b.length - i) + " bytes left");
    return n;
  }

  /** Whether an array is next. Nothing is read. */
  public boolean isArray() {
    return i < b.length && opensArray(b[i] & 0xff);
  }

  /**
   * The opening of a map: how many entries the map holds. A count the bytes left cannot back (an entry is two bytes
   * at the least) is refused.
   */
  public int mapLen() {
    if (i >= b.length) throw not("a map");
    int c = b[i] & 0xff;
    if (!opensMap(c)) throw not("a map");
    int at = i;
    int n;
    if (c < 0x90) {
      i++;
      n = c & 0x0f;
    } else n = length(c == 0xde ? 2 : 4, "a map");
    if (n > (b.length - i) / 2)
      throw new EncodeException("a map of " + n + " entries at byte " + i + ", and the message has " + (b.length - i) + " bytes left");
    open(2 * n, at);
    return n;
  }

  /**
   * The opening of an index with a value, [index, value]: a union's member, or an enum's case that has fields. The
   * answer is the index, and the value is next.
   */
  public long tagged() {
    int at = i;
    int n = arrayLen();
    if (n != 2) throw new EncodeException("expected an index and a value and found an array of " + n + " values at byte " + at);
    return integer();
  }

  /** The opening of the record {@code name}, which has {@code fields} fields. */
  public void record(int fields, String name) {
    int n;
    try {
      n = arrayLen();
    } catch (EncodeException e) {
      throw e.at(name);
    }
    if (n != fields) throw new EncodeException(name + ": the record on the wire has " + n + " fields and " + name + " has " + fields);
  }

  /**
   * Reads past one value of any type the msgpack form has. The values still to be read past are a count and not calls
   * inside calls, so a value nested deep does not use the thread's stack. One that nests past the limit is refused, as by
   * any read.
   */
  public void skip() {
    for (long unread = 1; unread > 0; unread--) {
      if (i >= b.length) throw not("a value");
      int c = b[i] & 0xff;
      if (c < 0x80 || c >= 0xe0 || c == 0xc0 || c == 0xc2 || c == 0xc3) {
        i++;
        left--;
      } else if (c >= 0xcc && c <= 0xd3) integer();
      else if (opensStr(c)) str();
      else if (isBin()) {
        int n = binLen();
        i += n;
        left--;
      } else if (opensArray(c)) unread += arrayLen();
      else if (opensMap(c)) unread += 2L * mapLen();
      else throw not("a value");
    }
  }

  /** An error when bytes follow the message. */
  public void done() {
    if (i != b.length) throw new EncodeException((b.length - i) + " bytes follow the end of the message");
  }

  /** arrayLen, whose error says what the array would be, but for an error of open's. */
  private int arrayLenOf(String wanted) {
    int at = i;
    int n;
    try {
      n = arrayOpening();
    } catch (EncodeException e) {
      throw not(wanted);
    }
    open(n, at);
    return n;
  }

  public BigDecimal num() {
    int at = i;
    int count = arrayLenOf("a Num: an array of the coefficient and the scale");
    if (count != 2)
      throw new EncodeException("the array of " + count + " at byte " + at + " is not a Num: a Num is the coefficient and the scale");
    return coefficientScale(at, "Num");
  }

  /** A Num's coefficient and scale, the two values of the array that starts at byte at. */
  private BigDecimal coefficientScale(int at, String what) {
    long small = 0;
    BigInteger large = null;
    if (isBin()) {
      int start = i;
      int n = binLen();
      // Nine bytes or more in the fewest bytes is a coefficient 64 bits do not hold: one number has one form.
      if (n < 9 || (b[i] == 0 && b[i + 1] >= 0) || (b[i] == -1 && b[i + 1] < 0))
        throw new EncodeException("the " + n + " bytes at byte " + start + " are not a " + what
            + "'s coefficient: a coefficient an int holds is written as an int, and a longer one in the fewest bytes");
      large = new BigInteger(b, i, n);
      i += n;
      left--;
    } else small = integer();
    long scale = integer();
    if (scale > Prims.MAX_SCALE || scale < -Prims.MAX_SCALE)
      throw new EncodeException("the " + what + " at byte " + at + ": the scale " + scale + " is past the limit of " + Prims.MAX_SCALE);
    return large == null ? BigDecimal.valueOf(small, (int) scale) : new BigDecimal(large, (int) scale);
  }

  /** A Timestamp: a count of milliseconds outside the years 0000 to 9999 is refused. */
  public Instant timestamp() {
    int at = i;
    return Prims.timestampRead(integer(), at);
  }

  /** A count of milliseconds. A count longer than a Duration holds in every library, about 292 years, is refused. */
  public Duration duration() {
    int at = i;
    long millis = integer();
    if (millis > Prims.MAX_DURATION_MILLIS || millis < -Prims.MAX_DURATION_MILLIS)
      throw new EncodeException("the Duration of " + millis + " ms at byte " + at + " is longer than a Duration holds");
    return Duration.ofMillis(millis);
  }

  /** A count of days since 1970-01-01. A count outside the years 0000 to 9999 is refused. */
  public LocalDate date() {
    int at = i;
    long days = integer();
    if (days < Prims.MIN_DATE_DAYS || days > Prims.MAX_DATE_DAYS)
      throw new EncodeException("the Date of " + days + " days at byte " + at + " is outside the years 0000 to 9999");
    return LocalDate.ofEpochDay(days);
  }

  /** A count of milliseconds since midnight. A count that is not 0 to 86399999 is refused. */
  public LocalTime time() {
    int at = i;
    long millis = integer();
    if (millis < 0 || millis >= Prims.MILLIS_PER_DAY)
      throw new EncodeException("the Time of " + millis + " ms at byte " + at + " is not a time of day: a Time is 0 to 86399999 ms");
    return LocalTime.ofNanoOfDay(millis * 1000000L);
  }

  public Money money() {
    int at = i;
    int count = arrayLenOf("a Money: an array of the coefficient, the scale and the currency");
    if (count != 3)
      throw new EncodeException("the array of " + count + " at byte " + at + " is not a Money: a Money is the coefficient, the scale and the currency");
    BigDecimal amount = coefficientScale(at, "Money");
    int codeAt = i;
    String code = str();
    if (!Prims.isCurrency(code))
      throw new EncodeException("the currency \"" + code + "\" at byte " + codeAt + " is not three upper-case letters, like USD");
    return new Money(amount, code);
  }

  public Json json() {
    int at = i;
    String text = str();
    if (!Prims.isJson(text)) throw new EncodeException("the text at byte " + at + " is not JSON");
    return new Json(text);
  }
}
