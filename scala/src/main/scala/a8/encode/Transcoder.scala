package a8.encode

import scala.collection.mutable

/** A Transcoder rewrites a message written in the msgpack form of one schema, the writer's, into the msgpack form
  * of another, the reader's (spec/README.md, section 10). The reader's generated code, or the reader's Schema,
  * then reads the rewritten message as one written under the reader's own schema. As the Go library's Transcoder.
  *
  * Transcoder(writer, reader) compares the two schemas once and refuses a pair it cannot rewrite, naming the type
  * and the field. transcode then follows that plan for each message:
  *
  *   - a field is matched by name, or by an alias on either side, so fields can be added, dropped, moved and
  *     renamed under an alias;
  *   - a field the reader has and the writer does not is given the reader's default, or null when the field is
  *     nullable;
  *   - a field the writer has and the reader does not is passed over;
  *   - an enum's case and a union's member are matched by name, so cases and members can be added;
  *   - a part whose canonical text is the same in both schemas is copied as bytes.
  *
  * What the plan refuses: a field the reader needs with no default and not nullable, a field whose type changed,
  * and a field that was nullable for the writer and is not for the reader. What transcode refuses, at the message:
  * a case or a member the writer has and the reader does not, when the message holds one.
  *
  * size: what the transcoder holds, in proportion: the sizes of the two schemas and of the plan.
  */
final class Transcoder private (root: Transcoder.Plan, private[encode] val size: Long) {

  /** One message of the writer's schema in the reader's. A message of two schemas with one hash is answered as it
    * is.
    */
  def transcode(msg: Array[Byte]): Array[Byte] = transcode(msg, MarshalContext.shared.maxDepth)

  private[encode] def transcode(msg: Array[Byte], limit: Int): Array[Byte] =
    if (root == null) msg
    else {
      val r = new Reader(msg, limit)
      val w = new Writer(new Buf(msg.length))
      w.room = new DefaultsRoom(Transcoder.defaultsBytes + Transcoder.defaultsPerByte * msg.length,
        limit => s"the writer's defaults are longer than the limit of $limit bytes in this message")
      root.run(r, w)
      r.done()
      w.toByteArray
    }
}

object Transcoder {

  /** The plan that rewrites messages of the writer's schema into the reader's; an EncodeException for a pair it
    * cannot rewrite. What the two schemas may take to compare goes by the maxSchemaText of MarshalContext.shared.
    */
  def apply(writer: Schema, reader: Schema): Transcoder = apply(writer, reader, MarshalContext.shared.maxSchemaText)

  private[encode] def apply(writer: Schema, reader: Schema, maxText: Int): Transcoder =
    if (writer.hashHex == reader.hashHex) new Transcoder(null, writer.size + reader.size)
    else {
      val planner = new Planner(planSteps * maxText)
      val root = planner.plan(writer.root, reader.root)
      new Transcoder(root, writer.size + reader.size + planner.parts * partSteps)
    }

  /** How many steps two schemas may take to compare, for each byte their text may be long. A step is a type met or a byte
    * of a name compared, and a part of the plan is partSteps of them. Each pair of types is compared apart from the
    * others, and two schemas that hold themselves can have as many pairs as the one's types times the other's.
    */
  private val planSteps = 64
  private val partSteps = 32L

  /** The writer's defaults that transcode puts in the place of nils may come to defaultsBytes bytes in a message, and
    * defaultsPerByte more for each byte of the message: a nil is one byte, and a default as long as the schema's text
    * may be.
    */
  private val defaultsBytes = 1L << 20
  private val defaultsPerByte = 16L

  private inline val PCopy = 0 // the two types are one on the wire: the value is copied as bytes
  private inline val PNullable = 1
  private inline val PList = 2
  private inline val PMap = 3
  private inline val PRecord = 4
  private inline val PEnum = 5
  private inline val PUnion = 6

  private def describe(n: Node): String = if (n.kind == Node.Prim) Type.word(n.prim) else n.name

  private def nullable(n: Node): Boolean = n.kind == Node.Nullable || (n.kind == Node.Union && n.nullable)

  // Inlined, and runRecord's loop a while: a plan calls itself for each level of a message, and a closure at each
  // level would take several times the thread's stack.
  private inline def at[A](inline where: String)(inline body: A): A =
    try body catch { case e: EncodeException => throw e.at(where) }

  /** One field of the reader's record: the writer's field at position `from` in the writer's msgpack form, read by
    * `plan`; or, with from -1, null, which the reader reads as the field's default or as null.
    */
  private final class FieldPlan(val from: Int, val plan: Plan, val writerField: NodeField, val readerField: NodeField)

  /** How one value of the writer's type becomes a value of the reader's type. */
  private final class Plan(val writer: Node, val reader: Node) {
    var kind: Int = PCopy
    var elem: Plan = null // PNullable's type, PList's element, PMap's value
    var fields: Array[FieldPlan] = Array.empty // PRecord, in the order of the reader's msgpack form
    var writerFields: Int = 0
    var to: Array[Int] = Array.empty // PEnum and PUnion: for each of the writer's cases or members, the reader's, or -1
    var cases: Array[Plan] = Array.empty // PEnum: null for a case whose fields the reader's case does not take
    var members: Array[Plan] = Array.empty // PUnion

    /** Reads one value of the writer's type from r and writes the reader's form of the value to w. */
    def run(r: Reader, w: Writer): Unit = kind match {
      case PCopy =>
        val start = r.i
        at(describe(writer))(r.skip())
        w.buf.put(r.b, start, r.i - start)
      case PNullable =>
        if (r.nil()) w.nil() else elem.run(r, w)
      case PList =>
        val count = at(describe(writer))(r.arrayLen())
        w.arrayLen(count)
        var k = 0
        while (k < count) { at(s"[$k]")(elem.run(r, w)); k += 1 }
      case PMap =>
        val count = at(describe(writer))(r.mapLen())
        w.mapLen(count)
        var k = 0
        while (k < count) {
          val start = r.i
          r.skip()
          w.buf.put(r.b, start, r.i - start)
          at(s"[$k]")(elem.run(r, w))
          k += 1
        }
      case PRecord => runRecord(r, w)
      case PEnum => runEnum(r, w)
      case PUnion => runUnion(r, w)
    }

    private def runRecord(r: Reader, w: Writer): Unit = {
      r.record(writerFields, writer.name)
      val depth = r.depth
      // Where each of the writer's fields starts: the reader's order is not the writer's.
      val starts = new Array[Int](writerFields)
      var k = 0
      while (k < writerFields) {
        starts(k) = r.i
        at(writer.name + "." + writer.fields(writer.wire(k)).name)(r.skip())
        k += 1
      }
      val end = r.i
      w.arrayLen(fields.length)
      k = 0
      while (k < fields.length) {
        val f = fields(k)
        if (f.from < 0) w.nil()
        else {
          // A reader of its own at the field's place, as deep as the field is: r has read past the whole record.
          var field = r.inner(r.b, starts(f.from), depth)
          if (f.writerField.hasDefault && field.nil()) {
            // A nil for a field with a default is the writer's default (spec/README.md, section 3), which may not
            // be the reader's: the writer's default, in the writer's form, is rewritten in its place.
            val d = new Writer
            at(reader.name + "." + f.readerField.name) {
              Values.write(f.writerField.tpe, d, f.writerField.default)
              w.room.take(d.buf.length)
            }
            field = r.inner(d.toByteArray, 0, depth)
          }
          at(reader.name + "." + f.readerField.name)(f.plan.run(field, w))
        }
        k += 1
      }
      r.i = end
    }

    private def runEnum(r: Reader, w: Writer): Unit = {
      val tagged = r.isArray
      val i = at(writer.name)(if (tagged) r.tagged() else r.int())
      if (i < 0 || i >= writer.caseNames.length || (writer.caseRecords(i.toInt) != null) != tagged)
        throw Encode.noCase(writer.name, i, if (tagged) "a case with fields" else "a case without fields")
      val j = to(i.toInt)
      if (j < 0) throw new EncodeException(s"${writer.name}: the writer's case ${writer.caseNames(i.toInt)} is not a case of the reader's ${reader.name}")
      if (reader.caseRecords(j) == null) {
        if (tagged) at(writer.name + "." + writer.caseNames(i.toInt))(r.skip())
        w.int(j)
      } else {
        w.arrayLen(2)
        w.int(j)
        // A writer's case with no fields: an empty record stands for them, which is not the message's and is no level
        // of it.
        cases(i.toInt).run(if (tagged) r else new Reader(Array(0x90.toByte)), w)
      }
    }

    private def runUnion(r: Reader, w: Writer): Unit = {
      if (writer.nullable && r.nil()) { w.nil(); return }
      val i = at(writer.name)(r.tagged())
      if (i < 0 || i >= writer.members.length) throw Encode.noCase(writer.name, i, "a member")
      val j = to(i.toInt)
      if (j < 0) throw new EncodeException(s"${writer.name}: the writer's member ${writer.memberNames(i.toInt)} is not a member of the reader's ${reader.name}")
      w.arrayLen(2)
      w.int(j)
      at(writer.name)(members(i.toInt).run(r, w))
    }
  }

  /** limit: the steps the plan may take. */
  private final class Planner(limit: Int) {
    private val plans = mutable.HashMap.empty[(Node, Node), Plan]
    private var room = limit.toLong // the steps left
    /** The plans, and the fields, the cases and the members in them. */
    var parts = 0L
    private var open = 0 // the plans being made, each inside the one before
    // the records and enums open in the two types being compared, outermost first, and how many types are open there,
    // those with no name too
    private val openWriter = mutable.ArrayBuffer.empty[Node]
    private val openReader = mutable.ArrayBuffer.empty[Node]
    private var comparing = 0

    /** Whether two types have one canonical text, each standing alone: then they are one on the wire. Neither text is
      * made, and the first difference ends the comparing, as no room for a step does.
      */
    private def same(w: Node, r: Node): Boolean = {
      room -= 1
      if (room < 0 || w.kind != r.kind) false
      else {
        if (comparing == Schema.maxOpenTypes) throw Schema.tooManyOpen()
        comparing += 1
        val is = sameKind(w, r)
        comparing -= 1
        is
      }
    }

    private def sameKind(w: Node, r: Node): Boolean = w.kind match {
      case Node.Prim => w.prim == r.prim
      case Node.List | Node.Nullable => same(w.elem, r.elem)
      case Node.Map => same(w.key, r.key) && same(w.elem, r.elem)
      case Node.Union =>
        var is = w.nullable == r.nullable && w.members.length == r.members.length
        var i = 0
        while (is && i < w.members.length) {
          is = sameName(lower(w.memberNames(i)), lower(r.memberNames(i))) && same(w.members(i), r.members(i))
          i += 1
        }
        is
      case _ =>
        val out = Schema.outward(openWriter, w)
        val other = Schema.outward(openReader, r)
        if (out >= 0 || other >= 0) out == other
        else {
          openWriter += w
          openReader += r
          val is = if (w.kind == Node.Record) sameFields(w, r) else sameCases(w, r)
          openWriter.dropRightInPlace(1)
          openReader.dropRightInPlace(1)
          is
        }
    }

    private def lower(s: String): String = s.toLowerCase(java.util.Locale.ROOT)

    private def sameName(w: String, r: String): Boolean = { room -= Schema.utf8Length(w); w == r }

    private def sameFields(w: Node, r: Node): Boolean = {
      var is = w.wire.length == r.wire.length
      var i = 0
      while (is && i < w.wire.length) {
        val wf = w.fields(w.wire(i))
        val rf = r.fields(r.wire(i))
        is = wf.hasDefault == rf.hasDefault && sameName(wf.lower, rf.lower) && same(wf.tpe, rf.tpe)
        i += 1
      }
      is
    }

    private def sameCases(w: Node, r: Node): Boolean = {
      var is = w.caseNames.length == r.caseNames.length
      var i = 0
      while (is && i < w.caseNames.length) {
        val wk = w.caseRecords(i)
        val rk = r.caseRecords(i)
        is = (wk == null) == (rk == null) && sameName(lower(w.caseNames(i)), lower(r.caseNames(i))) && (wk == null || sameFields(wk, rk))
        i += 1
      }
      is
    }

    /** Counts a plan of so many parts, and refuses one there is no room for. */
    private def takes(n: Int): Unit = {
      parts += n
      room -= n * partSteps
      if (room < 0) throw new EncodeException(s"the two schemas take more than the limit of $limit steps to compare")
    }

    def plan(w: Node, r: Node): Plan = {
      val key = (w, r)
      plans.get(key) match {
        case Some(p) => p
        case None =>
          val is = same(w, r)
          takes(1 + w.byLower.size + r.byLower.size + w.caseNames.length + r.caseNames.length + w.members.length + r.members.length)
          // A plan is in the map before its parts are made, so a type that holds itself finds its own plan. A pair that
          // is refused ends the Planner, so a plan half made is never used.
          val p = new Plan(w, r)
          plans(key) = p
          if (!is) {
            if (open == Schema.maxOpenTypes) throw Schema.tooManyOpen()
            open += 1
            fill(p, w, r)
            open -= 1
          }
          p
      }
    }

    private def fill(p: Plan, w: Node, r: Node): Unit = {
      def changed() = new EncodeException(s"the writer's type is ${describe(w)} and the reader's is ${describe(r)}")
      if (r.kind == Node.Nullable) {
        p.kind = PNullable
        // A type that is nullable for the reader and not for the writer: the writer's value as it is.
        p.elem = plan(if (w.kind == Node.Nullable) w.elem else w, r.elem)
      } else if (w.kind == Node.Nullable) {
        if (nullable(r)) throw changed()
        throw new EncodeException(s"the writer's type is ${describe(w)}, which may be null, and the reader's is ${describe(r)}, which may not")
      } else if (w.kind != r.kind) throw changed()
      else
        w.kind match {
          case Node.List =>
            p.kind = PList
            p.elem = plan(w.elem, r.elem)
          case Node.Map =>
            if (w.key.prim != r.key.prim) throw changed()
            p.kind = PMap
            p.elem = plan(w.elem, r.elem)
          case Node.Record =>
            p.kind = PRecord
            fillRecord(p, w, r)
          case Node.Enum =>
            p.kind = PEnum
            fillEnum(p, w, r)
          case Node.Union =>
            p.kind = PUnion
            fillUnion(p, w, r)
          case _ => throw changed() // two prims of different texts are different prims
        }
    }

    private def fillRecord(p: Plan, w: Node, r: Node): Unit = {
      // The writer's fields by each of their names, the name and the aliases, at their positions in the writer's
      // msgpack form. A record's names are distinct, so each name is one field's.
      val position = w.wire.indices.flatMap { at =>
        val f = w.fields(w.wire(at))
        (f.lower +: f.aliases).map(_ -> at)
      }.toMap
      // For each of the writer's positions, the reader's field that matched the field there.
      val claimed = mutable.Map.empty[Int, NodeField]
      p.writerFields = w.fields.length
      p.fields = new Array[FieldPlan](r.wire.length)
      // Loops here, in fillEnum and in fillUnion: plan calls itself for each type open.
      var k = 0
      while (k < r.wire.length) {
        val rf = r.fields(r.wire(k))
        // The writer's fields that share a name with rf (spec/README.md, section 12).
        val matches = (rf.lower +: rf.aliases).flatMap(position.get).distinct.sorted
        if (matches.length > 1)
          throw new EncodeException(s"${r.name}: the reader's ${rf.name} matches two of the writer's fields, ${w.fields(w.wire(matches(0))).name} and ${w.fields(w.wire(matches(1))).name}")
        p.fields(k) = matches.headOption match {
          case None =>
            if (rf.hasDefault || nullable(rf.tpe)) new FieldPlan(-1, null, null, rf)
            else throw new EncodeException(s"${r.name}: the reader needs ${rf.name}, the writer's schema has no ${rf.name}, and ${rf.name} has no default")
          case Some(from) =>
            val wf = w.fields(w.wire(from))
            claimed.get(from).foreach(other =>
              throw new EncodeException(s"${r.name}: the writer's ${wf.name} matches two of the reader's fields, ${other.name} and ${rf.name}"))
            claimed(from) = rf
            new FieldPlan(from, at(r.name + "." + rf.name)(plan(wf.tpe, rf.tpe)), wf, rf)
        }
        k += 1
      }
    }

    private def fillEnum(p: Plan, w: Node, r: Node): Unit = {
      val byName = r.caseNames.indices.map(i => r.caseNames(i).toLowerCase(java.util.Locale.ROOT) -> i).toMap
      p.to = new Array[Int](w.caseNames.length)
      p.cases = new Array[Plan](w.caseNames.length)
      // A case's fields are not a type of their own: the plan of them is not counted as open beside the enum's.
      open -= 1
      var i = 0
      while (i < w.caseNames.length) {
        byName.get(w.caseNames(i).toLowerCase(java.util.Locale.ROOT)) match {
          case None => p.to(i) = -1
          case Some(j) =>
            p.to(i) = j
            val rk = r.caseRecords(j)
            val wk = w.caseRecords(i)
            if (rk != null) {
              // A writer's case with no fields: each of the reader's fields is given its default or null.
              p.cases(i) = plan(if (wk != null) wk else new Node(Node.Record, w.name + "." + w.caseNames(i)), rk)
            }
        }
        i += 1
      }
      open += 1
    }

    private def fillUnion(p: Plan, w: Node, r: Node): Unit = {
      if (w.nullable && !r.nullable)
        throw new EncodeException(s"the writer's type is ${describe(w)}, which may be null, and the reader's is ${describe(r)}, which may not")
      val byName = r.memberNames.indices.map(i => r.memberNames(i).toLowerCase(java.util.Locale.ROOT) -> i).toMap
      p.to = new Array[Int](w.members.length)
      p.members = new Array[Plan](w.members.length)
      var i = 0
      while (i < w.memberNames.length) {
        byName.get(w.memberNames(i).toLowerCase(java.util.Locale.ROOT)) match {
          case None => p.to(i) = -1
          case Some(j) =>
            p.members(i) = at(r.name + "." + r.memberNames(j))(plan(w.members(i), r.members(j)))
            p.to(i) = j
        }
        i += 1
      }
    }
  }
}
