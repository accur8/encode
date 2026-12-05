package a8.encode.bench

import a8.encode.*
import com.fasterxml.jackson.databind.{ObjectMapper, SerializationFeature}
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.scala.DefaultScalaModule
import java.time.Instant
import java.util.concurrent.TimeUnit
import org.openjdk.jmh.annotations.*
import orderpb.OrderOuterClass

/** The message as jackson-module-scala binds one: the baseline for JSON, as encoding/json is in the Go
  * benchmark. The status is the case's number, as there.
  */
final case class PlainOrder(
    id: String, customer: String, placed: Instant, priority: Long, rush: Boolean, status: Int, note: Option[String],
    lines: Vector[PlainLine], tags: Map[String, Long])

final case class PlainLine(sku: String, qty: Long, priceCents: Long)

/** One message, written and read by each codec (../../bench/README.md has what each is, and the results). */
@State(Scope.Thread)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
class OrderBench {
  private val order = Order.sample
  private val schema = Schema.compile(Order.descriptor)
  private val writer = new Writer(new Buf(1024))
  private val jsonWriter = new JsonWriter(new Buf(1024))

  private val packed: Array[Byte] = { val w = new Writer; OrderCodec.write(w, order); w.toByteArray }
  private val text: Array[Byte] = { val w = new JsonWriter; OrderCodec.writeJson(w, order); w.toByteArray }
  private val value: Any = schema.decode(packed)

  private val proto: OrderOuterClass.Order = {
    val b = OrderOuterClass.Order.newBuilder
      .setId(order.id).setCustomer(order.customer).setPlacedMillis(order.placed.toEpochMilli).setPriority(order.priority)
      .setRush(order.rush).setStatus(OrderOuterClass.Status.forNumber(order.status.ordinal))
    order.note.foreach(b.setNote)
    order.lines.foreach(l => b.addLines(OrderOuterClass.Line.newBuilder.setSku(l.sku).setQty(l.qty).setPriceCents(l.priceCents)))
    order.tags.foreachEntry((k, v) => b.putTags(k, v))
    b.build()
  }
  private val protoBytes: Array[Byte] = proto.toByteArray

  private val mapper: ObjectMapper = JsonMapper.builder()
    .addModule(DefaultScalaModule).addModule(new JavaTimeModule).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build()
  private val plain = PlainOrder(order.id, order.customer, order.placed, order.priority, order.rush, order.status.ordinal, order.note,
    order.lines.map(l => PlainLine(l.sku, l.qty, l.priceCents)), order.tags)
  private val plainBytes: Array[Byte] = mapper.writeValueAsBytes(plain)

  @Benchmark def writeEncodeMsgpack(): Int = { writer.buf.reset(); OrderCodec.write(writer, order); writer.buf.length }
  @Benchmark def writeEncodeJson(): Int = { jsonWriter.buf.reset(); OrderCodec.writeJson(jsonWriter, order); jsonWriter.buf.length }
  @Benchmark def writeSchemaMsgpack(): Array[Byte] = schema.encode(value)
  @Benchmark def writeSchemaJson(): Array[Byte] = schema.encodeJson(value)
  @Benchmark def writeProtobuf(): Array[Byte] = proto.toByteArray
  @Benchmark def writeJackson(): Array[Byte] = mapper.writeValueAsBytes(plain)

  @Benchmark def readEncodeMsgpack(): Order = OrderCodec.read(new Reader(packed))
  @Benchmark def readEncodeJson(): Order = OrderCodec.readJson(new JsonReader(text))
  @Benchmark def readSchemaMsgpack(): Any = schema.decode(packed)
  @Benchmark def readSchemaJson(): Any = schema.decodeJson(text)
  @Benchmark def readProtobuf(): OrderOuterClass.Order = OrderOuterClass.Order.parseFrom(protoBytes)
  @Benchmark def readJackson(): PlainOrder = mapper.readValue(plainBytes, classOf[PlainOrder])
}
