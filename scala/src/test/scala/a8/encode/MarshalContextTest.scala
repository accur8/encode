package a8.encode

import java.nio.charset.StandardCharsets
import java.util.concurrent.{CountDownLatch, FutureTask, TimeUnit}
import scala.collection.mutable

// The marshal context (spec section 11): a schema registered on first use, once; a writer's schema resolved, and
// kept; a hash nothing resolves refused naming the hash, or passed undecoded; a descriptor of another hash not
// trusted.
class MarshalContextTest extends munit.FunSuite {

  // Two schemas of one message, Order, from vectors/resolve/fields.json.
  private val writerDescriptor =
    """{"types":[{"name":"Order","is":{"case":"Record","fields":[{"name":"id","type":"Str","default":null},{"name":"note","type":{"case":"Union","members":["Str","Null"]},"default":null},{"name":"qty","type":"Int","default":null},{"name":"legacy","type":"Str","default":null}]}}],"root":{"case":"Named","name":"Order"}}"""
  private val readerDescriptor =
    """{"types":[{"name":"Order","is":{"case":"Record","fields":[{"name":"id","type":"Str","default":null},{"name":"note","type":{"case":"Union","members":["Str","Null"]},"default":null},{"name":"qty","type":"Int","default":null},{"name":"priority","type":"Int","default":{"value":3}},{"name":"tags","type":{"case":"Union","members":[{"case":"List","of":"Str"},"Null"]},"default":null}]}}],"root":{"case":"Named","name":"Order"}}"""

  private def bytes(s: String) = s.getBytes(StandardCharsets.UTF_8)

  /** A Codec of a value by a descriptor, as generated code is a Codec of a case class. */
  private def valueCodec(descriptor: String): Codec[Any] = {
    val s = Schema.compile(DescriptorMessage.readJson(bytes(descriptor)))
    Codec[Any]("Order", s.hashHex, (w, v) => Values.write(s.root, w, v), r => Values.read(s.root, r), (_, _) => (), _ => (), "{}", descriptor)
  }

  private val writer = valueCodec(writerDescriptor)
  private val reader = valueCodec(readerDescriptor)
  private def order: Array[Byte] = writer.encode(writer.compileDescriptor().decodeJson(bytes("""{"id":"A1","note":null,"qty":2,"legacy":"x"}""")))

  /** A Resolver over a map, which counts its calls and can be made to fail or to hold. */
  private final class FakeRegistry(var failure: Option[String] = None, hold: Option[CountDownLatch] = None) extends Resolver {
    val kept = mutable.Map.empty[String, Array[Byte]]
    @volatile var resolves = 0
    @volatile var registers = 0
    def resolve(hashes: Seq[String]) = synchronized {
      resolves += 1
      failure.toLeft(hashes.flatMap(h => kept.get(h).map(h -> _)).toMap)
    }
    def register(descriptors: Seq[Array[Byte]]) = {
      hold.foreach(_.await())
      synchronized {
        registers += 1
        failure.toLeft(descriptors.foreach(d => kept(Schema.compile(DescriptorMessage.readJson(d)).hashHex) = d))
      }
    }
    @volatile var seenFailure: Option[String] = None
    val told = mutable.ArrayBuffer.empty[Seq[String]]
    def seen(hashes: Seq[String]) = synchronized {
      seenFailure.toLeft(told += hashes.sorted)
    }
    def toldNow: Seq[Seq[String]] = synchronized(told.toSeq)
  }

  private def waitFor(ok: => Boolean): Unit = {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (!ok) {
      if (System.nanoTime() > deadline) fail("timed out")
      Thread.sleep(1)
    }
  }

  test("a writer registers its schema once; a reader of another schema resolves the writer's, once") {
    val registry = new FakeRegistry
    val writing = new MarshalContext(MarshalConfig(resolver = Some(registry), waitForRegister = true))
    (1 to 3).foreach(_ => writing.writing(writer))
    assertEquals(registry.registers, 1)
    assert(registry.kept.contains(writer.schema))

    val reading = new MarshalContext(MarshalConfig(resolver = Some(registry)))
    (1 to 2).foreach(_ => assertEquals(reading.schema(writer.schema).map(_.hashHex), Some(writer.schema)))
    assertEquals(registry.resolves, 1)
  }

  test("a message under the codec's own hash is read as it is, and the registry is not asked") {
    val registry = new FakeRegistry
    val m = new MarshalContext(MarshalConfig(resolver = Some(registry)))
    m.decodeFrom(writer, writer.schema, order) match {
      case Decoded.Message(v) => assertEquals(new String(writer.compileDescriptor().encodeJson(v), StandardCharsets.UTF_8), """{"id":"A1","note":null,"qty":2,"legacy":"x"}""")
      case other => fail(s"not read: $other")
    }
    assertEquals(registry.resolves, 0)
  }

  test("a hash nothing resolves is refused naming the hash, or passed undecoded by setting") {
    val registry = new FakeRegistry
    val e = intercept[UnknownSchemaException](new MarshalContext(MarshalConfig(resolver = Some(registry))).decodeFrom(reader, writer.schema, order))
    assertEquals(e.hash, writer.schema)
    assert(e.getMessage.contains(writer.schema), e.getMessage)

    new MarshalContext(MarshalConfig(resolver = Some(registry), unknown = UnknownSchema.Pass)).decodeFrom(reader, writer.schema, order) match {
      case Decoded.Undecoded(hash, b) => assertEquals(hash, writer.schema); assert(b.sameElements(order))
      case other => fail(s"not passed: $other")
    }

    registry.failure = Some("the registry is down")
    val down = intercept[UnknownSchemaException](new MarshalContext(MarshalConfig(resolver = Some(registry))).decodeFrom(reader, writer.schema, order))
    assert(down.getMessage.contains("the registry is down"), down.getMessage)
  }

  test("a message under another schema is read by the writer's resolved schema, transcoded; the schema is resolved once") {
    val registry = new FakeRegistry
    registry.kept(writer.schema) = bytes(writerDescriptor)
    val m = new MarshalContext(MarshalConfig(resolver = Some(registry)))
    for (_ <- 1 to 2)
      m.decodeFrom(reader, writer.schema, order) match {
        case Decoded.Message(v) =>
          assertEquals(new String(reader.compileDescriptor().encodeJson(v), StandardCharsets.UTF_8), """{"id":"A1","note":null,"qty":2,"priority":3,"tags":null}""")
        case other => fail(s"not read: $other")
      }
    assertEquals(registry.resolves, 1)
  }

  test("a descriptor of another hash is not trusted, from a caller or from a registry") {
    intercept[EncodeException](new MarshalContext().schema(writer.schema, bytes(readerDescriptor)))
    val lying = new FakeRegistry
    lying.kept(writer.schema) = bytes(readerDescriptor)
    assertEquals(new MarshalContext(MarshalConfig(resolver = Some(lying))).schema(writer.schema), None)
    val e = intercept[UnknownSchemaException](new MarshalContext(MarshalConfig(resolver = Some(lying))).decodeFrom(reader, writer.schema, order))
    assert(e.getMessage.contains("the schema registry's answer"), e.getMessage)
  }

  test("a descriptor the caller sent is used before the registry is asked, and kept") {
    val registry = new FakeRegistry
    val m = new MarshalContext(MarshalConfig(resolver = Some(registry)))
    assert(m.schema(writer.schema, bytes(writerDescriptor)).isDefined)
    assert(m.schema(writer.schema).isDefined)
    assertEquals(registry.resolves, 0)
  }

  test("in the background a write does not wait, and a failed registration is tried again after retryAfter, not before; waiting, a write fails with the registry") {
    val hold = new CountDownLatch(1)
    val held = new FakeRegistry(hold = Some(hold))
    new MarshalContext(MarshalConfig(resolver = Some(held))).writing(writer)
    hold.countDown()
    waitFor(held.registers == 1)

    val failing = new FakeRegistry(failure = Some("refused"))
    val m = new MarshalContext(MarshalConfig(resolver = Some(failing), retryAfter = java.time.Duration.ofMillis(300)))
    m.writing(writer)
    waitFor(failing.registers == 1)
    Thread.sleep(5)
    // writes soon after the failure do not ask the registry again
    (1 to 5).foreach(_ => m.writing(writer))
    assertEquals(failing.registers, 1)
    Thread.sleep(600)
    m.writing(writer)
    waitFor(failing.registers == 2)

    val e = intercept[EncodeException](new MarshalContext(MarshalConfig(resolver = Some(failing), waitForRegister = true)).writing(writer))
    assert(e.getMessage.contains("refused"), e.getMessage)
  }

  test("a registration that is interrupted is a failed one, which a later write tries again") {
    val hold = new CountDownLatch(1)
    val registry = new FakeRegistry(hold = Some(hold))
    val m = new MarshalContext(MarshalConfig(resolver = Some(registry), waitForRegister = true, retryAfter = java.time.Duration.ZERO))
    Thread.currentThread.interrupt()
    // munit's intercept passes an InterruptedException on
    assert(try { m.writing(writer); false } catch { case _: InterruptedException => true }, "the write was not interrupted")
    hold.countDown()
    // on a thread of its own: a registration left open holds the write for good
    val later = new FutureTask[Unit](() => m.writing(writer))
    Thread.ofVirtual().start(later)
    later.get(5, TimeUnit.SECONDS)
    // the interrupted call, which goes on without its caller, and the later write's
    waitFor(registry.registers == 2)
  }

  test("a resolver that does not answer within the timeout is a failure") {
    val slow = new Resolver {
      def resolve(hashes: Seq[String]) = { Thread.sleep(10_000); Right(Map.empty) }
      def register(descriptors: Seq[Array[Byte]]) = Right(())
      def seen(hashes: Seq[String]) = Right(())
    }
    val m = new MarshalContext(MarshalConfig(resolver = Some(slow), timeout = java.time.Duration.ofMillis(50)))
    val e = intercept[UnknownSchemaException](m.decodeFrom(reader, writer.schema, order))
    assert(e.getMessage.contains("did not answer within 50 ms"), e.getMessage)
  }

  test("what a program writes and reads is told with seen: the first at once, then at most once per seenEvery; a failed report's hashes go with the next") {
    val every = java.time.Duration.ofMillis(300)
    val registry = new FakeRegistry
    val m = new MarshalContext(MarshalConfig(resolver = Some(registry), seenEvery = every))
    m.writing(writer)
    waitFor(registry.toldNow.size == 1)
    assertEquals(registry.toldNow.head, Seq(writer.schema))
    // within seenEvery nothing is told; the next note after it tells every hash noted since, once each: the
    // writer's hash noted only by reading, twice, and one noted by hand
    (1 to 2).foreach(_ => m.decodeFrom(reader, writer.schema, order))
    m.seen("cc")
    assertEquals(registry.toldNow.size, 1)
    Thread.sleep(600)
    m.seen()
    waitFor(registry.toldNow.size == 2)
    assertEquals(registry.toldNow(1), Seq(writer.schema, "cc").sorted)

    val failing = new FakeRegistry
    failing.seenFailure = Some("down")
    val f = new MarshalContext(MarshalConfig(resolver = Some(failing), seenEvery = every))
    f.seen("aa")
    Thread.sleep(600)
    failing.seenFailure = None
    f.seen("bb")
    waitFor(failing.toldNow.size == 1)
    assertEquals(failing.toldNow.head, Seq("aa", "bb"))
  }
}
