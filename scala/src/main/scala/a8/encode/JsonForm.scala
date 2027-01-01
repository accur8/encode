package a8.encode

import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.time.{Duration, Instant, LocalDate, LocalTime}

/** The JSON form of a value (spec/README.md, section 4), which a codec writes and reads beside the msgpack form.
  * JSON is the form a person reads and a caller that is not generated from the model writes:
  *
  *   Str, Int, Bool   a string, a number, true or false
  *   Bytes            a string, base64
  *   null             null
  *   a list           an array
  *   a record         an object, a field under the field's name. A reader matches a name without regard to case
  *                    and gives a field the object does not have the field's default. A writer writes every
  *                    field, one that holds its default and one that is null too.
  *   a Map            a list of [key, value] pairs, each key as its own type writes
  *   an enum's case   the case's name, or {"case": name, ...the case's fields} for a case with fields
  *   a union          {"the member's type": value}
  *
  * JsonWriter writes the values of one message as JSON text, in UTF-8.
  */
final class JsonWriter(val buf: Buf = new Buf) {

  def toByteArray: Array[Byte] = buf.toByteArray

  /** One character of JSON's own: a bracket, a comma. */
  def raw(c: Char): Unit = buf.put(c)

  def nul(): Unit = buf.putAscii("null")

  def bool(v: Boolean): Unit = buf.putAscii(if (v) "true" else "false")

  def int(i: Long): Unit = buf.putDecimal(i)

  /** s as a JSON string. */
  def str(s: String): Unit = {
    buf.put('"')
    val n = s.length
    val cs = buf.chars(s)
    var start = 0
    var i = 0
    while (i < n) {
      val c = cs(i)
      if (c < 0x20 || c == '"' || c == '\\') {
        buf.putUtf8(cs, start, i)
        c match {
          case '"' | '\\' => buf.put('\\', c)
          case '\n' => buf.put('\\', 'n')
          case '\r' => buf.put('\\', 'r')
          case '\t' => buf.put('\\', 't')
          case _ =>
            buf.putAscii("\\u00")
            buf.put(JsonWriter.hexDigits.charAt(c >> 4), JsonWriter.hexDigits.charAt(c & 0xf))
        }
        start = i + 1
      }
      i += 1
    }
    buf.putUtf8(cs, start, n)
    buf.put('"')
  }

  def bytes(v: Array[Byte]): Unit = {
    buf.put('"')
    buf.put(java.util.Base64.getEncoder.encode(v))
    buf.put('"')
  }

  def num(n: BigDecimal): Unit = buf.putAscii(Prims.numText(n))

  def timestamp(t: Instant): Unit = { buf.put('"'); Prims.putTimestamp(buf, t); buf.put('"') }

  def duration(d: Duration): Unit = str(Prims.durationText(d))

  /** The Date as text: "2026-10-26". A Date outside the years 0000 to 9999 is refused. */
  def date(d: LocalDate): Unit = str(Prims.dateText(d))

  /** The Time as text: "14:30:00.000". */
  def time(t: LocalTime): Unit = str(Prims.timeText(t))

  /** The Money as text: the amount as a Num is written, a space, the currency: "12.50 USD". */
  def money(m: Money): Unit = str(m.toString)

  /** The value in place. */
  def json(j: Json): Unit = if (j == null || j.text.isEmpty) nul() else { buf.putUtf8(j.text); () }

  /** A record's next field: a comma when the field is not the first, then the field's name as JSON and the
    * colon, which `member` holds already written.
    */
  def field(first: Boolean, member: Array[Byte]): Unit = {
    if (!first) buf.put(',')
    buf.put(member)
  }

  /** Opens an enum's case that has fields: {"case":"name" . The case's fields as a record are next (written
    * whole, as {...}), then caseEnd.
    */
  def caseFields(name: String): Unit = { buf.putAscii("{\"case\":"); str(name) }

  /** Closes what caseFields opened. at: the length of the text when the fields' record was begun. The record's
    * opening { becomes the comma after the case's name, so the fields are members of the one object; a case that
    * has fields writes one, so the record is never {}.
    */
  def caseEnd(at: Int): Unit = buf.set(at, ',')

  /** Opens a union's member: {"name": . The value is next, then raw('}'). */
  def tag(name: String): Unit = { buf.put('{'); str(name); buf.put(':') }
}

object JsonWriter {
  private val hexDigits = "0123456789abcdef"

  /** A name as JSON, and the colon: what JsonWriter.field takes. */
  def member(name: String): Array[Byte] = {
    val w = new JsonWriter
    w.str(name)
    w.raw(':')
    w.toByteArray
  }
}

/** JsonReader reads the values of one message from JSON text, in the order the text has them. A reader of a
  * message drives one: the JsonReader knows JSON, the caller knows the message.
  *
  * A name the record does not have is refused, the name and the record's fields in the error, unless
  * passUnknown is set: for a server that takes requests written for a later model than its own.
  */
final class JsonReader private[encode] (b: Array[Byte], val passUnknown: Boolean, limit: Int) {

  /** A reader held to the shared context's maxDepth. */
  def this(b: Array[Byte], passUnknown: Boolean = false) = this(b, passUnknown, MarshalContext.shared.maxDepth)

  /** What the defaults of a schema may still come to, while the reader reads one of them (Schema.Compiler); null for the
    * reader of a message.
    */
  private[encode] var room: DefaultsRoom = null

  private var i = 0
  // how many arrays and objects are open, of which there may be limit (MarshalConfig.maxDepth)
  private var depth = 0
  /** How many arrays and objects are open. */
  private[encode] def openContainers: Int = depth

  // the last name nextKey read: the bytes between the name's quotes, and whether a backslash is among them
  private var keyFrom = 0
  private var keyTo = 0
  private var keyEscaped = false

  /** Where the reader is. */
  def position: Int = i

  private def space(): Unit =
    while (i < b.length && (b(i) == ' ' || b(i) == '\t' || b(i) == '\n' || b(i) == '\r')) i += 1

  /** What the next value in the text is, for an error to say. */
  private def kindName: String = {
    if (i >= b.length) return "the end of the text"
    val c = (b(i) & 0xff).toChar
    if (c == '"') "a string"
    else if (c == '-' || (c >= '0' && c <= '9')) "a number"
    else if (c == '{') "an object"
    else if (c == '[') "an array"
    else if (c == 't' || c == 'f') "a boolean"
    else if (c == 'n') "null"
    else "'" + c + "'"
  }

  private def not(wanted: String): EncodeException =
    new EncodeException(s"expected $wanted and found $kindName at byte $i")

  /** Reads the literal w when w is next. */
  private def word(w: String): Boolean = {
    if (b.length - i < w.length) return false
    var k = 0
    while (k < w.length) { if (b(i + k) != w.charAt(k)) return false; k += 1 }
    i += w.length
    true
  }

  /** Reads the one character c, after any space. */
  private def punct(c: Char, wanted: String): Unit = {
    space()
    if (i < b.length && b(i) == c) i += 1 else throw not(wanted)
  }

  /** Reads the opening of an array or an object, after any space. One past the limit is refused and not read. */
  private def open(c: Char, wanted: String): Unit = {
    space()
    if (i >= b.length || b(i) != c) throw not(wanted)
    if (depth >= limit) throw Encode.tooDeep(limit, i)
    i += 1
    depth += 1
  }

  /** Reads the close of an array or an object, after any space. */
  private def close(c: Char, wanted: String): Unit = { punct(c, wanted); depth -= 1 }

  /** Reads a null when a null is next, and says whether one was. */
  def nul(): Boolean = { space(); word("null") }

  def bool(): Boolean = {
    space()
    if (word("true")) true else if (word("false")) false else throw not("a boolean")
  }

  /** The text of the number that is next. */
  private def number(): String = {
    space()
    val start = i
    while (i < b.length && { val c = b(i); (c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E' }) i += 1
    if (i == start) throw not("a number")
    new String(b, start, i - start, StandardCharsets.ISO_8859_1)
  }

  /** An Int: a number with no fraction that an Int holds, from the number's digits. */
  def int(): Long = {
    space()
    // Up to eighteen digits, which 64 bits hold whatever the digits are, are read in place.
    var k = i
    val negative = k < b.length && b(k) == '-'
    if (negative) k += 1
    val first = k
    var v = 0L
    while (k < b.length && k - first < 19 && b(k) >= '0' && b(k) <= '9') { v = v * 10 + (b(k) - '0'); k += 1 }
    val digits = k - first
    if (digits >= 1 && digits <= 18 && !(digits > 1 && b(first) == '0') && !(k < b.length && { val c = b(k); c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-' })) {
      i = k
      return if (negative) -v else v
    }
    val text = number()
    def notAnInt = new EncodeException(s"the number $text at byte ${i - text.length} is not an Int")
    if (!Prims.isNum(text)) throw notAnInt // parseLong takes 007 and +5, which JSON does not
    try java.lang.Long.parseLong(text)
    catch { case _: NumberFormatException => throw notAnInt }
  }

  /** Reads a string and answers what the string holds. */
  private def text(wanted: String): String = {
    space()
    if (i >= b.length || b(i) != '"') throw not(wanted)
    val at = i
    val start = i + 1
    var escaped = false
    var k = start
    while (k < b.length) {
      val c = b(k) & 0xff
      if (c == '"') {
        i = k + 1
        return if (escaped) JsonReader.unescape(b, start, k, at) else new String(b, start, k - start, StandardCharsets.UTF_8)
      }
      if (c == '\\') { escaped = true; k += 1 }
      else if (c < 0x20) throw new EncodeException(s"a control character inside the string at byte $at")
      k += 1
    }
    throw new EncodeException(s"the text ends inside the string at byte $at")
  }

  def str(): String = text("a string")

  /** A string of base64. */
  def bytes(): Array[Byte] = {
    space()
    val at = i
    val encoded = text("a string of base64")
    // base64 is written whole, the padding with it: java.util.Base64 alone reads text with no padding.
    if (encoded.length % 4 != 0) throw new EncodeException(s"the string at byte $at is not base64: the padding is missing")
    try java.util.Base64.getDecoder.decode(encoded)
    catch { case e: IllegalArgumentException => throw new EncodeException(s"the string at byte $at is not base64: ${e.getMessage}") }
  }

  def num(): BigDecimal = {
    val text = number()
    try Prims.parseNum(text)
    catch { case e: EncodeException => throw new EncodeException(s"${e.getMessage}, at byte ${i - text.length}") }
  }

  def timestamp(): Instant = {
    space()
    val at = i
    // Text with no backslash is read in place.
    if (i < b.length && b(i) == '"') {
      var k = i + 1
      while (k < b.length && b(k) != '"' && b(k) != '\\') k += 1
      if (k < b.length && b(k) == '"') {
        val millis = Prims.timestampMillis(b, i + 1, k)
        if (millis != Prims.NotATimestamp) { i = k + 1; return inRange(millis, new String(b, at + 1, k - at - 1, StandardCharsets.ISO_8859_1), at) }
      }
    }
    val written = text("a Timestamp, as text")
    val bytes = written.trim.getBytes(StandardCharsets.ISO_8859_1)
    val millis = Prims.timestampMillis(bytes, 0, bytes.length)
    if (millis == Prims.NotATimestamp)
      throw new EncodeException("a Timestamp is written 2026-10-26T14:30:00Z, not \"" + written + "\" at byte " + at)
    inRange(millis, written, at)
  }

  /** The Timestamp of millis, read from the text written at byte at: one outside the years 0000 to 9999 is refused. */
  private def inRange(millis: Long, written: String, at: Int): Instant = {
    if (millis < Prims.MinTimestampMillis || millis > Prims.MaxTimestampMillis)
      throw new EncodeException("the Timestamp \"" + written + "\" at byte " + at + " is outside the years 0000 to 9999")
    Instant.ofEpochMilli(millis)
  }

  def duration(): Duration = {
    space()
    val at = i
    if (i < b.length && b(i) == '"') {
      val written = text("a Duration")
      return try Prims.parseDuration(written)
      catch { case e: EncodeException => throw new EncodeException(s"${e.getMessage} at byte $at") }
    }
    val written = try number() catch { case _: EncodeException => throw not("a Duration: text like \"165.1 s\", or a number of milliseconds") }
    Prims.durationOfNumber(written).getOrElse(throw new EncodeException(s"the number $written at byte $at is not a number of milliseconds a Duration holds"))
  }

  def date(): LocalDate = {
    space()
    val at = i
    val written = text("a Date, as text")
    try Prims.parseDate(written)
    catch { case e: EncodeException => throw new EncodeException(s"${e.getMessage} at byte $at") }
  }

  def time(): LocalTime = {
    space()
    val at = i
    val written = text("a Time, as text")
    try Prims.parseTime(written)
    catch { case e: EncodeException => throw new EncodeException(s"${e.getMessage} at byte $at") }
  }

  def money(): Money = {
    space()
    val at = i
    val written = text("a Money, as text")
    try Prims.parseMoney(written)
    catch { case e: EncodeException => throw new EncodeException(s"${e.getMessage} at byte $at") }
  }

  /** One value of any kind: the value's text, as the text has the value. */
  def json(): Json = {
    space()
    val start = i
    skip(Int.MaxValue) // the inside of a Json is not the message's nesting
    Json(new String(b, start, i - start, StandardCharsets.UTF_8))
  }

  /** Reads past one value of any kind: the value of a field the record does not have. The value is held to
    * JSON's grammar, so text that is not JSON is refused wherever in a message the text is, and to the limit on how
    * deep the message nests.
    */
  def skip(): Unit = skip(limit)

  private def skip(limit: Int): Unit = {
    space()
    if (i >= b.length) throw not("a value")
    val start = i
    val end = Prims.jsonEnd(b, i, b.length, limit - depth)
    if (end < 0) {
      span(limit)
      throw new EncodeException(s"the value at byte $start is not JSON")
    }
    i = end
  }

  /** Reads to the end of one value by its brackets and quotes alone: where text that is not JSON goes wrong, or
    * nests past the limit, for skip's error to say, as the Go library's reader says.
    */
  private def span(limit: Int): Unit = {
    var inside = 0
    while (true) {
      space()
      if (i >= b.length) throw not("a value")
      val c = b(i)
      if (c == '{' || c == '[') { if (depth + inside >= limit) throw Encode.tooDeep(limit, i); inside += 1; i += 1 }
      else if (c == '}' || c == ']') { if (inside == 0) throw not("a value"); inside -= 1; i += 1 }
      else if (c == ',' || c == ':') { if (inside == 0) throw not("a value"); i += 1 }
      else if (c == '"') text("a string")
      else if (c == '-' || (c >= '0' && c <= '9')) number()
      else if (!word("true") && !word("false") && !word("null")) throw not("a value")
      if (inside == 0) return
    }
  }

  /** The opening of an array. arrayMore is next, before each value. */
  def arrayOpen(): Unit = open('[', "an array")

  /** Whether the array has another value, reading up to that value: the comma before it, or the array's close
    * when there is none. first: whether the value would be the array's first.
    */
  def arrayMore(first: Boolean): Boolean = more(first, ']', "a value or the end of the array")

  private def more(first: Boolean, closing: Char, wanted: String): Boolean = {
    space()
    if (i < b.length && b(i) == closing) { i += 1; depth -= 1; return false }
    if (!first) {
      if (i >= b.length || b(i) != ',') throw not("a comma or " + closing)
      i += 1
    }
    if (i >= b.length) throw not(wanted)
    true
  }

  /** The opening of a Map: a list of [key, value] pairs. mapMore is next. */
  def mapOpen(): Unit = open('[', "a Map, which is a list of [key, value] pairs")

  /** Whether the Map has another pair, reading up to that pair's key. The key is next, then pairValue, the value
    * and pairEnd.
    */
  def mapMore(first: Boolean): Boolean =
    if (!more(first, ']', "a [key, value] pair or the end of the Map")) false
    else { open('[', "a [key, value] pair"); true }

  /** Reads from a pair's key up to the pair's value. */
  def pairValue(): Unit = punct(',', "a comma and the pair's value")

  /** The close of a pair. */
  def pairEnd(): Unit = close(']', "the end of the pair: a key and a value")

  /** The opening of an object. key is next, before each value. */
  def objectOpen(): Unit = open('{', "an object")

  /** The next member's name and the colon; null at the object's close. */
  private def name(first: Boolean): String = {
    if (!more(first, '}', "a name or the end of the object")) return null
    val out = text("a name")
    punct(':', "a colon")
    out
  }

  /** Reads the name of a record's next field, and says whether there is one: false at the object's close. keyIs
    * says which field the name is. first: as arrayMore's.
    */
  def nextKey(first: Boolean): Boolean = {
    if (!more(first, '}', "a name or the end of the object")) return false
    space()
    if (i >= b.length || b(i) != '"') throw not("a name")
    val at = i
    var k = i + 1
    var escaped = false
    while (k < b.length && b(k) != '"') {
      val c = b(k) & 0xff
      if (c == '\\') { escaped = true; k += 1 }
      else if (c < 0x20) throw new EncodeException(s"a control character inside the string at byte $at")
      k += 1
    }
    if (k >= b.length) throw new EncodeException(s"the text ends inside the string at byte $at")
    keyFrom = at + 1
    keyTo = k
    keyEscaped = escaped
    i = k + 1
    punct(':', "a colon")
    true
  }

  /** Whether the name nextKey read is the field `name`, without regard to case. name: the field's name in lower
    * case, as JsonReader.name makes one.
    */
  def keyIs(name: Array[Byte]): Boolean = {
    if (keyEscaped) return java.util.Arrays.equals(JsonReader.name(keyText), name)
    if (keyTo - keyFrom != name.length) return false
    var k = 0
    while (k < name.length) {
      val c = b(keyFrom + k)
      if ((if (c >= 'A' && c <= 'Z') c + 32 else c.toInt) != name(k)) return false
      k += 1
    }
    true
  }

  /** The name nextKey read, as the text has the name. */
  def keyText: String =
    if (keyEscaped) JsonReader.unescape(b, keyFrom, keyTo, keyFrom - 1) else new String(b, keyFrom, keyTo - keyFrom, StandardCharsets.UTF_8)

  /** The name of a record's next field, in lower case: a field's name is matched without regard to case. The
    * answer is null at the object's close. first: as arrayMore's.
    */
  def key(first: Boolean): String = if (nextKey(first)) JsonReader.lower(keyText) else null

  /** An error when anything but space follows the message. */
  def done(): Unit = {
    space()
    if (i != b.length) throw new EncodeException(s"${b.length - i} bytes follow the end of the message, from byte $i")
  }

  /** The place in names of the name that is next. what: "a case" or "a member". */
  private def index(names: IndexedSeq[String], name: String, what: String): Int = {
    space()
    if (i >= b.length || b(i) != '"') throw not(what + " by name").at(name)
    val written = try text("a name") catch { case e: EncodeException => throw e.at(name) }
    JsonReader.nameIndex(written, names, name, what)
  }

  /** What a reader of a record does with the name key last answered when the record has no field of that name:
    * the name and its value are read past when the reader passes unknown names over, and refused otherwise.
    * fields: the record's fields, for the error to list.
    */
  def unknown(record: String, fields: String): Unit =
    if (passUnknown) { try skip() catch { case e: EncodeException => throw e.at(record) } }
    else throw new EncodeException(record + ": the text has the member \"" + keyText + "\", and " + record + " has no field of that name: the fields of " + record + " are " + fields)

  /** The case of the enum `name`, whose cases have no fields: the case's name without regard to case. names: the
    * cases in the order of their indexes.
    */
  def caseOf(names: IndexedSeq[String], name: String): Int = index(names, name, "a case")

  /** Which member of the union `name` is next, up to the value: {"name": . The value is next, and tagEnd after
    * the value. names: the members in the order of their indexes.
    */
  def tag(names: IndexedSeq[String], name: String): Int = {
    val member =
      try { open('{', "an object with one name, a member of " + name); this.name(true) }
      catch { case e: EncodeException => throw e.at(name) }
    if (member == null) throw new EncodeException(s"$name: expected an object with one name, a member of $name, and found an empty object")
    JsonReader.nameIndex(member, names, name, "a member")
  }

  /** The close of what tag opened. */
  def tagEnd(): Unit = close('}', "the end of the object: one name and its value")

  /** Which case of the enum `name`, an enum with a case that has fields, is next:
    *
    *   the name alone              the answer is the case's index, and the case is read.
    *   {"case": name, ...fields}   the member "case" is found wherever the object has it, and the reader is left
    *                               at the object's opening: the answer is -1 - the index. The case's fields are
    *                               read from there as a record, which passes over "case"; skip reads past a case
    *                               with none.
    *
    * names: the cases in the order of their indexes.
    */
  def caseTag(names: IndexedSeq[String], name: String): Int = {
    space()
    if (i >= b.length || b(i) != '{') return index(names, name, "a case")
    if (depth >= limit) throw Encode.tooDeep(limit, i).at(name)
    val open = i
    i += 1
    depth += 1
    var first = true
    while (true) {
      val member = try this.name(first) catch { case e: EncodeException => throw e.at(name) }
      first = false
      if (member == null)
        throw new EncodeException(s"$name: the object at byte $open has no member \"case\", which names a case of $name (${names.mkString(", ")})")
      if (member.equalsIgnoreCase("case")) {
        val found = index(names, name, "a case")
        i = open
        depth -= 1
        return -1 - found
      }
      // With no limit: what is passed over is read again as what it is, and may be a Json, whose inside has none.
      try skip(Int.MaxValue) catch { case e: EncodeException => throw e.at(name) }
    }
    0
  }
}

object JsonReader {

  /** A field's name as keyIs takes one: in lower case, in UTF-8. */
  def name(field: String): Array[Byte] = lower(field).getBytes(StandardCharsets.UTF_8)

  /** s with A to Z in lower case. */
  def lower(s: String): String = {
    var k = 0
    while (k < s.length && !(s.charAt(k) >= 'A' && s.charAt(k) <= 'Z')) k += 1
    if (k == s.length) return s
    val out = new java.lang.StringBuilder(s.length)
    k = 0
    while (k < s.length) {
      val c = s.charAt(k)
      out.append(if (c >= 'A' && c <= 'Z') (c + 32).toChar else c)
      k += 1
    }
    out.toString
  }

  private def nameIndex(written: String, names: IndexedSeq[String], name: String, what: String): Int = {
    var k = 0
    while (k < names.length) {
      if (names(k).equalsIgnoreCase(written)) return k
      k += 1
    }
    throw new EncodeException(name + ": \"" + written + "\" is not " + what + " of " + name + " (" + names.mkString(", ") + ")")
  }

  private def hex4(b: Array[Byte], from: Int, to: Int): Int = {
    if (from + 4 > to) return -1
    var n = 0
    var k = from
    while (k < from + 4) {
      val c = b(k)
      val digit =
        if (c >= '0' && c <= '9') c - '0'
        else if (c >= 'a' && c <= 'f') c - 'a' + 10
        else if (c >= 'A' && c <= 'F') c - 'A' + 10
        else return -1
      n = (n << 4) | digit
      k += 1
    }
    n
  }

  /** The bytes of a string between its quotes, each backslash sequence replaced by what the sequence stands for.
    * at: where the string is, for an error to say.
    */
  private def unescape(b: Array[Byte], from: Int, to: Int, at: Int): String = {
    val out = new java.lang.StringBuilder(to - from)
    var run = from
    var k = from
    while (k < to) {
      if (b(k) != '\\') k += 1
      else {
        out.append(new String(b, run, k - run, StandardCharsets.UTF_8))
        k += 1
        if (k < to) {
          b(k) match {
            case '"' => out.append('"')
            case '\\' => out.append('\\')
            case '/' => out.append('/')
            case 'n' => out.append('\n')
            case 'r' => out.append('\r')
            case 't' => out.append('\t')
            case 'b' => out.append('\b')
            case 'f' => out.append('\f')
            case 'u' =>
              val unit = hex4(b, k + 1, to)
              if (unit < 0) throw new EncodeException("a \\u that four hex digits do not follow, in the string at byte " + at)
              k += 4
              val char = unit.toChar
              if (Character.isSurrogate(char)) {
                // the second half of a pair follows as its own \u
                val low = if (k + 2 < to && b(k + 1) == '\\' && b(k + 2) == 'u') hex4(b, k + 3, to) else -1
                if (Character.isHighSurrogate(char) && low >= 0 && Character.isLowSurrogate(low.toChar)) {
                  out.append(char).append(low.toChar)
                  k += 6
                } else out.append('�')
              } else out.append(char)
            case other => throw new EncodeException("\\" + other.toChar + " is not an escape, in the string at byte " + at)
          }
          k += 1
        }
        run = k
      }
    }
    if (run < to) out.append(new String(b, run, to - run, StandardCharsets.UTF_8))
    out.toString
  }
}
