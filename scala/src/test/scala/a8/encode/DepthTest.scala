package a8.encode

import java.nio.charset.StandardCharsets.UTF_8

/** How deep a message may nest (../spec/README.md, sections 3, 4 and 11): what a reader counts, and the setting. */
class DepthTest extends munit.FunSuite {

  private val names = Vector("Ok", "Held")

  private def tooDeep(limit: Int, at: Int) = s"the message nests deeper than the limit of $limit levels at byte $at"

  private def unhex(s: String): Array[Byte] = s.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray

  private def json(text: String, limit: Int, passUnknown: Boolean = false) = new JsonReader(text.getBytes(UTF_8), passUnknown, limit)

  private def refused(what: String, want: String)(read: => Any): Unit = assertEquals(intercept[EncodeException](read).getMessage, want, what)

  private def refusedEnding(what: String, want: String)(read: => Any): Unit = {
    val error = intercept[EncodeException](read).getMessage
    assert(error.endsWith(want), s"$what: ...${error.takeRight(200)}; want \"$want\"")
  }

  test("after each kind of value the count of what is open is what the wire says") {
    for ((wire, read) <- Seq[(String, Reader => Any)](
        "c0" -> (_.nil()), "c3" -> (_.bool()), "05" -> (_.int()), "ff" -> (_.int()), "cd0102" -> (_.int()),
        "d3ffffffffffffff00" -> (_.int()), "a178" -> (_.str()), "c40109" -> (_.bytes()), "06" -> (_.timestamp()),
        "07" -> (_.duration()), "08" -> (_.date()), "09" -> (_.time()), "a25b5d" -> (_.json()), "920502" -> (_.num()),
        "92c40900ffffffffffffffff02" -> (_.num()), "930502a3555344" -> (_.money()), "90" -> (_.arrayLen()), "80" -> (_.mapLen()),
        "dc0000" -> (_.record(0, "R")), "9203c0" -> { r => r.tagged(); r.nil() },
        "81a161930102c3" -> { r => r.mapLen(); r.str(); r.skip() }, "c4020909" -> (_.skip()),
        "82a161930102c3a16281a16301" -> (_.skip()), "91919190" -> (_.skip()))) {
      // [value, [value], value], [[]]: the last value ends the array, and what opens after is at the first level.
      val r = new Reader(unhex("93" + wire + "91" + wire + wire + "9190"), 8)
      r.arrayLen()
      assertEquals(r.depth, 1, wire)
      read(r)
      // a read of another kind fails and is not counted
      intercept[EncodeException](r.str())
      intercept[EncodeException](r.mapLen())
      assert(!r.nil())
      r.arrayLen()
      assertEquals(r.depth, 2, wire)
      read(r)
      read(r)
      r.arrayLen()
      assertEquals(r.depth, 1, wire)
      r.arrayLen()
      r.done()
    }
  }

  test("an opening past the limit is refused at its byte and not read") {
    for ((wire, place, read) <- Seq[(String, String, Reader => Any)](
        ("9100", "", _.arrayLen()), ("90", "", _.arrayLen()), ("dc000100", "", _.skip()), ("810000", "", _.mapLen()),
        ("920000", "", _.tagged()), ("92c0c0", "R: ", _.record(2, "R")), ("920001", "", _.num()), ("930000a3555344", "", _.money()))) {
      def after(levels: Int): Reader = {
        val r = new Reader(unhex("91" * levels + wire), 20)
        for (_ <- 0 until levels) r.arrayLen()
        r
      }
      read(after(19))
      val past = after(20)
      refused(wire, place + tooDeep(20, 20))(read(past))
      assertEquals(past.i, 20, wire)
    }
  }

  test("an opening in JSON past the limit is refused at its byte") {
    for ((text, place, read) <- Seq[(String, String, JsonReader => Any)](
        ("[]", "", _.arrayOpen()), ("[ ]", "", _.mapOpen()), ("{}", "", _.objectOpen()), ("{\"Ok\":1}", "U: ", _.tag(names, "U")),
        ("{\"case\":\"Ok\"}", "E: ", _.caseTag(names, "E")), ("{\"a\":1}", "", _.skip()))) {
      def after(levels: Int): JsonReader = {
        val r = json("[" * levels + " " + text, 3)
        for (_ <- 0 until levels) r.arrayOpen()
        r
      }
      read(after(2))
      val past = after(3)
      refused(text, place + tooDeep(3, 4))(read(past))
    }
  }

  test("a pair of a Map is a level, and a Json has none") {
    val r = json("[[1,[[[[]]]]],[2,0]] [[[]]]", 2)
    r.mapOpen()
    var first = true
    while (r.mapMore(first)) { r.int(); r.pairValue(); r.json(); r.pairEnd(); first = false }
    refused("three arrays after", tooDeep(2, 23))(r.skip())
    val one = json("[[1,2]]", 1)
    one.mapOpen()
    refused("a pair", tooDeep(1, 1))(one.mapMore(true))
  }

  test("the way to the member \"case\" refuses no Json, and the object is counted once") {
    val r = json("{\"any\":[[[[]]]],\"case\":\"Held\"}", 1)
    assertEquals(r.caseTag(names, "E"), -2)
    r.objectOpen()
    assert(r.nextKey(true))
    r.json()
    assert(r.nextKey(false))
    r.skip()
    assert(!r.nextKey(false))
    r.done()
    val none = json("{\"any\":[[]],\"case\":\"Ok\"}", 2)
    assertEquals(none.caseTag(names, "E"), -1)
    refused("a case with no fields", tooDeep(2, 8))(none.skip())
  }

  test("what a reader passes over is counted") {
    def read(text: String): Unit = { val r = json(text, 3, passUnknown = true); r.objectOpen(); r.nextKey(true); r.unknown("R", "a") }
    read("{\"later\":[[1],[2]]}")
    refused("four levels", "R: " + tooDeep(3, 15))(read("{\"later\":[[1],[[2]]]}"))
  }

  // --- the setting ---

  private def codec(added: Field*): Codec[Any] = {
    val d = Descriptor(
      root = Type.Named("Link"),
      types = Vector(Declared("Link", Shape.Record(added.toVector :+ Field("next", Type.Union(Vector(Type.Named("Link"), Type.Null)))))))
    val s = Schema.compile(d)
    Codec[Any]("Link", s.hashHex, Values.write(s.root, _, _), Values.read(s.root, _), Values.writeJson(s.root, _, _), Values.readJson(s.root, _),
      "", new String(DescriptorMessage.json(d), UTF_8))
  }

  private def links(n: Int): Array[Byte] = Array.fill(n)(0x91.toByte) :+ 0xc0.toByte

  test("a context's setting holds for what it reads, of the codec's schema and of another") {
    val first = codec()
    val later = codec(Field("added", Type.Int, Some(Json("7"))))
    for (limit <- Seq(1, 50, 300, MarshalConfig.maxDepthLimit)) {
      val m = new MarshalContext(MarshalConfig(maxDepth = limit))
      m.own(first) // a descriptor is not held to the setting
      for (reader <- Seq(first, later)) {
        m.decodeFrom(reader, first.schema, links(limit))
        refusedEnding(s"$limit levels and one", tooDeep(limit, limit))(m.decodeFrom(reader, first.schema, links(limit + 1)))
      }
    }
  }

  test("a message in JSON as deep as the maximum is read and written") {
    val s = codec().compileDescriptor()
    val max = MarshalConfig.maxDepthLimit
    def text(levels: Int): Array[Byte] = ("{\"next\":" * levels + "null" + "}" * levels).getBytes(UTF_8)
    assert(java.util.Arrays.equals(s.encodeJson(s.decodeJson(text(max), false, max)), text(max)))
    refusedEnding("one level more", tooDeep(max, max * 8))(s.decodeJson(text(max + 1), false, max))
  }

  test("a message as deep as the default is read, transcoded and written on a stack of 1 MB, a thread's default on Linux") {
    var failure: Throwable = null
    val t = new Thread(null, () =>
      try {
        val limit = MarshalConfig.defaultMaxDepth
        val (first, later) = (codec(), codec(Field("added", Type.Int, Some(Json("7")))))
        val m = new MarshalContext()
        m.own(first)
        for (reader <- Seq(first, later)) {
          val Decoded.Message(v) = m.decodeFrom(reader, first.schema, links(limit)): @unchecked
          reader.decodeJson(reader.encodeJson(v))
          refusedEnding("one level more", tooDeep(limit, limit))(m.decodeFrom(reader, first.schema, links(limit + 1)))
        }
      } catch { case e: Throwable => failure = e }, "small", 1 << 20)
    t.start()
    t.join()
    if (failure != null) throw failure
  }

  test("a reader with no context takes the shared context's setting") {
    val c = codec()
    val before = MarshalContext.shared.currentConfig
    try {
      MarshalContext.shared.configure(before.copy(maxDepth = 300))
      c.decode(links(300))
      refusedEnding("the codec", tooDeep(300, 300))(c.decode(links(301)))
      refused("a reader", tooDeep(300, 300))(new Reader(links(301)).skip())
      refused("a JSON reader", tooDeep(300, 300))(new JsonReader(("[" * 301).getBytes(UTF_8)).skip())
    } finally MarshalContext.shared.configure(before)
    assertEquals(MarshalConfig.defaultMaxDepth, 256)
    refusedEnding("the default", tooDeep(256, 256))(c.decode(links(257)))
  }

  test("a setting past the maximum or below one is refused") {
    for (depth <- Seq(1001, Int.MaxValue, 0, -1)) {
      val error = intercept[IllegalArgumentException](MarshalConfig(maxDepth = depth)).getMessage
      assertEquals(error, s"encode: the maxDepth $depth is refused: a maxDepth is from 1 to 1000")
    }
  }
}
