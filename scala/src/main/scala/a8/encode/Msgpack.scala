package a8.encode

import java.math.{BigDecimal, BigInteger}
import java.nio.charset.StandardCharsets
import java.time.{Duration, Instant, LocalDate, LocalTime}

/** The msgpack form of a value (spec/README.md, section 3):
  *
  *   Str, Int, Bool   msgpack str, int, bool
  *   Bytes            msgpack bin
  *   null             msgpack nil
  *   a list           msgpack array
  *   a record         msgpack array of the record's fields, in the order of the fields' names in lower case
  *   a Map            msgpack map
  *   an enum's case   the case's index, the cases in the order of their names in lower case; a case with fields
  *                    is the array [index, the case's fields as a record]
  *   a union          the array [index, value], the members in the order of their names in lower case
  *
  * A field's name is not on the wire: the writer and the reader hold the same schema hash, which says they agree
  * on the fields and their order.
  *
  * Writer writes the values of one message, in the order the message's schema has them.
  */
final class Writer(val buf: Buf = new Buf) {

  /** What the writer's defaults may still add to the message a transcoder writes; null for any other Writer. */
  private[encode] var room: DefaultsRoom = null

  def toByteArray: Array[Byte] = buf.toByteArray

  def nil(): Unit = buf.put(0xc0)

  def bool(v: Boolean): Unit = buf.put(if (v) 0xc3 else 0xc2)

  /** i in the shortest msgpack integer that holds i. */
  def int(i: Long): Unit =
    if (i >= -32 && i < 128) buf.put(i.toInt)
    else if (i >= 0 && i < (1L << 8)) buf.put(0xcc, i.toInt)
    else if (i >= 0 && i < (1L << 16)) { buf.put(0xcd); buf.putBigEndian(i, 2) }
    else if (i >= 0 && i < (1L << 32)) { buf.put(0xce); buf.putBigEndian(i, 4) }
    else if (i < 0 && i >= Byte.MinValue) buf.put(0xd0, i.toInt)
    else if (i < 0 && i >= Short.MinValue) { buf.put(0xd1); buf.putBigEndian(i, 2) }
    else if (i < 0 && i >= Int.MinValue) { buf.put(0xd2); buf.putBigEndian(i, 4) }
    else { buf.put(0xd3); buf.putBigEndian(i, 8) }

  def str(s: String): Unit = {
    // The opening holds the count of bytes, which is the count of chars unless a char is not ASCII: the opening
    // is given the room the count of chars takes, and the text moves over when the bytes take a longer one.
    val gap = Writer.strOpening(s.length)
    val at = buf.reserve(gap)
    val n = buf.putUtf8(s)
    val opening = Writer.strOpening(n)
    if (opening != gap) buf.shift(at + gap, opening - gap)
    if (opening == 1) buf.set(at, 0xa0 | n)
    else if (opening == 2) { buf.set(at, 0xd9); buf.set(at + 1, n) }
    else if (opening == 3) { buf.set(at, 0xda); buf.setBigEndian(at + 1, n, 2) }
    else { buf.set(at, 0xdb); buf.setBigEndian(at + 1, n, 4) }
  }

  def bytes(v: Array[Byte]): Unit = {
    val n = v.length
    if (n < (1 << 8)) buf.put(0xc4, n)
    else if (n < (1 << 16)) { buf.put(0xc5); buf.putBigEndian(n, 2) }
    else { buf.put(0xc6); buf.putBigEndian(n, 4) }
    buf.put(v)
  }

  /** Opens an array of n values: a list of n elements, or a record of n fields. */
  def arrayLen(n: Int): Unit =
    if (n < 16) buf.put(0x90 | n)
    else if (n < (1 << 16)) { buf.put(0xdc); buf.putBigEndian(n, 2) }
    else { buf.put(0xdd); buf.putBigEndian(n, 4) }

  /** Opens a map of n entries: n keys, each followed by its value. */
  def mapLen(n: Int): Unit =
    if (n < 16) buf.put(0x80 | n)
    else if (n < (1 << 16)) { buf.put(0xde); buf.putBigEndian(n, 2) }
    else { buf.put(0xdf); buf.putBigEndian(n, 4) }

  /** The Num as an array of two: the coefficient and the scale. The coefficient is an int when 64 bits hold the
    * coefficient, else a bin: the coefficient in two's complement, the high byte first, in the fewest bytes.
    */
  def num(n: BigDecimal): Unit = {
    arrayLen(2)
    coefficientScale(n)
  }

  /** A Num's coefficient and scale, the two values of a Num's array. */
  private def coefficientScale(n: BigDecimal): Unit = {
    val c = n.unscaledValue
    if (c.bitLength <= 63) int(c.longValue) else bytes(c.toByteArray)
    int(n.scale.toLong)
  }

  /** A Timestamp: one outside the years 0000 to 9999 is refused. */
  def timestamp(t: Instant): Unit = int(Prims.timestampWritten(t))

  def duration(d: Duration): Unit = int(Prims.millis(d))

  /** The Date as an int: days since 1970-01-01. A Date outside the years 0000 to 9999 is refused. */
  def date(d: LocalDate): Unit = int(Prims.dateDays(d))

  /** The Time as an int: milliseconds since midnight. */
  def time(t: LocalTime): Unit = int(Prims.timeMillis(t))

  /** The Money as an array of three: the amount's coefficient and scale, as a Num writes them, then the currency,
    * a str.
    */
  def money(m: Money): Unit = {
    arrayLen(3)
    coefficientScale(m.amount)
    str(m.currency)
  }

  /** The JSON text. */
  def json(j: Json): Unit = str(if (j == null || j.text.isEmpty) "null" else j.text)
}

object Writer {

  /** How many bytes open a str of n bytes. */
  private def strOpening(n: Int): Int = if (n < 32) 1 else if (n < (1 << 8)) 2 else if (n < (1 << 16)) 3 else 5
}

/** Reader reads the values of one message in the order the message's schema has them.
  *
  * The reader counts the arrays and maps that are open, by the values each has left, and refuses one that opens past
  * the limit (MarshalConfig.maxDepth): the code that calls a Reader calls itself for each level of a type that holds
  * itself.
  *
  * i: where the next value starts, which a transcoder reads and copies by (Transcoder). limit: how many containers may
  * be open. base: how many are open around the reader, which it does not close (inner).
  */
final class Reader private (private[encode] val b: Array[Byte], private[encode] var i: Int, limit: Int, base: Int) {

  /** A reader held to the shared context's maxDepth. */
  def this(b: Array[Byte]) = this(b, 0, MarshalContext.shared.maxDepth, 0)

  private[encode] def this(b: Array[Byte], limit: Int) = this(b, 0, limit, 0)

  // The values not read yet of the innermost container. A value read takes one from left and does nothing else, so left
  // goes below zero when the container has ended and values after it have been read: each of those is the container's
  // around it, and open puts that right before the next container opens.
  private var left = 0
  // how many containers are open, those around the reader with them
  private var open = base
  // left of each container around the innermost, the outermost first
  private var outer = new Array[Int](8)
  // the sum of outer: with left, every value the message still owes
  private var held = 0L

  /** How many containers are open: right when one has just opened, and until a value is read. */
  private[encode] def depth: Int = open

  /** A reader of `b` from `i` on, of a value that has `depth` containers open around it: they count toward the limit,
    * and the reader does not close them.
    */
  private[encode] def inner(b: Array[Byte], i: Int, depth: Int): Reader = new Reader(b, i, limit, depth)

  /** Closes each container that has ended, and counts one of n values whose opening, at byte at, has been read. One
    * past the limit is refused, and the reader is left at its opening. One is refused too when its values, with those
    * every container around it still has to come, are more than the bytes left: a value is a byte at the least. Each
    * count alone is held to the bytes left before opened, and would let lists inside lists each claim the same bytes.
    */
  private def opened(n: Int, at: Int): Unit = {
    while (left <= 0 && open > base) { open -= 1; val around = outer(open - base); left += around; held -= around }
    if (open >= limit) { i = at; throw Encode.tooDeep(limit, at) }
    left -= 1 // the container is a value of the one around it, which stays open however few that one has left
    if (n > 0) {
      val k = open - base
      if (k == 0) left = 0 // no container is open, and the values read before this one are owed to none
      held += left
      if (held + n > b.length - i) throw new EncodeException(s"${held + n} values are still to come at byte $i, and the message has ${b.length - i} bytes left")
      if (k == outer.length) outer = java.util.Arrays.copyOf(outer, 2 * k)
      outer(k) = left
      open += 1
      left = n
    }
  }

  /** What the next value on the wire is, for an error to say. */
  private def kindName: String = {
    if (i >= b.length) return "the end of the message"
    val c = b(i) & 0xff
    if (c < 0x80 || c >= 0xe0 || (c >= 0xcc && c <= 0xd3)) "an integer"
    else if ((c & 0xf0) == 0x90 || c == 0xdc || c == 0xdd) "an array"
    else if ((c & 0xe0) == 0xa0 || (c >= 0xd9 && c <= 0xdb)) "a string"
    else if (c == 0xc0) "nil"
    else if (c == 0xc2 || c == 0xc3) "a boolean"
    else if (c >= 0xc4 && c <= 0xc6) "bytes"
    else if ((c & 0xf0) == 0x80 || c == 0xde || c == 0xdf) "a map"
    else if (c == 0xca || c == 0xcb) "a float"
    else f"the msgpack byte 0x$c%02x"
  }

  private def not(wanted: String): EncodeException =
    new EncodeException(s"expected $wanted and found $kindName at byte $i")

  /** A big-endian length of `size` bytes that follows the byte at i. */
  private def length(size: Int, wanted: String): Int = {
    if (b.length - i < 1 + size) throw new EncodeException(s"the message ends inside $wanted at byte $i")
    var n = 0L
    var k = 1
    while (k <= size) { n = (n << 8) | (b(i + k) & 0xff); k += 1 }
    i += 1 + size
    // A length no array of bytes holds is a length the message does not back.
    if (n > Int.MaxValue) Int.MaxValue else n.toInt
  }

  /** Reads a nil when a nil is next, and says whether one was. */
  def nil(): Boolean =
    if (i < b.length && b(i) == 0xc0.toByte) { i += 1; left -= 1; true } else false

  def bool(): Boolean = {
    if (i < b.length) {
      val c = b(i) & 0xff
      if (c == 0xc2) { i += 1; left -= 1; return false }
      if (c == 0xc3) { i += 1; left -= 1; return true }
    }
    throw not("a boolean")
  }

  /** An integer written in any msgpack integer form. An unsigned value past the largest Int is refused. */
  def int(): Long = {
    if (i >= b.length) throw not("an integer")
    val c = b(i) & 0xff
    if (c < 0x80) { i += 1; left -= 1; return c.toLong }
    if (c >= 0xe0) { i += 1; left -= 1; return c.toByte.toLong }
    if (c >= 0xcc && c <= 0xd3) {
      val size = 1 << ((c - 0xcc) & 3)
      if (b.length - i < 1 + size) throw new EncodeException(s"the message ends inside an integer at byte $i")
      var u = 0L
      var k = 1
      while (k <= size) { u = (u << 8) | (b(i + k) & 0xff); k += 1 }
      if (c <= 0xcf) {
        if (u < 0) throw new EncodeException(s"the integer ${java.lang.Long.toUnsignedString(u)} at byte $i is past the largest Int")
        i += 1 + size
        left -= 1
        return u
      }
      i += 1 + size
      left -= 1
      return size match {
        case 1 => u.toByte.toLong
        case 2 => u.toShort.toLong
        case 4 => u.toInt.toLong
        case _ => u
      }
    }
    throw not("an integer")
  }

  def str(): String = {
    if (i >= b.length) throw not("a string")
    val c = b(i) & 0xff
    val n =
      if ((c & 0xe0) == 0xa0) { i += 1; c & 0x1f }
      else if (c >= 0xd9 && c <= 0xdb) length(1 << (c - 0xd9), "a string")
      else throw not("a string")
    if (b.length - i < n) throw new EncodeException(s"the message ends inside a string of $n bytes at byte $i")
    val out = new String(b, i, n, StandardCharsets.UTF_8)
    i += n
    left -= 1
    out
  }

  /** A bin. The answer is a copy: the reader's bytes can be used again. */
  def bytes(): Array[Byte] = {
    if (i >= b.length || (b(i) & 0xff) < 0xc4 || (b(i) & 0xff) > 0xc6) throw not("bytes")
    val n = length(1 << ((b(i) & 0xff) - 0xc4), "bytes")
    if (b.length - i < n) throw new EncodeException(s"the message ends inside $n bytes at byte $i")
    val out = java.util.Arrays.copyOfRange(b, i, i + n)
    i += n
    left -= 1
    out
  }

  /** The opening of an array: how many values the array holds. A count greater than the bytes left is refused,
    * so a reader never allocates for a count the message cannot back.
    */
  def arrayLen(): Int = {
    val at = i
    val n = arrayOpening()
    opened(n, at)
    n
  }

  /** arrayLen, the array not counted: opened is next. */
  private def arrayOpening(): Int = {
    if (i >= b.length) throw not("an array")
    val c = b(i) & 0xff
    val n =
      if ((c & 0xf0) == 0x90) { i += 1; c & 0x0f }
      else if (c == 0xdc) length(2, "an array")
      else if (c == 0xdd) length(4, "an array")
      else throw not("an array")
    if (n > b.length - i) throw new EncodeException(s"an array of $n values at byte $i, and the message has ${b.length - i} bytes left")
    n
  }

  /** Whether an array is next. Nothing is read. */
  def isArray: Boolean = {
    if (i >= b.length) return false
    val c = b(i) & 0xff
    (c & 0xf0) == 0x90 || c == 0xdc || c == 0xdd
  }

  /** The opening of a map: how many entries the map holds. A count the bytes left cannot back (an entry is two
    * bytes at the least) is refused.
    */
  def mapLen(): Int = {
    if (i >= b.length) throw not("a map")
    val at = i
    val c = b(i) & 0xff
    val n =
      if ((c & 0xf0) == 0x80) { i += 1; c & 0x0f }
      else if (c == 0xde) length(2, "a map")
      else if (c == 0xdf) length(4, "a map")
      else throw not("a map")
    if (n > (b.length - i) / 2) throw new EncodeException(s"a map of $n entries at byte $i, and the message has ${b.length - i} bytes left")
    opened(2 * n, at)
    n
  }

  /** The opening of an index with a value, [index, value]: a union's member, or an enum's case that has fields.
    * The answer is the index, and the value is next.
    */
  def tagged(): Long = {
    val at = i
    val n = arrayLen()
    if (n != 2) throw new EncodeException(s"expected an index and a value and found an array of $n values at byte $at")
    int()
  }

  /** The opening of the record `name`, which has `fields` fields. */
  def record(fields: Int, name: String): Unit = {
    val n = try arrayLen() catch { case e: EncodeException => throw e.at(name) }
    if (n != fields) throw new EncodeException(s"$name: the record on the wire has $n fields and $name has $fields")
  }

  /** Reads past one value of any type the msgpack form has. The values still to be read past are a count and not
    * calls inside calls, so a value nested deep does not use the thread's stack. One that nests past the limit is
    * refused, as by any read.
    */
  def skip(): Unit = {
    var unread = 1L
    while (unread > 0) {
      if (i >= b.length) throw not("a value")
      val c = b(i) & 0xff
      if (c < 0x80 || c >= 0xe0 || c == 0xc0 || c == 0xc2 || c == 0xc3) { i += 1; left -= 1 }
      else if (c >= 0xcc && c <= 0xd3) int()
      else if ((c & 0xe0) == 0xa0 || (c >= 0xd9 && c <= 0xdb)) str()
      else if (c >= 0xc4 && c <= 0xc6) {
        val n = length(1 << (c - 0xc4), "bytes")
        if (b.length - i < n) throw new EncodeException(s"the message ends inside $n bytes at byte $i")
        i += n
        left -= 1
      } else if ((c & 0xf0) == 0x90 || c == 0xdc || c == 0xdd) unread += arrayLen()
      else if ((c & 0xf0) == 0x80 || c == 0xde || c == 0xdf) unread += 2L * mapLen()
      else throw not("a value")
      unread -= 1
    }
  }

  /** An error when bytes follow the message. */
  def done(): Unit =
    if (i != b.length) throw new EncodeException(s"${b.length - i} bytes follow the end of the message")

  def num(): BigDecimal = {
    val at = i
    val count = try arrayOpening() catch { case _: EncodeException => throw not("a Num: an array of the coefficient and the scale") }
    opened(count, at)
    if (count != 2) throw new EncodeException(s"the array of $count at byte $at is not a Num: a Num is the coefficient and the scale")
    coefficientScale(at, "Num")
  }

  /** A Num's coefficient and scale, the two values of the array that starts at byte at. */
  private def coefficientScale(at: Int, what: String): BigDecimal = {
    var small = 0L
    var large: BigInteger = null
    if (i < b.length && (b(i) & 0xff) >= 0xc4 && (b(i) & 0xff) <= 0xc6) {
      val start = i
      val n = length(1 << ((b(i) & 0xff) - 0xc4), "bytes")
      if (b.length - i < n) throw new EncodeException(s"the message ends inside $n bytes at byte $i")
      // Nine bytes or more in the fewest bytes is a coefficient 64 bits do not hold: one number has one form.
      if (n < 9 || (b(i) == 0 && b(i + 1) >= 0) || (b(i) == -1 && b(i + 1) < 0))
        throw new EncodeException(s"the $n bytes at byte $start are not a $what's coefficient: a coefficient an int holds is written as an int, and a longer one in the fewest bytes")
      large = new BigInteger(b, i, n)
      i += n
      left -= 1
    } else small = int()
    val scale = int()
    if (scale > Prims.MaxScale || scale < -Prims.MaxScale)
      throw new EncodeException(s"the $what at byte $at: the scale $scale is past the limit of ${Prims.MaxScale}")
    if (large == null) BigDecimal.valueOf(small, scale.toInt) else new BigDecimal(large, scale.toInt)
  }

  /** A Timestamp: a count of milliseconds outside the years 0000 to 9999 is refused. */
  def timestamp(): Instant = { val at = i; Prims.timestampRead(int(), at) }

  /** A count of milliseconds. A count longer than a Duration holds in every library, about 292 years, is
    * refused.
    */
  def duration(): Duration = {
    val at = i
    val millis = int()
    if (millis > Prims.MaxDurationMillis || millis < -Prims.MaxDurationMillis)
      throw new EncodeException(s"the Duration of $millis ms at byte $at is longer than a Duration holds")
    Duration.ofMillis(millis)
  }

  /** A count of days since 1970-01-01. A count outside the years 0000 to 9999 is refused. */
  def date(): LocalDate = {
    val at = i
    val days = int()
    if (days < Prims.MinDateDays || days > Prims.MaxDateDays)
      throw new EncodeException(s"the Date of $days days at byte $at is outside the years 0000 to 9999")
    LocalDate.ofEpochDay(days)
  }

  /** A count of milliseconds since midnight. A count that is not 0 to 86399999 is refused. */
  def time(): LocalTime = {
    val at = i
    val millis = int()
    if (millis < 0 || millis >= Prims.MillisPerDayOfTime)
      throw new EncodeException(s"the Time of $millis ms at byte $at is not a time of day: a Time is 0 to 86399999 ms")
    LocalTime.ofNanoOfDay(millis * 1000000L)
  }

  def money(): Money = {
    val at = i
    val count = try arrayOpening() catch { case _: EncodeException => throw not("a Money: an array of the coefficient, the scale and the currency") }
    opened(count, at)
    if (count != 3) throw new EncodeException(s"the array of $count at byte $at is not a Money: a Money is the coefficient, the scale and the currency")
    val amount = coefficientScale(at, "Money")
    val codeAt = i
    val code = str()
    if (!Prims.isCurrency(code)) throw new EncodeException("the currency \"" + code + "\" at byte " + codeAt + " is not three upper-case letters, like USD")
    Money(amount, code)
  }

  def json(): Json = {
    val at = i
    val text = str()
    if (!Prims.isJson(text)) throw new EncodeException(s"the text at byte $at is not JSON")
    Json(text)
  }
}

object Encode {

  /** The error of reading an index the enum or union `name` has nothing at. what: "a case", "a case without
    * fields", "a case with fields", "a member".
    */
  def noCase(name: String, index: Long, what: String): EncodeException =
    new EncodeException(s"$name: the index $index is not $what of $name")

  /** The error of an array, a map or an object that opens past the limit, in both forms. */
  private[encode] def tooDeep(limit: Int, at: Int): EncodeException =
    new EncodeException(s"the message nests deeper than the limit of $limit levels at byte $at")

  /** body, an error from body said to be met at `where`: what generated code reads and writes each field in. */
  inline def at[A](where: String)(inline body: A): A =
    try body catch { case e: EncodeException => throw e.at(where) }

  /** The member "case" of a JSON object that is an enum's case with fields, as JsonReader.keyIs takes a name. */
  val caseName: Array[Byte] = JsonReader.name("case")

  /** The error of writing an enum or a union that holds no case: null. */
  def noCaseSet(name: String): EncodeException = new EncodeException(s"$name: no case is set")

  /** The error of a JSON object that does not have a field that has no default. path: the record and the field. */
  def jsonMissing(path: String): EncodeException = new EncodeException(s"$path: the field is missing and has no default")

  /** The error of a JSON object that holds one field twice: under one name, or under two that differ only in case. */
  def jsonTwice(path: String): EncodeException = new EncodeException(s"$path: the object holds the field twice")

  /** The error of a case that has fields written in JSON as the case's name alone. */
  def jsonNoValue(path: String): EncodeException = new EncodeException(s"$path: the case has fields, and the text has the case with none")
}
