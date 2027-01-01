package a8.encode

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

/** What a descriptor may cost (../spec/README.md, sections 8, 10 and 11): the vectors of ../vectors/limits, and the
  * setting.
  */
class SchemaLimitsTest extends munit.FunSuite {

  private def refused(what: String, want: String)(f: => Any): Unit = assertEquals(intercept[EncodeException](f).getMessage, want, what)

  private def textRefusal(name: String, limit: Int) = s"$name: the canonical text is longer than the limit of $limit bytes"

  private def record(name: String, fields: Field*): Declared = Declared(name, Shape.Record(fields.toVector))

  /** n records, each of two fields of the one before: a text that doubles with each. */
  private def doubling(n: Int): Descriptor =
    Descriptor(
      root = Type.Named(s"T${n - 1}"),
      types = record("T0", Field("a", Type.Int)) +: (1 until n).toVector.map(i => record(s"T$i", Field("a", Type.Named(s"T${i - 1}")), Field("b", Type.Named(s"T${i - 1}")))))

  private def allocated(f: => Any): Long = {
    val threads = java.lang.management.ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
    val before = threads.getCurrentThreadAllocatedBytes
    f
    threads.getCurrentThreadAllocatedBytes - before
  }

  /** f on a thread of a stack of 384 KB, so that 512 KB has room for the calls around a compile. */
  private def onSmallStack(f: => Unit): Unit = {
    var failure: Throwable = null
    val t = new Thread(null, () => try f catch { case e: Throwable => failure = e }, "small", 384 << 10)
    t.start()
    t.join()
    if (failure != null) throw failure
  }

  test("a text is refused at the byte past the limit, while it is written") {
    val whole = Schema.compile(doubling(6), MarshalConfig.defaultMaxSchemaText, 0)
    val size = whole.canonicalText.length
    assertEquals(Schema.compile(doubling(6), size, 0).hashHex, whole.hashHex)
    refused("a byte past", textRefusal("T5", size - 1))(Schema.compile(doubling(6), size - 1, 0))
    for (limit <- 1 until size) {
      val w = new Schema.TextWriter(limit)
      intercept[EncodeException](w.write(whole.root))
      assert(w.length <= limit && w.text.length == w.length, s"the limit $limit: ${w.length} bytes are held")
    }
    // 15 types are a text of 426 KB.
    refused("15 types", textRefusal("T14", 2048))(Schema.compile(doubling(15), 2048, 0))
    val used = allocated(intercept[EncodeException](Schema.compile(doubling(15), 2048, 0)))
    assert(used < 300_000, s"refusing 15 types at 2 KB allocated $used bytes")
  }

  // 15 types at the most, whose text is 426 KB: a library that lost the limit fails, and takes no more than that.
  test("a text past the limit is refused at the default") {
    for (n <- Seq(13, 15)) refused(s"$n types", textRefusal(s"T${n - 1}", 65536))(Schema.compile(doubling(n)))
  }

  // --- the vectors ---

  private val parts: Vector[Declared] = Vector(
    record("Part", Field("text", Type.Str), Field("times", Type.Union(Vector(Type.Int, Type.Null)))),
    Declared("Parts", Shape.Over(Type.List(Type.Named("Part")))))

  private def file(name: String, types: Declared*): Vector[Vector[Any]] = {
    val dir = Seq("../vectors/limits", "vectors/limits").map(Paths.get(_)).find(Files.isDirectory(_)).getOrElse(fail("no vectors/limits"))
    val s = Schema.compile(Descriptor(root = Type.List(Type.Named("Group")), types = types.toVector ++ parts))
    rows(s.decodeJson(Files.readAllBytes(dir.resolve(name))))
  }

  private def rows(v: Any): Vector[Vector[Any]] = v.asInstanceOf[Vector[Any]].map(_.asInstanceOf[Record].fields)

  private val empty = Some(Json("\"\""))

  /** A long text by a rule: {i} in a part is the number of the repetition, from 0, and {i+1} the next. */
  private def numbered(v: Any): Array[Byte] = {
    val b = new java.lang.StringBuilder
    for (p <- rows(v)) {
      val text = p(0).asInstanceOf[String]
      if (p(1) == null) b.append(text)
      else for (i <- 0 until p(1).asInstanceOf[Long].toInt) b.append(text.replace("{i+1}", (i + 1).toString).replace("{i}", i.toString))
    }
    b.toString.getBytes(UTF_8)
  }

  private def compiled(v: Any): Schema = Schema.compile(DescriptorMessage.readJson(numbered(v)))

  /** f is refused with an error that ends with want, and with none when want is empty. */
  private def refusedAs(want: String)(f: => Any): Unit =
    if (want.isEmpty) f
    else {
      val error = intercept[EncodeException](f).getMessage
      assert(error.endsWith(want), s"...${error.takeRight(300)}; want \"$want\"")
    }

  for (g <- file("descriptors.json", record("Group", Field("about", Type.Str), Field("descriptor", Type.Named("Parts")), Field("hash", Type.Str, empty), Field("refused", Type.Str, empty))))
    test(s"descriptors.json: ${g(0)}") {
      onSmallStack {
        refusedAs(g(3).asInstanceOf[String]) { assertEquals(compiled(g(1)).hashHex, g(2).asInstanceOf[String]) }
      }
    }

  for (g <- file(
      "pairs.json",
      record("Group", Field("about", Type.Str), Field("writer", Type.Named("Parts")), Field("reader", Type.Named("Parts")), Field("refused", Type.Str, empty), Field("messages", Type.List(Type.Named("Message")), Some(Json("[]")))),
      record("Message", Field("about", Type.Str), Field("msgpack", Type.Named("Parts")), Field("refused", Type.Str, empty))))
    test(s"pairs.json: ${g(0)}") {
      onSmallStack {
        val (writer, reader) = (compiled(g(1)), compiled(g(2)))
        refusedAs(g(3).asInstanceOf[String]) {
          val t = Transcoder(writer, reader)
          for (m <- rows(g(4)))
            refusedAs(m(2).asInstanceOf[String])(reader.decode(t.transcode(new String(numbered(m(1)), UTF_8).grouped(2).map(Integer.parseInt(_, 16).toByte).toArray)))
        }
      }
    }

  test("64 enums, each in a field of a case of the one before, take no large stack") {
    val n = Schema.maxOpenTypes
    val types = (0 until n).toVector.map { i =>
      Declared(s"E$i", Shape.Enum(Vector(Case("Only", Some(Vector(Field("a", if (i < n - 1) Type.Named(s"E${i + 1}") else Type.Named("End"))))))))
    }
    def chain(from: Int, end: Field*) = Schema.compile(Descriptor(types :+ record("End", end*), Type.Named(s"E$from")))
    onSmallStack {
      Transcoder(chain(2), chain(2, Field("b", Type.Int, Some(Json("1")))))
      refusedAs("the types nest deeper than the limit of 64")(chain(0))
    }
  }

  // --- the setting, and the caches ---

  test("a context's setting holds for the schemas it compiles, and the shared one's for the others") {
    val s = Schema.compile(doubling(6))
    val size = s.canonicalText.length
    val descriptor = DescriptorMessage.json(doubling(6))
    val codec = Codec[Any]("C", s.hashHex, Values.write(s.root, _, _), Values.read(s.root, _), Values.writeJson(s.root, _, _), Values.readJson(s.root, _), "", new String(descriptor, UTF_8))
    def context(limit: Int) = new MarshalContext(MarshalConfig(maxSchemaText = limit))
    for (limit <- Seq(size, MarshalConfig.maxSchemaTextLimit)) {
      context(limit).own(codec)
      assert(context(limit).schema(s.hashHex, descriptor).isDefined)
    }
    for (limit <- Seq(1, size - 1)) {
      val want = "the descriptor: " + textRefusal("T5", limit)
      refused("own", "C: " + want)(context(limit).own(codec))
      refused("sent", want)(context(limit).schema(s.hashHex, descriptor))
    }
    val before = MarshalContext.shared.currentConfig
    try {
      MarshalContext.shared.configure(before.copy(maxSchemaText = size - 1))
      refused("compiled with no context", textRefusal("T5", size - 1))(Schema.compile(doubling(6)))
      refused("a codec", "the descriptor: " + textRefusal("T5", size - 1))(codec.compileDescriptor())
    } finally MarshalContext.shared.configure(before)
    Schema.compile(doubling(6))
  }

  test("a setting past the maximum or below one is refused") {
    for (size <- Seq((1 << 20) + 1, Int.MaxValue, 0, -1)) {
      val error = intercept[IllegalArgumentException](MarshalConfig(maxSchemaText = size)).getMessage
      assertEquals(error, s"encode: the maxSchemaText $size is refused: a maxSchemaText is from 1 to 1048576")
    }
    assertEquals(MarshalConfig().maxSchemaText, 65536)
  }

  test("the schemas and the transcoders kept for callers are held to 8 MB") {
    val m = new MarshalContext()
    val own = Schema.compile(Descriptor(Vector(record("R")), Type.Named("R")))
    for (i <- 0 until 100) {
      val d = Descriptor(Vector(record("R", Field(s"f$i", Type.Int, aliases = Vector("x" * 100_000)))), Type.Named("R"))
      val hash = Schema.compile(d).hashHex
      for (_ <- 0 until 2) m.transcoder(m.schema(hash, DescriptorMessage.json(d)).get, own)
    }
    assertEquals(MarshalContext.kept(m), (83, 83))
  }
}
