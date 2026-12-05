package a8.encode.bench

import a8.encode.*
import java.nio.charset.StandardCharsets.UTF_8

/** The codec written by hand and the Schema write the same bytes in both forms, the bytes are the Go
  * benchmark's sizes, and every reader reads the sample back.
  */
class SameMessageTest extends munit.FunSuite {
  test("the codec and the Schema write one message") {
    val order = Order.sample
    val schema = Schema.compile(Order.descriptor)
    val w = new Writer
    OrderCodec.write(w, order)
    val packed = w.toByteArray
    val jw = new JsonWriter
    OrderCodec.writeJson(jw, order)
    val text = jw.toByteArray
    val value = schema.decodeJson(text)
    assertEquals(schema.encode(value).toSeq, packed.toSeq)
    assertEquals(new String(schema.encodeJson(value), UTF_8), new String(text, UTF_8))
    assertEquals(OrderCodec.read(new Reader(packed)), order)
    assertEquals(OrderCodec.readJson(new JsonReader(text)), order)
    assertEquals((packed.length, text.length), (216, 591))
  }

  test("the codec says where a message is refused") {
    val w = new JsonWriter
    OrderCodec.writeJson(w, Order.sample)
    val text = new String(w.toByteArray, UTF_8)
    def refused(changed: String): String = intercept[EncodeException](OrderCodec.readJson(new JsonReader(changed.getBytes(UTF_8)))).getMessage
    assert(refused(text.replace("\"priority\":3", "\"priority\":\"3\"")).startsWith("Order.priority: "))
    assert(refused(text.replace("\"rush\":true,", "")).startsWith("Order.rush: the field is missing"))
    assert(refused(text.replace("\"rush\":true", "\"rush\":true,\"extra\":1")).startsWith("Order: the text has the member \"extra\""))
  }
}
