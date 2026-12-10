package a8.encode

import java.nio.charset.StandardCharsets

// A Codec carries its message's descriptor, which compiles only for the codec's own schema hash: what a caller
// sends when a server that holds another schema of the message answers descriptorsWanted (spec section 10).
class CodecTest extends munit.FunSuite {

  private val descriptorText = new String(DescriptorMessage.json(DescriptorMessage.ofDescriptor), StandardCharsets.UTF_8)
  private val hash = DescriptorMessage.schema.hashHex

  private def codec(schema: String, descriptor: String): Codec[Unit] =
    Codec[Unit]("Descriptor", schema, (_, _) => (), _ => (), (_, _) => (), _ => (), "{}", descriptor)

  test("a codec's descriptor compiles to the codec's schema hash") {
    val c = codec(hash, descriptorText)
    assertEquals(c.compileDescriptor().hashHex, hash)
    assertEquals(new String(c.descriptorBytes, StandardCharsets.UTF_8), descriptorText)
  }

  test("a descriptor with another schema hash is refused") {
    val other = "00" * 32
    val e = intercept[EncodeException](codec(other, descriptorText).compileDescriptor())
    assertEquals(e.getMessage, s"the descriptor has the schema hash $hash, not $other")
  }

  test("a codec with no descriptor is refused, and a codec made without one has none") {
    val e = intercept[EncodeException](codec(hash, "").compileDescriptor())
    assertEquals(e.getMessage, "Descriptor: the codec has no descriptor")
    val old = Codec[Unit]("Old", hash, (_, _) => (), _ => (), (_, _) => (), _ => (), "{}")
    assertEquals(old.descriptor, "")
  }

  test("a descriptor that does not read is refused, and says so") {
    val e = intercept[EncodeException](codec(hash, "{\"types\":[]}").compileDescriptor())
    assert(e.getMessage.startsWith("the descriptor: "), e.getMessage)
  }
}
