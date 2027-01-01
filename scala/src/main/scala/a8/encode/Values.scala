package a8.encode

import java.math.BigDecimal
import java.time.{Duration, Instant, LocalDate, LocalTime}

/** A value of a Schema's type, held with no generated code:
  *
  *   Str        String
  *   Int        Long
  *   Num        java.math.BigDecimal
  *   Bool       Boolean
  *   Bytes      Array[Byte]
  *   Timestamp  java.time.Instant
  *   Duration   java.time.Duration
  *   Json       Json
  *   Date       java.time.LocalDate
  *   Time       java.time.LocalTime
  *   Money      Money
  *   null       null
  *   a list     Vector[Any]
  *   a Map      Vector[Entry], in the order read
  *   a record   Record
  *   an enum    CaseValue
  *   a union    MemberValue
  *
  * A Schema's readers answer these, and a Schema's writers take these and refuse anything else. This is the path
  * of a test vector and of a tool; a generated codec reads a message straight into the message's own type.
  */

/** One key and value of a Map. */
final case class Entry(key: Any, value: Any)

/** A record's fields, in the order the model declares them. */
final case class Record(fields: Vector[Any])

/** An enum's case: the case's index in the msgpack form, and the case's fields when the case has fields, else
  * null.
  */
final case class CaseValue(index: Int, fields: Record = null)

/** A union's member: the member's index in the msgpack form, and the value. */
final case class MemberValue(index: Int, value: Any)

private[encode] object Values {

  private def notA(n: Node, v: Any): EncodeException = {
    val held = if (v == null) "null" else v.getClass.getSimpleName
    new EncodeException(s"${n.name}: the value is a $held, which is not how a ${n.name} is held")
  }

  // --- JSON ---

  // readJson is on the thread's stack for each level of a message, with room for all its locals: so a method for each
  // kind, and a T? (which is of no T? itself) is no call more.
  def readJson(t: Node, r: JsonReader): Any = {
    val n = if (t.kind == Node.Nullable) t.elem else t
    if ((n ne t) && r.nul()) null
    else n.kind match {
      case Node.Prim =>
        n.prim match {
          case Type.Str => r.str()
          case Type.Int => r.int()
          case Type.Num => r.num()
          case Type.Bool => r.bool()
          case Type.Bytes => r.bytes()
          case Type.Timestamp => r.timestamp()
          case Type.Duration => r.duration()
          case Type.Date => r.date()
          case Type.Time => r.time()
          case Type.Money => r.money()
          case _ => r.json()
        }
      case Node.List => readJsonList(n, r)
      case Node.Map => readJsonMap(n, r)
      case Node.Record => readJsonRecord(n, r, caseFields = false)
      case Node.Enum => readJsonEnum(n, r)
      case _ => readJsonUnion(n, r)
    }
  }

  private def readJsonList(n: Node, r: JsonReader): Any = {
    r.arrayOpen()
    val list = Vector.newBuilder[Any]
    var count = 0
    while (r.arrayMore(count == 0)) {
      list += (try readJson(n.elem, r) catch { case e: EncodeException => throw e.at(s"[$count]") })
      count += 1
    }
    list.result()
  }

  private def readJsonMap(n: Node, r: JsonReader): Any = {
    r.mapOpen()
    val entries = Vector.newBuilder[Entry]
    var first = true
    while (r.mapMore(first)) {
      first = false
      val key = readJson(n.key, r)
      r.pairValue()
      val value = try readJson(n.elem, r) catch { case e: EncodeException => throw e.at(s"[$key]") }
      r.pairEnd()
      entries += Entry(key, value)
    }
    entries.result()
  }

  private def readJsonEnum(n: Node, r: JsonReader): Any =
    if (!n.anyFields) CaseValue(r.caseOf(n.caseNames, n.name))
    else {
      val tag = r.caseTag(n.caseNames, n.name)
      val bare = tag >= 0
      val i = if (bare) tag else -1 - tag
      val record = n.caseRecords(i)
      if (record == null) {
        if (!bare) r.skip()
        CaseValue(i)
      } else if (bare) throw new EncodeException(s"${record.name}: the case has fields, and the text has the case with none")
      else CaseValue(i, readJsonRecord(record, r, caseFields = true))
    }

  private def readJsonUnion(n: Node, r: JsonReader): Any =
    if (n.nullable && r.nul()) null
    else {
      val i = r.tag(n.memberNames, n.name)
      val v = try readJson(n.members(i), r) catch { case e: EncodeException => throw e.at(n.name) }
      r.tagEnd()
      MemberValue(i, v)
    }

  /** Reads an object as the record's fields. caseFields: the object is an enum's case, whose member "case" is
    * not a field.
    */
  private def readJsonRecord(n: Node, r: JsonReader, caseFields: Boolean): Record = {
    try r.objectOpen() catch { case e: EncodeException => throw e.at(n.name) }
    if (r.room != null) r.room.take(n.fields.length, r.openContainers)
    val values = new Array[Any](n.fields.length)
    val seen = new Array[Boolean](n.fields.length)
    var first = true
    var more = true
    while (more) {
      val key = try r.key(first) catch { case e: EncodeException => throw e.at(n.name) }
      first = false
      if (key == null) more = false
      else n.byLower.get(key) match {
        case None =>
          if (caseFields && key == "case") { try r.skip() catch { case e: EncodeException => throw e.at(n.name) } }
          else r.unknown(n.name, n.fieldList)
        case Some(i) =>
          val f = n.fields(i)
          if (seen(i)) throw new EncodeException(s"${n.name}.${f.name}: the object holds the field twice")
          seen(i) = true
          values(i) = try readJson(f.tpe, r) catch { case e: EncodeException => throw e.at(n.name + "." + f.name) }
      }
    }
    fill(n, r, values, seen)
    Record(values.toVector)
  }

  /** Gives each field the object did not have its default, or null. */
  private def fill(n: Node, r: JsonReader, values: Array[Any], seen: Array[Boolean]): Unit = {
    var i = 0
    while (i < n.fields.length) {
      if (!seen(i)) {
        val f = n.fields(i)
        if (f.hasDefault) {
          // the object has been closed, and was one level more
          if (r.room != null) r.room.take(f.defaultSize, r.openContainers + 1 + f.defaultDepth)
          values(i) = f.default
        }
        else if (!(f.tpe.kind == Node.Nullable || (f.tpe.kind == Node.Union && f.tpe.nullable)))
          throw new EncodeException(s"${n.name}.${f.name}: the field is missing and has no default")
      }
      i += 1
    }
  }

  def writeJson(n: Node, w: JsonWriter, v: Any): Unit = n.kind match {
    case Node.Prim =>
      (n.prim, v) match {
        case (Type.Str, x: String) => w.str(x)
        case (Type.Int, x: Long) => w.int(x)
        case (Type.Num, x: BigDecimal) => w.num(x)
        case (Type.Bool, x: Boolean) => w.bool(x)
        case (Type.Bytes, x: Array[Byte]) => w.bytes(x)
        case (Type.Timestamp, x: Instant) => w.timestamp(x)
        case (Type.Duration, x: Duration) => w.duration(x)
        case (Type.Date, x: LocalDate) => w.date(x)
        case (Type.Time, x: LocalTime) => w.time(x)
        case (Type.Money, x: Money) => w.money(x)
        case (Type.Json, x: Json) => w.json(x)
        case _ => throw notA(n, v)
      }
    case Node.Nullable => if (v == null) w.nul() else writeJson(n.elem, w, v)
    case Node.List =>
      v match {
        case list: Vector[?] =>
          w.raw('[')
          var i = 0
          while (i < list.length) {
            if (i > 0) w.raw(',')
            try writeJson(n.elem, w, list(i)) catch { case e: EncodeException => throw e.at(s"[$i]") }
            i += 1
          }
          w.raw(']')
        case _ => throw notA(n, v)
      }
    case Node.Map =>
      v match {
        case entries: Vector[?] =>
          w.raw('[')
          var first = true
          for (x <- entries) x match {
            case Entry(key, value) =>
              if (!first) w.raw(',')
              first = false
              w.raw('[')
              writeJson(n.key, w, key)
              w.raw(',')
              try writeJson(n.elem, w, value) catch { case e: EncodeException => throw e.at(s"[$key]") }
              w.raw(']')
            case _ => throw notA(n, v)
          }
          w.raw(']')
        case _ => throw notA(n, v)
      }
    case Node.Record =>
      v match {
        case rec: Record => writeJsonRecord(n, w, rec)
        case _ => throw notA(n, v)
      }
    case Node.Enum =>
      v match {
        case c: CaseValue =>
          val record = caseOf(n, c)
          if (record == null) w.str(n.caseNames(c.index))
          else {
            w.caseFields(n.caseNames(c.index))
            val at = w.buf.length
            writeJsonRecord(record, w, c.fields)
            w.caseEnd(at)
          }
        case _ => throw notA(n, v)
      }
    case _ =>
      v match {
        case null if n.nullable => w.nul()
        case m: MemberValue =>
          if (m.index < 0 || m.index >= n.members.length) throw Encode.noCase(n.name, m.index, "a member")
          w.tag(n.memberNames(m.index))
          try writeJson(n.members(m.index), w, m.value) catch { case e: EncodeException => throw e.at(n.name) }
          w.raw('}')
        case _ => throw notA(n, v)
      }
  }

  /** The record of the case a CaseValue holds, null for a case with no fields, when the enum has the case and
    * the fields are held as the case has them.
    */
  private def caseOf(n: Node, c: CaseValue): Node = {
    if (c.index < 0 || c.index >= n.caseNames.length) throw Encode.noCase(n.name, c.index, "a case")
    val record = n.caseRecords(c.index)
    if ((record == null) != (c.fields == null))
      throw new EncodeException(s"${n.name}.${n.caseNames(c.index)}: the value and the case do not agree on whether the case has fields")
    record
  }

  private def sameCount(n: Node, rec: Record): Unit =
    if (rec.fields.length != n.fields.length)
      throw new EncodeException(s"${n.name}: the value has ${rec.fields.length} fields and ${n.name} has ${n.fields.length}")

  private def writeJsonRecord(n: Node, w: JsonWriter, rec: Record): Unit = {
    sameCount(n, rec)
    w.raw('{')
    var i = 0
    while (i < n.fields.length) {
      val f = n.fields(i)
      w.field(i == 0, f.member)
      try writeJson(f.tpe, w, rec.fields(i)) catch { case e: EncodeException => throw e.at(n.name + "." + f.name) }
      i += 1
    }
    w.raw('}')
  }

  // --- msgpack ---

  def read(n: Node, r: Reader): Any = n.kind match {
    case Node.Prim =>
      n.prim match {
        case Type.Str => r.str()
        case Type.Int => r.int()
        case Type.Num => r.num()
        case Type.Bool => r.bool()
        case Type.Bytes => r.bytes()
        case Type.Timestamp => r.timestamp()
        case Type.Duration => r.duration()
        case Type.Date => r.date()
        case Type.Time => r.time()
        case Type.Money => r.money()
        case _ => r.json()
      }
    case Node.Nullable => if (r.nil()) null else read(n.elem, r)
    case Node.List =>
      val count = r.arrayLen()
      val list = Vector.newBuilder[Any]
      var i = 0
      while (i < count) {
        list += (try read(n.elem, r) catch { case e: EncodeException => throw e.at(s"[$i]") })
        i += 1
      }
      list.result()
    case Node.Map =>
      val count = r.mapLen()
      val entries = Vector.newBuilder[Entry]
      var i = 0
      while (i < count) {
        val key = read(n.key, r)
        val value = try read(n.elem, r) catch { case e: EncodeException => throw e.at(s"[$key]") }
        entries += Entry(key, value)
        i += 1
      }
      entries.result()
    case Node.Record => readRecord(n, r)
    case Node.Enum =>
      if (!r.isArray) {
        val i = try r.int() catch { case e: EncodeException => throw e.at(n.name) }
        if (i < 0 || i >= n.caseNames.length || n.caseRecords(i.toInt) != null) throw Encode.noCase(n.name, i, "a case without fields")
        CaseValue(i.toInt)
      } else {
        val i = try r.tagged() catch { case e: EncodeException => throw e.at(n.name) }
        if (i < 0 || i >= n.caseNames.length || n.caseRecords(i.toInt) == null) throw Encode.noCase(n.name, i, "a case with fields")
        CaseValue(i.toInt, readRecord(n.caseRecords(i.toInt), r))
      }
    case _ =>
      if (n.nullable && r.nil()) null
      else {
        val i = try r.tagged() catch { case e: EncodeException => throw e.at(n.name) }
        if (i < 0 || i >= n.members.length) throw Encode.noCase(n.name, i, "a member")
        val v = try read(n.members(i.toInt), r) catch { case e: EncodeException => throw e.at(n.name) }
        MemberValue(i.toInt, v)
      }
  }

  private def readRecord(n: Node, r: Reader): Record = {
    r.record(n.fields.length, n.name)
    val values = new Array[Any](n.fields.length)
    var at = 0
    while (at < n.wire.length) {
      val i = n.wire(at)
      val f = n.fields(i)
      if (f.hasDefault && r.nil()) values(i) = f.default
      else values(i) = try read(f.tpe, r) catch { case e: EncodeException => throw e.at(n.name + "." + f.name) }
      at += 1
    }
    Record(values.toVector)
  }

  def write(n: Node, w: Writer, v: Any): Unit = n.kind match {
    case Node.Prim =>
      (n.prim, v) match {
        case (Type.Str, x: String) => w.str(x)
        case (Type.Int, x: Long) => w.int(x)
        case (Type.Num, x: BigDecimal) => w.num(x)
        case (Type.Bool, x: Boolean) => w.bool(x)
        case (Type.Bytes, x: Array[Byte]) => w.bytes(x)
        case (Type.Timestamp, x: Instant) => w.timestamp(x)
        case (Type.Duration, x: Duration) => w.duration(x)
        case (Type.Date, x: LocalDate) => w.date(x)
        case (Type.Time, x: LocalTime) => w.time(x)
        case (Type.Money, x: Money) => w.money(x)
        case (Type.Json, x: Json) => w.json(x)
        case _ => throw notA(n, v)
      }
    case Node.Nullable => if (v == null) w.nil() else write(n.elem, w, v)
    case Node.List =>
      v match {
        case list: Vector[?] =>
          w.arrayLen(list.length)
          var i = 0
          while (i < list.length) {
            try write(n.elem, w, list(i)) catch { case e: EncodeException => throw e.at(s"[$i]") }
            i += 1
          }
        case _ => throw notA(n, v)
      }
    case Node.Map =>
      v match {
        case entries: Vector[?] =>
          w.mapLen(entries.length)
          for (x <- entries) x match {
            case Entry(key, value) =>
              write(n.key, w, key)
              try write(n.elem, w, value) catch { case e: EncodeException => throw e.at(s"[$key]") }
            case _ => throw notA(n, v)
          }
        case _ => throw notA(n, v)
      }
    case Node.Record =>
      v match {
        case rec: Record => writeRecord(n, w, rec)
        case _ => throw notA(n, v)
      }
    case Node.Enum =>
      v match {
        case c: CaseValue =>
          val record = caseOf(n, c)
          if (record == null) w.int(c.index)
          else {
            w.arrayLen(2)
            w.int(c.index)
            writeRecord(record, w, c.fields)
          }
        case _ => throw notA(n, v)
      }
    case _ =>
      v match {
        case null if n.nullable => w.nil()
        case m: MemberValue =>
          if (m.index < 0 || m.index >= n.members.length) throw Encode.noCase(n.name, m.index, "a member")
          w.arrayLen(2)
          w.int(m.index)
          try write(n.members(m.index), w, m.value) catch { case e: EncodeException => throw e.at(n.name) }
        case _ => throw notA(n, v)
      }
  }

  private def writeRecord(n: Node, w: Writer, rec: Record): Unit = {
    sameCount(n, rec)
    w.arrayLen(n.fields.length)
    var at = 0
    while (at < n.wire.length) {
      val i = n.wire(at)
      val f = n.fields(i)
      try write(f.tpe, w, rec.fields(i)) catch { case e: EncodeException => throw e.at(n.name + "." + f.name) }
      at += 1
    }
  }
}
