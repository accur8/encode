package a8.encode

import java.math.{BigDecimal, BigInteger}
import java.time.{Duration, Instant, ZoneOffset}
import java.time.format.DateTimeFormatter
import java.nio.charset.StandardCharsets

/** Json is any JSON value, held as the value's text (spec/README.md, sections 3 and 4). */
final case class Json(text: String)

object Json {
  val Null: Json = Json("null")
}

/** The four types of the model that are not a type of the Scala language, and the rules of their text:
  *
  *   Num        java.math.BigDecimal: a coefficient and a scale, both held, so 1.5 and 1.50 are two Nums that
  *              are equal as numbers
  *   Timestamp  java.time.Instant, to the millisecond
  *   Duration   java.time.Duration, to the millisecond
  *   Json       Json
  *
  * A Timestamp and a Duration are held to the millisecond: a finer part of a value is dropped when the value is
  * written.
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

  /** The Num of a decimal's text, as JSON writes a number: "-12.50", "1.5E+3". */
  def parseNum(text: String): BigDecimal = {
    if (!isNum(text)) throw new EncodeException("\"" + text + "\" is not a Num: a Num is written like -12.50")
    var mantissa = text
    var exponent = 0L
    val e = exponentAt(text)
    if (e >= 0) {
      exponent =
        try java.lang.Long.parseLong(text.substring(e + 1))
        catch { case _: NumberFormatException => throw new EncodeException(s"the Num $text: the exponent is past what a scale holds, 32 bits") }
      mantissa = text.substring(0, e)
    }
    var scale = -exponent
    val point = mantissa.indexOf('.')
    if (point >= 0) {
      scale += mantissa.length - point - 1
      mantissa = mantissa.substring(0, point) + mantissa.substring(point + 1)
    }
    if (scale > Int.MaxValue || scale < Int.MinValue)
      throw new EncodeException(s"the Num $text: the scale $scale is past what a scale holds, 32 bits")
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

  private val timestampFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

  private val MillisPerDay = 86400000L

  /** A Timestamp as text: UTC, to the millisecond, "2026-10-26T14:30:00.000Z". */
  def timestampText(t: Instant): String = { val b = new Buf(24); putTimestamp(b, t); b.toString }

  /** Writes a Timestamp's text. */
  def putTimestamp(b: Buf, t: Instant): Unit = {
    val ms = t.toEpochMilli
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
    if (year < 0 || year > 9999) { b.putAscii(timestampFormat.format(t)); return }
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
    * millisecond is dropped.
    */
  def parseTimestamp(text: String): Option[Instant] = {
    val b = text.trim.getBytes(StandardCharsets.ISO_8859_1)
    val millis = timestampMillis(b, 0, b.length)
    if (millis == NotATimestamp) None else Some(Instant.ofEpochMilli(millis))
  }

  /** Where the JSON value that begins at b(from) ends, or -1 when the bytes from there are not one JSON value by
    * JSON's grammar. No space before the value is read. The value's nesting is held in a stack of its own, so a
    * value nested deep does not use the thread's stack.
    */
  def jsonEnd(b: Array[Byte], from: Int, to: Int): Int = {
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
