package a8.encode.bench

import a8.encode.*
import java.time.Instant

/** Order is the message measured: the message of the Go benchmark (../../bench/order.go). OrderCodec is the
  * codec a generator writes for Order, written by hand.
  */
final case class Order(
    id: String,
    customer: String,
    placed: Instant,
    priority: Long,
    rush: Boolean,
    status: Status,
    note: Option[String],
    lines: Vector[Line],
    tags: Map[String, Long])

final case class Line(sku: String, qty: Long, priceCents: Long)

/** An enum: a case's ordinal is the case's index in the msgpack form. */
enum Status { case New, Paid, Shipped }

object Order {

  def sample: Order = Order(
    id = "ord_8f3a2c91d4", customer = "Ada Lovelace", placed = Instant.ofEpochMilli(1793111400123L), priority = 3, rush = true,
    status = Status.Paid, note = Some("leave at the side door"),
    lines = Vector.tabulate(8)(i => Line("SKU-" + ('A' + i).toChar + "-1000", i + 1, 1999 + 250 * i)),
    tags = Map("gift" -> 1L, "region" -> 44L, "repeat" -> 7L))

  /** Order's descriptor, for the Schema's path. */
  val descriptor: Descriptor = Descriptor(
    root = Type.Named("Order"),
    types = Vector(
      Declared("Order", Shape.Record(Vector(
        Field("id", Type.Str), Field("customer", Type.Str), Field("placed", Type.Timestamp), Field("priority", Type.Int),
        Field("rush", Type.Bool), Field("status", Type.Named("Status")), Field("note", Type.Union(Vector(Type.Str, Type.Null))),
        Field("lines", Type.List(Type.Named("Line"))), Field("tags", Type.Map(Type.Str, Type.Int))))),
      Declared("Line", Shape.Record(Vector(Field("sku", Type.Str), Field("qty", Type.Int), Field("priceCents", Type.Int)))),
      Declared("Status", Shape.Enum(Vector(Case("New"), Case("Paid"), Case("Shipped"))))))
}

/** The codec of Order, as a generator writes one: every value goes straight between the bytes and the message.
  * msgpack fields are in the order of the names: customer, id, lines, note, placed, priority, rush, status, tags.
  * A reader holds where the reader is in `at`, and an error is given the place once, where the read ends.
  */
object OrderCodec {

  private val statusNames = Vector("New", "Paid", "Shipped")
  private val statuses = Status.values

  def write(w: Writer, m: Order): Unit = {
    w.arrayLen(9)
    w.str(m.customer)
    w.str(m.id)
    w.arrayLen(m.lines.length)
    var i = 0
    while (i < m.lines.length) {
      val l = m.lines(i)
      w.arrayLen(3)
      w.int(l.priceCents)
      w.int(l.qty)
      w.str(l.sku)
      i += 1
    }
    m.note match {
      case Some(note) => w.str(note)
      case None => w.nil()
    }
    w.timestamp(m.placed)
    w.int(m.priority)
    w.bool(m.rush)
    w.int(m.status.ordinal)
    w.mapLen(m.tags.size)
    m.tags.foreachEntry { (k, v) => w.str(k); w.int(v) }
  }

  def read(r: Reader): Order = {
    var at = "Order"
    try {
      r.record(9, "Order")
      at = "Order.customer"
      val customer = r.str()
      at = "Order.id"
      val id = r.str()
      at = "Order.lines"
      val count = r.arrayLen()
      val lines = Vector.newBuilder[Line]
      lines.sizeHint(count)
      var i = 0
      while (i < count) {
        at = "Order.lines"
        r.record(3, "Line")
        at = "Line.priceCents"
        val priceCents = r.int()
        at = "Line.qty"
        val qty = r.int()
        at = "Line.sku"
        lines += Line(r.str(), qty, priceCents)
        i += 1
      }
      at = "Order.note"
      val note = if (r.nil()) None else Some(r.str())
      at = "Order.placed"
      val placed = r.timestamp()
      at = "Order.priority"
      val priority = r.int()
      at = "Order.rush"
      val rush = r.bool()
      at = "Order.status"
      val status = r.int()
      if (status < 0 || status >= statuses.length) throw Encode.noCase("Status", status, "a case")
      at = "Order.tags"
      val entries = r.mapLen()
      val tags = Map.newBuilder[String, Long]
      i = 0
      while (i < entries) {
        val k = r.str()
        tags += ((k, r.int()))
        i += 1
      }
      Order(id, customer, placed, priority, rush, statuses(status.toInt), note, lines.result(), tags.result())
    } catch { case e: EncodeException => throw e.at(at) }
  }

  private val idName = JsonReader.name("id")
  private val customerName = JsonReader.name("customer")
  private val placedName = JsonReader.name("placed")
  private val priorityName = JsonReader.name("priority")
  private val rushName = JsonReader.name("rush")
  private val statusName = JsonReader.name("status")
  private val noteName = JsonReader.name("note")
  private val linesName = JsonReader.name("lines")
  private val tagsName = JsonReader.name("tags")
  private val skuName = JsonReader.name("sku")
  private val qtyName = JsonReader.name("qty")
  private val priceCentsName = JsonReader.name("priceCents")

  private val idKey = JsonWriter.member("id")
  private val customerKey = JsonWriter.member("customer")
  private val placedKey = JsonWriter.member("placed")
  private val priorityKey = JsonWriter.member("priority")
  private val rushKey = JsonWriter.member("rush")
  private val statusKey = JsonWriter.member("status")
  private val noteKey = JsonWriter.member("note")
  private val linesKey = JsonWriter.member("lines")
  private val tagsKey = JsonWriter.member("tags")
  private val skuKey = JsonWriter.member("sku")
  private val qtyKey = JsonWriter.member("qty")
  private val priceCentsKey = JsonWriter.member("priceCents")

  def writeJson(w: JsonWriter, m: Order): Unit = {
    w.raw('{')
    w.field(true, idKey); w.str(m.id)
    w.field(false, customerKey); w.str(m.customer)
    w.field(false, placedKey); w.timestamp(m.placed)
    w.field(false, priorityKey); w.int(m.priority)
    w.field(false, rushKey); w.bool(m.rush)
    w.field(false, statusKey); w.str(statusNames(m.status.ordinal))
    w.field(false, noteKey)
    m.note match {
      case Some(note) => w.str(note)
      case None => w.nul()
    }
    w.field(false, linesKey); w.raw('[')
    var i = 0
    while (i < m.lines.length) {
      val l = m.lines(i)
      if (i > 0) w.raw(',')
      w.raw('{')
      w.field(true, skuKey); w.str(l.sku)
      w.field(false, qtyKey); w.int(l.qty)
      w.field(false, priceCentsKey); w.int(l.priceCents)
      w.raw('}')
      i += 1
    }
    w.raw(']')
    w.field(false, tagsKey); w.raw('[')
    var first = true
    m.tags.foreachEntry { (k, v) =>
      if (!first) w.raw(',')
      first = false
      w.raw('['); w.str(k); w.raw(','); w.int(v); w.raw(']')
    }
    w.raw(']')
    w.raw('}')
  }

  def readJson(r: JsonReader): Order = {
    var at = "Order"
    try {
      r.objectOpen()
      var id, customer: String = null
      var placed: Instant = null
      var priority = 0L
      var rush = false
      var status: Status = null
      var note: Option[String] = None
      var lines: Vector[Line] = null
      var tags: Map[String, Long] = null
      var seen = 0
      var more = r.nextKey(true)
      while (more) {
        if (r.keyIs(idName)) { at = "Order.id"; seen |= 1; id = r.str() }
        else if (r.keyIs(customerName)) { at = "Order.customer"; seen |= 2; customer = r.str() }
        else if (r.keyIs(placedName)) { at = "Order.placed"; seen |= 4; placed = r.timestamp() }
        else if (r.keyIs(priorityName)) { at = "Order.priority"; seen |= 8; priority = r.int() }
        else if (r.keyIs(rushName)) { at = "Order.rush"; seen |= 16; rush = r.bool() }
        else if (r.keyIs(statusName)) { at = "Order.status"; seen |= 32; status = statuses(r.caseOf(statusNames, "Status")) }
        else if (r.keyIs(noteName)) { at = "Order.note"; note = if (r.nul()) None else Some(r.str()) }
        else if (r.keyIs(linesName)) {
          at = "Order.lines"; seen |= 64
          r.arrayOpen()
          val b = Vector.newBuilder[Line]
          var first = true
          while (r.arrayMore(first)) { first = false; b += readJsonLine(r) }
          lines = b.result()
        } else if (r.keyIs(tagsName)) {
          at = "Order.tags"; seen |= 128
          r.mapOpen()
          val b = Map.newBuilder[String, Long]
          var first = true
          while (r.mapMore(first)) {
            first = false
            val k = r.str()
            r.pairValue()
            b += ((k, r.int()))
            r.pairEnd()
          }
          tags = b.result()
        } else { at = null; r.unknown("Order", "id, customer, placed, priority, rush, status, note, lines, tags") }
        at = "Order"
        more = r.nextKey(false)
      }
      if (seen != 255) {
        val names = Array("id", "customer", "placed", "priority", "rush", "status", "lines", "tags")
        at = null
        throw new EncodeException(s"Order.${names(java.lang.Integer.numberOfTrailingZeros(~seen))}: the field is missing and has no default")
      }
      Order(id, customer, placed, priority, rush, status, note, lines, tags)
    } catch { case e: EncodeException => throw (if (at == null) e else e.at(at)) }
  }

  private def readJsonLine(r: JsonReader): Line = {
    r.objectOpen()
    var sku: String = null
    var qty, priceCents = 0L
    var seen = 0
    var more = r.nextKey(true)
    while (more) {
      if (r.keyIs(skuName)) { seen |= 1; sku = r.str() }
      else if (r.keyIs(qtyName)) { seen |= 2; qty = r.int() }
      else if (r.keyIs(priceCentsName)) { seen |= 4; priceCents = r.int() }
      else r.unknown("Line", "sku, qty, priceCents")
      more = r.nextKey(false)
    }
    if (seen != 7) throw new EncodeException("Line: a field is missing and has no default")
    Line(sku, qty, priceCents)
  }
}
