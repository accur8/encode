package io.accur8.encode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Map;
import java.util.Optional;

/**
 * The seven types of the model that are not a type of the Java language, and the rules of their text:
 *
 * <pre>
 *   Num        java.math.BigDecimal: a coefficient and a scale, both held, so 1.5 and 1.50 are two Nums that are
 *              equal as numbers
 *   Timestamp  java.time.Instant, to the millisecond
 *   Duration   java.time.Duration, to the millisecond
 *   Json       Json
 *   Date       java.time.LocalDate, from 0000-01-01 to 9999-12-31
 *   Time       java.time.LocalTime, to the millisecond
 *   Money      Money
 * </pre>
 *
 * A Timestamp, a Duration and a Time are held to the millisecond: a finer part of a value is dropped when the value is
 * written. A Date outside the years 0000 to 9999 is refused when it is written.
 */
public final class Prims {
  private Prims() {}

  private static boolean isDigit(int c) {
    return c >= '0' && c <= '9';
  }

  /** Where the run of digits that starts at i ends. */
  private static int digitsEnd(String text, int i) {
    while (i < text.length() && isDigit(text.charAt(i))) i++;
    return i;
  }

  /**
   * Whether text is a decimal number as JSON writes one: an optional minus, digits with no leading zero, an optional
   * fraction, an optional exponent.
   */
  public static boolean isNum(String text) {
    int n = text.length();
    int whole = n > 0 && text.charAt(0) == '-' ? 1 : 0;
    int i = digitsEnd(text, whole);
    if (i == whole || (text.charAt(whole) == '0' && i - whole > 1)) return false;
    if (i < n && text.charAt(i) == '.') {
      int start = i + 1;
      i = digitsEnd(text, start);
      if (i == start) return false;
    }
    if (i < n && (text.charAt(i) == 'e' || text.charAt(i) == 'E')) {
      int start = i + 1;
      if (start < n && (text.charAt(start) == '+' || text.charAt(start) == '-')) start++;
      i = digitsEnd(text, start);
      if (i == start) return false;
    }
    return i == n;
  }

  private static int exponentAt(String text) {
    int e = text.indexOf('e');
    return e >= 0 ? e : text.indexOf('E');
  }

  /**
   * How far from zero the scale of a Num a reader takes may be, each way, in every library (spec/README.md, section 1).
   * A Num printed in plain notation has as many digits as its scale, and one compared or added is brought to the other's
   * scale, so a few bytes with a large scale are gigabytes to whoever works with them. 1,000 is what PostgreSQL lets a
   * column declare, and is past the shortest decimal of any float64.
   */
  public static final int MAX_SCALE = 1000;

  /** The Num of a decimal's text, as JSON writes a number: "-12.50", "1.5E+3". */
  public static BigDecimal parseNum(String text) {
    if (!isNum(text)) throw new EncodeException("\"" + text + "\" is not a Num: a Num is written like -12.50");
    String mantissa = text;
    long exponent = 0;
    int e = exponentAt(text);
    if (e >= 0) {
      try {
        exponent = Long.parseLong(text.substring(e + 1));
      } catch (NumberFormatException x) {
        throw new EncodeException("a Num's exponent is past the limit of a scale, " + MAX_SCALE);
      }
      mantissa = text.substring(0, e);
    }
    long scale = -exponent;
    int point = mantissa.indexOf('.');
    if (point >= 0) {
      scale += mantissa.length() - point - 1;
      mantissa = mantissa.substring(0, point) + mantissa.substring(point + 1);
    }
    if (scale > MAX_SCALE || scale < -MAX_SCALE)
      throw new EncodeException("a Num's scale " + scale + " is past the limit of " + MAX_SCALE);
    return mantissa.length() <= 18
        ? BigDecimal.valueOf(Long.parseLong(mantissa), (int) scale)
        : new BigDecimal(new BigInteger(mantissa), (int) scale);
  }

  /**
   * The Num as a number that reads back to the same coefficient and scale. The number is in plain notation, the
   * scale's digits after the point (12.50), when the scale is zero or more and the number has at most six zeros after
   * the point before the first digit; else with an exponent (1E+3, 1.5E-9).
   */
  public static String numText(BigDecimal n) {
    int scale = n.scale();
    BigInteger coefficient = n.unscaledValue();
    if (scale == 0) return coefficient.toString();
    String digits = coefficient.abs().toString();
    // exponent is the power of ten of the first digit.
    long exponent = (long) digits.length() - 1 - scale;
    if (scale >= 0 && exponent >= -6) return n.toPlainString();
    var b = new StringBuilder();
    if (coefficient.signum() < 0) b.append('-');
    b.append(digits.charAt(0));
    if (digits.length() > 1) b.append('.').append(digits, 1, digits.length());
    b.append('E');
    if (exponent >= 0) b.append('+');
    return b.append(exponent).toString();
  }

  /**
   * The largest number of milliseconds a Duration holds in every library: the Go library holds a Duration in
   * nanoseconds, in 64 bits.
   */
  public static final long MAX_DURATION_MILLIS = Long.MAX_VALUE / 1000000L;

  /**
   * The Duration of amount times unit, in whole milliseconds, a part of a millisecond dropped; empty when a Duration
   * does not hold the product. amount is a decimal's text (isNum) and unit is how many milliseconds one of the
   * amount's unit is.
   */
  private static Optional<Duration> durationOf(String amount, long unit) {
    String mantissa = amount;
    int exponent = 0;
    int e = exponentAt(amount);
    if (e >= 0) {
      long parsed;
      try {
        parsed = Long.parseLong(amount.substring(e + 1));
      } catch (NumberFormatException x) {
        return Optional.empty();
      }
      if (parsed > 30 || parsed < -30) return Optional.empty();
      exponent = (int) parsed;
      mantissa = amount.substring(0, e);
    }
    int point = mantissa.indexOf('.');
    if (point >= 0) {
      exponent -= mantissa.length() - point - 1;
      mantissa = mantissa.substring(0, point) + mantissa.substring(point + 1);
    }
    if (mantissa.length() > 60) return Optional.empty();
    BigInteger value = new BigInteger(mantissa).multiply(BigInteger.valueOf(unit));
    BigInteger scale = BigInteger.TEN.pow(Math.abs(exponent));
    // BigInteger.divide drops the part of a millisecond toward zero.
    value = exponent >= 0 ? value.multiply(scale) : value.divide(scale);
    if (value.bitLength() > 63) return Optional.empty();
    long ms = value.longValue();
    return ms > MAX_DURATION_MILLIS || ms < -MAX_DURATION_MILLIS ? Optional.empty() : Optional.of(Duration.ofMillis(ms));
  }

  /** The Duration of a number of milliseconds written as a JSON number, when a Duration holds the number. */
  public static Optional<Duration> durationOfNumber(String text) {
    return isNum(text) ? durationOf(text, 1) : Optional.empty();
  }

  private static final Map<String, Long> DURATION_UNITS = Map.of("ms", 1L, "s", 1000L, "m", 60000L, "h", 3600000L);

  /** A Duration in whole milliseconds, a part of a millisecond dropped. */
  public static long millis(Duration d) {
    return d.toMillis(); // toMillis drops the part toward zero
  }

  /**
   * A Duration as text that parseDuration reads back: a whole number of the largest of h, m and s that divides the
   * duration ("2 h", "90 m", "45 s"), else seconds with the milliseconds as decimals when the duration is a second or
   * more ("165.1 s"), else milliseconds ("250 ms"). Zero is "0 s".
   */
  public static String durationText(Duration d) {
    long ms = millis(d);
    if (ms == 0) return "0 s";
    if (ms % 3600000 == 0) return ms / 3600000 + " h";
    if (ms % 60000 == 0) return ms / 60000 + " m";
    if (ms % 1000 == 0) return ms / 1000 + " s";
    long abs = Math.abs(ms);
    if (abs < 1000) return ms + " ms";
    var b = new StringBuilder();
    if (ms < 0) b.append('-');
    b.append(abs / 1000).append('.');
    pad(b, (int) (abs % 1000), 3);
    while (b.charAt(b.length() - 1) == '0') b.setLength(b.length() - 1);
    return b.append(" s").toString();
  }

  /**
   * A Duration written as text: a decimal amount, white space, and a unit (ms, s, m or h), like "165.1 s". The amount
   * is exact, so 165.1 s is 165100 ms; a part of a millisecond is dropped.
   */
  public static Duration parseDuration(String text) {
    String[] parts = text.trim().split("\\s+");
    if (parts.length != 2 || parts[0].isEmpty())
      throw new EncodeException("a Duration is an amount and a unit (ms, s, m or h), like \"165.1 s\", not \"" + text + "\"");
    Long unit = DURATION_UNITS.get(parts[1]);
    if (unit == null)
      throw new EncodeException("the Duration \"" + text + "\": the unit \"" + parts[1] + "\" is not one of ms, s, m or h");
    if (!isNum(parts[0])) throw new EncodeException("the Duration \"" + text + "\": the amount \"" + parts[0] + "\" is not a number");
    return durationOf(parts[0], unit)
        .orElseThrow(() -> new EncodeException("the Duration \"" + text + "\" is longer than a Duration holds"));
  }

  /** The first and the last Date, in days since 1970-01-01: 0000-01-01 and 9999-12-31. */
  public static final long MIN_DATE_DAYS = -719528L;
  public static final long MAX_DATE_DAYS = 2932896L;

  private static long inDateRange(long days) {
    if (days < MIN_DATE_DAYS || days > MAX_DATE_DAYS)
      throw new EncodeException("the Date of " + days + " days is outside the years 0000 to 9999");
    return days;
  }

  /** The days since 1970-01-01 of a Date; refused when the Date is outside the years 0000 to 9999. */
  public static long dateDays(LocalDate d) {
    return inDateRange(d.toEpochDay());
  }

  /** The Date of a count of days since 1970-01-01; refused when the count is outside the years 0000 to 9999. */
  public static LocalDate dateOfDays(long days) {
    return LocalDate.ofEpochDay(inDateRange(days));
  }

  /** A Date as the JSON form writes it: 2026-10-26. */
  public static String dateText(LocalDate d) {
    dateDays(d);
    var b = new StringBuilder(10);
    pad(b, d.getYear(), 4).append('-');
    pad(b, d.getMonthValue(), 2).append('-');
    return pad(b, d.getDayOfMonth(), 2).toString();
  }

  private static StringBuilder pad(StringBuilder b, int n, int width) {
    String s = Integer.toString(n);
    for (int k = s.length(); k < width; k++) b.append('0');
    return b.append(s);
  }

  /** The number a run of ASCII digits writes, or -1 when the text is empty or holds anything else. */
  private static int digitsOf(String text, int from, int to) {
    if (to <= from) return -1;
    int n = 0;
    for (int i = from; i < to; i++) {
      char c = text.charAt(i);
      if (!isDigit(c)) return -1;
      n = n * 10 + (c - '0');
    }
    return n;
  }

  /** A Date as the JSON form writes one: 2026-10-26, four digits of year, two of month, two of day. */
  public static LocalDate parseDate(String text) {
    if (text.length() == 10 && text.charAt(4) == '-' && text.charAt(7) == '-') {
      int year = digitsOf(text, 0, 4);
      int month = digitsOf(text, 5, 7);
      int day = digitsOf(text, 8, 10);
      if (year >= 0 && month >= 0 && day >= 0) {
        try {
          return LocalDate.of(year, month, day);
        } catch (DateTimeException e) {
          // a day the calendar does not have
        }
      }
    }
    throw new EncodeException("a Date is written 2026-10-26, not \"" + text + "\"");
  }

  /** The milliseconds of a day: a Time is less. */
  public static final long MILLIS_PER_DAY = 86400000L;

  /** The milliseconds since midnight of a Time, a part of a millisecond dropped. */
  public static long timeMillis(LocalTime t) {
    return t.toNanoOfDay() / 1000000L;
  }

  /** The Time of a count of milliseconds since midnight; refused unless the count is 0 to 86399999. */
  public static LocalTime timeOfMillis(long millis) {
    if (millis < 0 || millis >= MILLIS_PER_DAY)
      throw new EncodeException("the Time of " + millis + " ms is not a time of day: a Time is 0 to 86399999 ms");
    return LocalTime.ofNanoOfDay(millis * 1000000L);
  }

  /** A Time as the JSON form writes it: 14:30:00.000, three digits of milliseconds. */
  public static String timeText(LocalTime t) {
    var b = new StringBuilder(12);
    pad(b, t.getHour(), 2).append(':');
    pad(b, t.getMinute(), 2).append(':');
    pad(b, t.getSecond(), 2).append('.');
    return pad(b, t.getNano() / 1000000, 3).toString();
  }

  /**
   * A Time as the JSON form writes one: 14:30:00.000. The point and the fraction may be left out, and the fraction may
   * have any number of digits: what is finer than a millisecond is dropped.
   */
  public static LocalTime parseTime(String text) {
    int n = text.length();
    if (n == 8 || (n > 9 && text.charAt(8) == '.' && digitsEnd(text, 9) == n)) {
      int hour = digitsOf(text, 0, 2);
      int minute = digitsOf(text, 3, 5);
      int second = digitsOf(text, 6, 8);
      int millis = n == 8 ? 0 : digitsOf((text.substring(9) + "00").substring(0, 3), 0, 3);
      if (text.charAt(2) == ':' && text.charAt(5) == ':' && hour >= 0 && hour <= 23 && minute >= 0 && minute <= 59 && second >= 0 && second <= 59)
        return LocalTime.of(hour, minute, second, millis * 1000000);
    }
    throw new EncodeException("a Time is written 14:30:00.000, not \"" + text + "\"");
  }

  /** Whether code is a currency's code as a Money holds one: three upper-case letters, A to Z. */
  public static boolean isCurrency(String code) {
    return code != null && code.length() == 3 && code.chars().allMatch(c -> c >= 'A' && c <= 'Z');
  }

  /**
   * A Money as the JSON form writes one: an amount, one space, and the currency's code, like "12.50 USD". The amount
   * is read as a Num in JSON is, in either notation.
   */
  public static Money parseMoney(String text) {
    String[] parts = text.split(" ", -1);
    if (parts.length != 2)
      throw new EncodeException("a Money is an amount, a space and a currency code, like \"12.50 USD\", not \"" + text + "\"");
    if (!isNum(parts[0])) throw new EncodeException("the Money \"" + text + "\": the amount \"" + parts[0] + "\" is not a number");
    if (!isCurrency(parts[1]))
      throw new EncodeException("the Money \"" + text + "\": the currency \"" + parts[1] + "\" is not three upper-case letters, like USD");
    try {
      return new Money(parseNum(parts[0]), parts[1]);
    } catch (EncodeException e) {
      throw new EncodeException("the Money \"" + text + "\": " + e.getMessage());
    }
  }

  /**
   * The first and the last millisecond of a Timestamp, 0000-01-01T00:00:00.000Z and 9999-12-31T23:59:59.999Z: the
   * instants a year of four digits writes. In msgpack and in JSON alike, a reader refuses a Timestamp outside them and
   * a writer refuses to write one.
   */
  public static final long MIN_TIMESTAMP_MILLIS = -62167219200000L;
  public static final long MAX_TIMESTAMP_MILLIS = 253402300799999L;

  /**
   * The milliseconds since 1970 of a Timestamp a writer writes; a Timestamp outside the years 0000 to 9999 is
   * refused.
   */
  public static long timestampWritten(Instant t) {
    // Seconds first: toEpochMilli fails on an Instant past what a long of milliseconds holds.
    long seconds = t.getEpochSecond();
    if (seconds < MIN_TIMESTAMP_MILLIS / 1000 || seconds > MAX_TIMESTAMP_MILLIS / 1000)
      throw new EncodeException("the Timestamp " + t + " is outside the years 0000 to 9999");
    return t.toEpochMilli();
  }

  /** The Timestamp of a count of milliseconds a reader read: one outside the years 0000 to 9999 is refused. */
  static Instant timestampRead(long millis, int at) {
    if (millis < MIN_TIMESTAMP_MILLIS || millis > MAX_TIMESTAMP_MILLIS)
      throw new EncodeException("the Timestamp of " + millis + " ms at byte " + at + " is outside the years 0000 to 9999");
    return Instant.ofEpochMilli(millis);
  }

  /**
   * A Timestamp as text: UTC, to the millisecond, "2026-10-26T14:30:00.000Z". A Timestamp outside the years 0000 to
   * 9999 is refused.
   */
  public static String timestampText(Instant t) {
    var b = new Buf(24);
    putTimestamp(b, t);
    return b.toString();
  }

  /** Writes a Timestamp's text. */
  static void putTimestamp(Buf b, Instant t) {
    long ms = timestampWritten(t);
    int ofDay = (int) Math.floorMod(ms, MILLIS_PER_DAY);
    // The date of a count of days since 1970, in the calendar of today run back and forward without end.
    long z = Math.floorDiv(ms, MILLIS_PER_DAY) + 719468;
    long era = Math.floorDiv(z, 146097L);
    int dayOfEra = (int) (z - era * 146097);
    int yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36524 - dayOfEra / 146096) / 365;
    int dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100);
    int mp = (5 * dayOfYear + 2) / 153;
    int month = mp < 10 ? mp + 3 : mp - 9;
    long year = yearOfEra + era * 400 + (month <= 2 ? 1 : 0);
    b.putDigits((int) year, 4);
    b.put('-');
    b.putDigits(month, 2);
    b.put('-');
    b.putDigits(dayOfYear - (153 * mp + 2) / 5 + 1, 2);
    b.put('T');
    b.putDigits(ofDay / 3600000, 2);
    b.put(':');
    b.putDigits(ofDay / 60000 % 60, 2);
    b.put(':');
    b.putDigits(ofDay / 1000 % 60, 2);
    b.put('.');
    b.putDigits(ofDay % 1000, 3);
    b.put('Z');
  }

  /** timestampMillis's answer for text that is not a Timestamp. */
  static final long NOT_A_TIMESTAMP = Long.MIN_VALUE;

  /** The number two digits at i write, or -1. */
  private static int two(byte[] b, int i) {
    int hi = b[i] - '0';
    int lo = b[i + 1] - '0';
    return hi < 0 || hi > 9 || lo < 0 || lo > 9 ? -1 : hi * 10 + lo;
  }

  /**
   * The milliseconds since 1970 of a Timestamp written in b from {@code from} up to {@code to}: a date, T, a time with
   * seconds, an optional fraction of any length, and Z or an offset (RFC 3339, the year in four digits). A part finer
   * than the millisecond is dropped. NOT_A_TIMESTAMP when the bytes are not one.
   */
  static long timestampMillis(byte[] b, int from, int to) {
    if (to - from < 20) return NOT_A_TIMESTAMP;
    int century = two(b, from);
    int yearOfCentury = two(b, from + 2);
    int month = two(b, from + 5);
    int day = two(b, from + 8);
    int hour = two(b, from + 11);
    int minute = two(b, from + 14);
    int second = two(b, from + 17);
    if (century < 0 || yearOfCentury < 0 || b[from + 4] != '-' || b[from + 7] != '-' || b[from + 10] != 'T' || b[from + 13] != ':' || b[from + 16] != ':')
      return NOT_A_TIMESTAMP;
    int year = century * 100 + yearOfCentury;
    if (month < 1 || month > 12 || day < 1 || hour < 0 || hour > 23 || minute < 0 || minute > 59 || second < 0 || second > 59) return NOT_A_TIMESTAMP;
    boolean leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0);
    int daysInMonth = switch (month) {
      case 2 -> leap ? 29 : 28;
      case 4, 6, 9, 11 -> 30;
      default -> 31;
    };
    if (day > daysInMonth) return NOT_A_TIMESTAMP;
    int i = from + 19;
    int millis = 0;
    if (b[i] == '.') {
      i++;
      int digits = 0;
      for (; i < to && isDigit(b[i]); i++) if (digits++ < 3) millis = millis * 10 + (b[i] - '0');
      if (digits == 0) return NOT_A_TIMESTAMP;
      for (; digits < 3; digits++) millis *= 10;
    }
    int offset = 0;
    if (i + 6 == to && (b[i] == '+' || b[i] == '-') && b[i + 3] == ':') {
      int hours = two(b, i + 1);
      int minutes = two(b, i + 4);
      if (hours < 0 || hours > 23 || minutes < 0 || minutes > 59) return NOT_A_TIMESTAMP;
      offset = (hours * 3600 + minutes * 60) * (b[i] == '-' ? -1 : 1);
    } else if (i + 1 != to || b[i] != 'Z') return NOT_A_TIMESTAMP;
    // The count of days since 1970 of a date.
    int y = month <= 2 ? year - 1 : year;
    int era = Math.floorDiv(y, 400);
    int yearOfEra = y - era * 400;
    int dayOfYear = (153 * (month > 2 ? month - 3 : month + 9) + 2) / 5 + day - 1;
    long days = era * 146097L + (yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear) - 719468;
    return (days * 86400 + hour * 3600 + minute * 60 + second - offset) * 1000 + millis;
  }

  /**
   * A Timestamp written as text, with any offset, space around the text allowed. A part finer than the millisecond is
   * dropped. Empty also for text whose instant, in UTC, is outside the years 0000 to 9999.
   */
  public static Optional<Instant> parseTimestamp(String text) {
    byte[] b = text.trim().getBytes(StandardCharsets.ISO_8859_1);
    long millis = timestampMillis(b, 0, b.length);
    return millis == NOT_A_TIMESTAMP || millis < MIN_TIMESTAMP_MILLIS || millis > MAX_TIMESTAMP_MILLIS
        ? Optional.empty()
        : Optional.of(Instant.ofEpochMilli(millis));
  }

  static boolean isSpace(byte c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\r';
  }

  /**
   * Where the JSON value that begins at b[from] ends, or -1 when the bytes from there are not one JSON value by JSON's
   * grammar. No space before the value is needed. The value's nesting is held in a stack of its own, so a value nested
   * deep does not use the thread's stack.
   */
  static int jsonEnd(byte[] b, int from, int to) {
    return jsonEnd(b, from, to, Integer.MAX_VALUE);
  }

  /** jsonEnd, and -1 for a value that nests deeper than {@code limit} too. */
  static int jsonEnd(byte[] b, int from, int to, int limit) {
    return new JsonScan(b, from, to, limit).end();
  }

  /** Whether text is one JSON value, space around the value allowed. */
  public static boolean isJson(String text) {
    byte[] b = text.getBytes(StandardCharsets.UTF_8);
    int end = jsonEnd(b, 0, b.length);
    if (end < 0) return false;
    while (end < b.length && isSpace(b[end])) end++;
    return end == b.length;
  }
}
