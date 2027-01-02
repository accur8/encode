package a8.encode

import java.math.{BigDecimal, BigInteger}
import java.time.{DateTimeException, Duration, Instant, LocalDate, LocalTime}
import java.nio.charset.StandardCharsets

/** Json is any JSON value, held as the value's text (spec/README.md, sections 3 and 4). */
final case class Json(text: String)

object Json {
  val Null: Json = Json("null")
}

/** Money is an amount in a currency. The amount is a Num, whose scale is held as a Num's is. The currency is a code
  * of three upper-case letters, A to Z, like USD: the form of an ISO 4217 code, which is not checked against the
  * list. A Money with any other currency is refused when it is made.
  */
final case class Money(amount: BigDecimal, currency: String) {
  if (!Prims.isCurrency(currency))
    throw new EncodeException("the currency \"" + currency + "\" is not three upper-case letters, like USD")

  /** The Money as the JSON form writes it: the amount as a Num is written, a space, the currency: "12.50 USD". */
  override def toString: String = Prims.numText(amount) + " " + currency
}

/** The seven types of the model that are not a type of the Scala language, and the rules of their text:
  *
  *   Num        java.math.BigDecimal: a coefficient and a scale, both held, so 1.5 and 1.50 are two Nums that
  *              are equal as numbers
  *   Timestamp  java.time.Instant, to the millisecond
  *   Duration   java.time.Duration, to the millisecond
  *   Json       Json
  *   Date       java.time.LocalDate, from 0000-01-01 to 9999-12-31
  *   Time       java.time.LocalTime, to the millisecond
  *   Money      Money
  *
  * A Timestamp, a Duration and a Time are held to the millisecond: a finer part of a value is dropped when the
  * value is written. A Date outside the years 0000 to 9999 is refused when it is written.
  */
object Prims {

  /** Whether text is a decimal number as JSON writes one: an optional minus, digits with no leading zero, an
    * optional fraction, an optional exponent.
    */
  def isNum(text: String): Boolean = {
    val n = text.length
    var i = 0
    if (i < n && text.charAt(i) == '-') i += 1
    def digits(): Boolean = {
      val start = i
      while (i < n && text.charAt(i) >= '0' && text.charAt(i) <= '9') i += 1
      i > start
    }
    val whole = i
    if (!digits() || (text.charAt(whole) == '0' && i - whole > 1)) return false
    if (i < n && text.charAt(i) == '.') {
      i += 1
      if (!digits()) return false
    }
    if (i < n && (text.charAt(i) == 'e' || text.charAt(i) == 'E')) {
      i += 1
      if (i < n && (text.charAt(i) == '+' || text.charAt(i) == '-')) i += 1
      if (!digits()) return false
    }
    i == n
  }

  private def exponentAt(text: String): Int = {
    val e = text.indexOf('e')
    if (e >= 0) e else text.indexOf('E')
  }

  /** How far from zero the scale of a Num a reader takes may be, each way, in every library (spec/README.md, section 1).
    * A Num printed in plain notation has as many digits as its scale, and one compared or added is brought to the other's
    * scale, so a few bytes with a large scale are gigabytes to whoever works with them. 1,000 is what PostgreSQL lets a
    * column declare, and is past the shortest decimal of any float64.
    */
  val MaxScale = 1000

  /** The Num of a decimal's text, as JSON writes a number: "-12.50", "1.5E+3". */
  def parseNum(text: String): BigDecimal = {
    if (!isNum(text)) throw new EncodeException("\"" + text + "\" is not a Num: a Num is written like -12.50")
    var mantissa = text
    var exponent = 0L
    val e = exponentAt(text)
    if (e >= 0) {
      exponent =
        try java.lang.Long.parseLong(text.substring(e + 1))
        catch { case _: NumberFormatException => throw new EncodeException(s"a Num's exponent is past the limit of a scale, $MaxScale") }
      mantissa = text.substring(0, e)
    }
    var scale = -exponent
    val point = mantissa.indexOf('.')
    if (point >= 0) {
      scale += mantissa.length - point - 1
      mantissa = mantissa.substring(0, point) + mantissa.substring(point + 1)
    }
    if (scale > MaxScale || scale < -MaxScale)
      throw new EncodeException(s"a Num's scale $scale is past the limit of $MaxScale")
    if (mantissa.length <= 18) BigDecimal.valueOf(java.lang.Long.parseLong(mantissa), scale.toInt)
    else new BigDecimal(new BigInteger(mantissa), scale.toInt)
  }

  /** The Num as a number that reads back to the same coefficient and scale. The number is in plain notation,
    * the scale's digits after the point (12.50), when the scale is zero or more and the number has at most six
    * zeros after the point before the first digit; else with an exponent (1E+3, 1.5E-9).
    */
  def numText(n: BigDecimal): String = {
    val scale = n.scale
    val coefficient = n.unscaledValue
    if (scale == 0) return coefficient.toString
    val digits = coefficient.abs.toString
    // exponent is the power of ten of the first digit.
    val exponent = digits.length.toLong - 1 - scale
    if (scale >= 0 && exponent >= -6) return n.toPlainString
    val b = new java.lang.StringBuilder
    if (coefficient.signum < 0) b.append('-')
    b.append(digits.charAt(0))
    if (digits.length > 1) b.append('.').append(digits, 1, digits.length)
    b.append('E')
    if (exponent >= 0) b.append('+')
    b.append(exponent).toString
  }

  /** The largest number of milliseconds a Duration holds in every library: the Go library holds a Duration in
    * nanoseconds, in 64 bits.
    */
  val MaxDurationMillis: Long = Long.MaxValue / 1000000L

  /** amount times unit, in whole milliseconds, a part of a millisecond dropped; None when the product is past
    * 64 bits. amount is a decimal's text (isNum) and unit is how many milliseconds one of the amount's unit is.
    */
  private def millisOf(amount: String, unit: Long): Option[Long] = {
    var mantissa = amount
    var exponent = 0
    val e = exponentAt(amount)
    if (e >= 0) {
      val parsed =
        try java.lang.Long.parseLong(amount.substring(e + 1))
        catch { case _: NumberFormatException => return None }
      if (parsed > 30 || parsed < -30) return None
      exponent = parsed.toInt
      mantissa = amount.substring(0, e)
    }
    val point = mantissa.indexOf('.')
    if (point >= 0) {
      exponent -= mantissa.length - point - 1
      mantissa = mantissa.substring(0, point) + mantissa.substring(point + 1)
    }
    if (mantissa.length > 60) return None
    var value = new BigInteger(mantissa).multiply(BigInteger.valueOf(unit))
    val scale = BigInteger.TEN.pow(math.abs(exponent))
    // BigInteger.divide drops the part of a millisecond toward zero.
    value = if (exponent >= 0) value.multiply(scale) else value.divide(scale)
    if (value.bitLength > 63) None else Some(value.longValue)
  }

  /** The Duration of a number of milliseconds written as a JSON number, when a Duration holds the number. */
  def durationOfNumber(text: String): Option[Duration] =
    if (!isNum(text)) None
    else millisOf(text, 1).filter(ms => ms <= MaxDurationMillis && ms >= -MaxDurationMillis).map(Duration.ofMillis)

  private val durationUnits = Map("ms" -> 1L, "s" -> 1000L, "m" -> 60000L, "h" -> 3600000L)

  /** A Duration in whole milliseconds, a part of a millisecond dropped. */
  def millis(d: Duration): Long = d.toMillis // toMillis drops the part toward zero

  /** A Duration as text that parseDuration reads back: a whole number of the largest of h, m and s that divides
    * the duration ("2 h", "90 m", "45 s"), else seconds with the milliseconds as decimals when the duration is a
    * second or more ("165.1 s"), else milliseconds ("250 ms"). Zero is "0 s".
    */
  def durationText(d: Duration): String = {
    val ms = millis(d)
    if (ms == 0) return "0 s"
    if (ms % 3600000 == 0) return s"${ms / 3600000} h"
    if (ms % 60000 == 0) return s"${ms / 60000} m"
    if (ms % 1000 == 0) return s"${ms / 1000} s"
    val abs = math.abs(ms)
    if (abs < 1000) return s"$ms ms"
    val fraction = f"${abs % 1000}%03d".reverse.dropWhile(_ == '0').reverse
    s"${if (ms < 0) "-" else ""}${abs / 1000}.$fraction s"
  }

  /** A Duration written as text: a decimal amount, white space, and a unit (ms, s, m or h), like "165.1 s". The
    * amount is exact, so 165.1 s is 165100 ms; a part of a millisecond is dropped.
    */
  def parseDuration(text: String): Duration = {
    val parts = text.trim.split("\\s+")
    if (parts.length != 2 || parts(0).isEmpty)
      throw new EncodeException("a Duration is an amount and a unit (ms, s, m or h), like \"165.1 s\", not \"" + text + "\"")
    val unit = durationUnits.getOrElse(parts(1), throw new EncodeException("the Duration \"" + text + "\": the unit \"" + parts(1) + "\" is not one of ms, s, m or h"))
    if (!isNum(parts(0))) throw new EncodeException("the Duration \"" + text + "\": the amount \"" + parts(0) + "\" is not a number")
    millisOf(parts(0), unit) match {
      case Some(ms) if ms <= MaxDurationMillis && ms >= -MaxDurationMillis => Duration.ofMillis(ms)
      case _ => throw new EncodeException("the Duration \"" + text + "\" is longer than a Duration holds")
    }
  }


  /** The first and the last Date, in days since 1970-01-01. */
  val MinDateDays: Long = -719528L // 0000-01-01
  val MaxDateDays: Long = 2932896L // 9999-12-31

  /** The days since 1970-01-01 of a Date; refused when the Date is outside the years 0000 to 9999. */
  def dateDays(d: LocalDate): Long = {
    val days = d.toEpochDay
    if (days < MinDateDays || days > MaxDateDays) throw new EncodeException(s"the Date of $days days is outside the years 0000 to 9999")
    days
  }

  /** The Date of a count of days since 1970-01-01; refused when the count is outside the years 0000 to 9999. */
  def dateOfDays(days: Long): LocalDate = {
    if (days < MinDateDays || days > MaxDateDays) throw new EncodeException(s"the Date of $days days is outside the years 0000 to 9999")
    LocalDate.ofEpochDay(days)
  }

  /** A Date as the JSON form writes it: 2026-10-26. */
  def dateText(d: LocalDate): String = {
    dateDays(d)
    val b = new java.lang.StringBuilder(10)
    pad(b, d.getYear, 4).append('-'); pad(b, d.getMonthValue, 2).append('-'); pad(b, d.getDayOfMonth, 2).toString
  }

  private def pad(b: java.lang.StringBuilder, n: Int, width: Int): java.lang.StringBuilder = {
    val s = n.toString
    var k = s.length
    while (k < width) { b.append('0'); k += 1 }
    b.append(s)
  }

  /** The number a run of ASCII digits writes, or -1 when the text is empty or holds anything else. */
  private def digitsOf(text: String, from: Int, to: Int): Int = {
    if (to <= from) return -1
    var n = 0
    var i = from
    while (i < to) {
      val c = text.charAt(i)
      if (c < '0' || c > '9') return -1
      n = n * 10 + (c - '0')
      i += 1
    }
    n
  }

  /** A Date as the JSON form writes one: 2026-10-26, four digits of year, two of month, two of day. */
  def parseDate(text: String): LocalDate = {
    def refused = new EncodeException("a Date is written 2026-10-26, not \"" + text + "\"")
    if (text.length != 10 || text.charAt(4) != '-' || text.charAt(7) != '-') throw refused
    val year = digitsOf(text, 0, 4)
    val month = digitsOf(text, 5, 7)
    val day = digitsOf(text, 8, 10)
    if (year < 0 || month < 0 || day < 0) throw refused
    try LocalDate.of(year, month, day)
    catch { case _: DateTimeException => throw refused }
  }

  /** The milliseconds of a day: a Time is less. */
  val MillisPerDayOfTime: Long = 86400000L

  /** The milliseconds since midnight of a Time, a part of a millisecond dropped. */
  def timeMillis(t: LocalTime): Long = t.toNanoOfDay / 1000000L

  /** The Time of a count of milliseconds since midnight; refused unless the count is 0 to 86399999. */
  def timeOfMillis(millis: Long): LocalTime = {
    if (millis < 0 || millis >= MillisPerDayOfTime)
      throw new EncodeException(s"the Time of $millis ms is not a time of day: a Time is 0 to 86399999 ms")
    LocalTime.ofNanoOfDay(millis * 1000000L)
  }

  /** A Time as the JSON form writes it: 14:30:00.000, three digits of milliseconds. */
  def timeText(t: LocalTime): String = {
    val b = new java.lang.StringBuilder(12)
    pad(b, t.getHour, 2).append(':'); pad(b, t.getMinute, 2).append(':'); pad(b, t.getSecond, 2).append('.')
    pad(b, t.getNano / 1000000, 3).toString
  }

  /** A Time as the JSON form writes one: 14:30:00.000. The point and the fraction may be left out, and the
    * fraction may have any number of digits: what is finer than a millisecond is dropped.
    */
  def parseTime(text: String): LocalTime = {
    def refused = new EncodeException("a Time is written 14:30:00.000, not \"" + text + "\"")
    val n = text.length
    if (n < 8 || text.charAt(2) != ':' || text.charAt(5) != ':' || (n > 8 && (n == 9 || text.charAt(8) != '.'))) throw refused
    val hour = digitsOf(text, 0, 2)
    val minute = digitsOf(text, 3, 5)
    val second = digitsOf(text, 6, 8)
    var millis = 0
    if (n > 8) {
      var i = 9
      while (i < n) { if (text.charAt(i) < '0' || text.charAt(i) > '9') throw refused; i += 1 }
      millis = digitsOf((text.substring(9) + "00").substring(0, 3), 0, 3)
    }
    if (hour < 0 || hour > 23 || minute < 0 || minute > 59 || second < 0 || second > 59) throw refused
    LocalTime.of(hour, minute, second, millis * 1000000)
  }

  /** Whether code is a currency's code as a Money holds one: three upper-case letters, A to Z. */
  def isCurrency(code: String): Boolean =
    code != null && code.length == 3 && code.forall(c => c >= 'A' && c <= 'Z')

  /** A Money as the JSON form writes one: an amount, one space, and the currency's code, like "12.50 USD". The
    * amount is read as a Num in JSON is, in either notation.
    */
  def parseMoney(text: String): Money = {
    val parts = text.split(" ", -1)
    if (parts.length != 2)
      throw new EncodeException("a Money is an amount, a space and a currency code, like \"12.50 USD\", not \"" + text + "\"")
    if (!isNum(parts(0))) throw new EncodeException("the Money \"" + text + "\": the amount \"" + parts(0) + "\" is not a number")
    if (!isCurrency(parts(1)))
      throw new EncodeException("the Money \"" + text + "\": the currency \"" + parts(1) + "\" is not three upper-case letters, like USD")
    val amount =
      try parseNum(parts(0))
      catch { case e: EncodeException => throw new EncodeException("the Money \"" + text + "\": " + e.getMessage) }
    Money(amount, parts(1))
  }

  private val MillisPerDay = 86400000L

  /** The first and the last millisecond of a Timestamp, 0000-01-01T00:00:00.000Z and 9999-12-31T23:59:59.999Z: the
    * instants a year of four digits writes. In msgpack and in JSON alike, a reader refuses a Timestamp outside them
    * and a writer refuses to write one.
    */
  inline val MinTimestampMillis = -62167219200000L
  inline val MaxTimestampMillis = 253402300799999L

  /** The milliseconds since 1970 of a Timestamp a writer writes; a Timestamp outside the years 0000 to 9999 is
    * refused.
    */
  def timestampWritten(t: Instant): Long = {
    // Seconds first: toEpochMilli fails on an Instant past what a Long of milliseconds holds.
    val seconds = t.getEpochSecond
    if (seconds < MinTimestampMillis / 1000 || seconds > MaxTimestampMillis / 1000)
      throw new EncodeException(s"the Timestamp $t is outside the years 0000 to 9999")
    t.toEpochMilli
  }

  /** The Timestamp of a count of milliseconds a reader read: one outside the years 0000 to 9999 is refused. */
  def timestampRead(millis: Long, at: Int): Instant = {
    if (millis < MinTimestampMillis || millis > MaxTimestampMillis)
      throw new EncodeException(s"the Timestamp of $millis ms at byte $at is outside the years 0000 to 9999")
    Instant.ofEpochMilli(millis)
  }

  /** A Timestamp as text: UTC, to the millisecond, "2026-10-26T14:30:00.000Z". A Timestamp outside the years 0000
    * to 9999 is refused.
    */
  def timestampText(t: Instant): String = { val b = new Buf(24); putTimestamp(b, t); b.toString }

  /** Writes a Timestamp's text. */
  def putTimestamp(b: Buf, t: Instant): Unit = {
    val ms = timestampWritten(t)
    val ofDay = Math.floorMod(ms, MillisPerDay).toInt
    // The date of a count of days since 1970, in the calendar of today run back and forward without end.
    val z = Math.floorDiv(ms, MillisPerDay) + 719468
    val era = Math.floorDiv(z, 146097L)
    val dayOfEra = (z - era * 146097).toInt
    val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36524 - dayOfEra / 146096) / 365
    val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
    val mp = (5 * dayOfYear + 2) / 153
    val month = if (mp < 10) mp + 3 else mp - 9
    val year = yearOfEra + era * 400 + (if (month <= 2) 1 else 0)
    b.putDigits(year.toInt, 4); b.put('-'); b.putDigits(month, 2); b.put('-'); b.putDigits(dayOfYear - (153 * mp + 2) / 5 + 1, 2)
    b.put('T'); b.putDigits(ofDay / 3600000, 2); b.put(':'); b.putDigits(ofDay / 60000 % 60, 2); b.put(':'); b.putDigits(ofDay / 1000 % 60, 2)
    b.put('.'); b.putDigits(ofDay % 1000, 3); b.put('Z')
  }

  /** timestampMillis's answer for text that is not a Timestamp. */
  inline val NotATimestamp = Long.MinValue

  /** The milliseconds since 1970 of a Timestamp written in b from `from` up to `to`: a date, T, a time with
    * seconds, an optional fraction of any length, and Z or an offset (RFC 3339, the year in four digits). A part
    * finer than the millisecond is dropped. NotATimestamp when the bytes are not one.
    */
  def timestampMillis(b: Array[Byte], from: Int, to: Int): Long = {
    if (to - from < 20) return NotATimestamp
    // two digits at from + at, or -1
    def two(at: Int): Int = {
      val hi = b(from + at) - '0'
      val lo = b(from + at + 1) - '0'
      if (hi < 0 || hi > 9 || lo < 0 || lo > 9) -1 else hi * 10 + lo
    }
    val century = two(0)
    val yearOfCentury = two(2)
    val month = two(5)
    val day = two(8)
    val hour = two(11)
    val minute = two(14)
    val second = two(17)
    if (century < 0 || yearOfCentury < 0 || b(from + 4) != '-' || b(from + 7) != '-' || b(from + 10) != 'T' || b(from + 13) != ':' || b(from + 16) != ':')
      return NotATimestamp
    val year = century * 100 + yearOfCentury
    if (month < 1 || month > 12 || day < 1 || hour < 0 || hour > 23 || minute < 0 || minute > 59 || second < 0 || second > 59) return NotATimestamp
    val leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
    val daysInMonth = if (month == 2) (if (leap) 29 else 28) else if (month == 4 || month == 6 || month == 9 || month == 11) 30 else 31
    if (day > daysInMonth) return NotATimestamp
    var i = from + 19
    var millis = 0
    if (b(i) == '.') {
      i += 1
      var digits = 0
      while (i < to && b(i) >= '0' && b(i) <= '9') {
        if (digits < 3) millis = millis * 10 + (b(i) - '0')
        digits += 1
        i += 1
      }
      if (digits == 0) return NotATimestamp
      while (digits < 3) { millis *= 10; digits += 1 }
    }
    var offset = 0
    if (i + 1 == to && b(i) == 'Z') {}
    else if (i + 6 == to && (b(i) == '+' || b(i) == '-') && b(i + 3) == ':') {
      val hours = two(i - from + 1)
      val minutes = two(i - from + 4)
      if (hours < 0 || hours > 23 || minutes < 0 || minutes > 59) return NotATimestamp
      offset = (hours * 3600 + minutes * 60) * (if (b(i) == '-') -1 else 1)
    } else return NotATimestamp
    // The count of days since 1970 of a date.
    val y = if (month <= 2) year - 1 else year
    val era = Math.floorDiv(y, 400)
    val yearOfEra = y - era * 400
    val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
    val days = era * 146097L + (yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear) - 719468
    (days * 86400 + hour * 3600 + minute * 60 + second - offset) * 1000 + millis
  }

  /** A Timestamp written as text, with any offset, space around the text allowed. A part finer than the
    * millisecond is dropped. None also for text whose instant, in UTC, is outside the years 0000 to 9999.
    */
  def parseTimestamp(text: String): Option[Instant] = {
    val b = text.trim.getBytes(StandardCharsets.ISO_8859_1)
    val millis = timestampMillis(b, 0, b.length)
    if (millis == NotATimestamp || millis < MinTimestampMillis || millis > MaxTimestampMillis) None
    else Some(Instant.ofEpochMilli(millis))
  }

  /** Where the JSON value that begins at b(from) ends, or -1 when the bytes from there are not one JSON value by
    * JSON's grammar. No space before the value is read. The value's nesting is held in a stack of its own, so a
    * value nested deep does not use the thread's stack. limit: how deep the value may nest; the answer for one that
    * nests deeper is -1.
    */
  def jsonEnd(b: Array[Byte], from: Int, to: Int, limit: Int = Int.MaxValue): Int = {
    var i = from
    var stack = new Array[Boolean](32) // true: an object. false: an array.
    var depth = 0
    def space(): Unit = while (i < to && (b(i) == ' ' || b(i) == '\t' || b(i) == '\n' || b(i) == '\r')) i += 1
    def string(): Boolean = {
      if (i >= to || b(i) != '"') return false
      i += 1
      while (i < to) {
        val c = b(i) & 0xff
        if (c == '"') { i += 1; return true }
        if (c < 0x20) return false
        if (c == '\\') {
          i += 1
          if (i >= to) return false
          b(i) match {
            case '"' | '\\' | '/' | 'b' | 'f' | 'n' | 'r' | 't' =>
            case 'u' =>
              var k = 1
              while (k <= 4) {
                if (i + k >= to) return false
                val h = b(i + k)
                if (!((h >= '0' && h <= '9') || (h >= 'a' && h <= 'f') || (h >= 'A' && h <= 'F'))) return false
                k += 1
              }
              i += 4
            case _ => return false
          }
        }
        i += 1
      }
      false
    }
    def digits(): Boolean = {
      val start = i
      while (i < to && b(i) >= '0' && b(i) <= '9') i += 1
      i > start
    }
    def number(): Boolean = {
      if (i < to && b(i) == '-') i += 1
      val whole = i
      if (!digits() || (b(whole) == '0' && i - whole > 1)) return false
      if (i < to && b(i) == '.') { i += 1; if (!digits()) return false }
      if (i < to && (b(i) == 'e' || b(i) == 'E')) {
        i += 1
        if (i < to && (b(i) == '+' || b(i) == '-')) i += 1
        if (!digits()) return false
      }
      true
    }
    def word(w: String): Boolean = {
      if (to - i < w.length) return false
      var k = 0
      while (k < w.length) { if (b(i + k) != w.charAt(k)) return false; k += 1 }
      i += w.length
      true
    }
    def push(isObject: Boolean): Unit = {
      if (depth == stack.length) stack = java.util.Arrays.copyOf(stack, depth * 2)
      stack(depth) = isObject
      depth += 1
    }
    // key reads an object's member name and the colon.
    def key(): Boolean = { space(); if (!string()) return false; space(); if (i < to && b(i) == ':') { i += 1; true } else false }
    while (true) {
      // a value is next
      space()
      if (i >= to) return -1
      var opened = false
      if (depth >= limit && (b(i) == '{' || b(i) == '[')) return -1
      (b(i): @annotation.switch) match {
        case '{' =>
          i += 1; space()
          if (i < to && b(i) == '}') i += 1 else { push(true); if (!key()) return -1; opened = true }
        case '[' =>
          i += 1; space()
          if (i < to && b(i) == ']') i += 1 else { push(false); opened = true }
        case '"' => if (!string()) return -1
        case 't' => if (!word("true")) return -1
        case 'f' => if (!word("false")) return -1
        case 'n' => if (!word("null")) return -1
        case _ => if (!number()) return -1
      }
      // a value has ended: close every container the value ends, up to the next value
      var more = opened
      while (!more) {
        if (depth == 0) return i
        space()
        if (i >= to) return -1
        val c = b(i)
        if (c == ',') {
          i += 1
          if (stack(depth - 1) && !key()) return -1
          more = true
        } else if (c == (if (stack(depth - 1)) '}' else ']')) { i += 1; depth -= 1 }
        else return -1
      }
    }
    -1
  }

  /** Whether text is one JSON value, space around the value allowed. */
  def isJson(text: String): Boolean = {
    val b = text.getBytes(StandardCharsets.UTF_8)
    var from = 0
    while (from < b.length && (b(from) == ' ' || b(from) == '\t' || b(from) == '\n' || b(from) == '\r')) from += 1
    var end = jsonEnd(b, from, b.length)
    if (end < 0) return false
    while (end < b.length && (b(end) == ' ' || b(end) == '\t' || b(end) == '\n' || b(end) == '\r')) end += 1
    end == b.length
  }
}
