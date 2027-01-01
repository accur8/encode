package a8.encode

/** The msgpack writer and reader at the level a codec drives them: the cases of the Go library's
  * msgpack_test.go, held here to the same bytes and errors.
  */
class MsgpackTest extends munit.FunSuite {

  private def bytes(xs: Int*): Array[Byte] = xs.map(_.toByte).toArray

  private def written(write: Writer => Unit): Array[Byte] = { val w = new Writer; write(w); w.toByteArray }

  private def refused(what: String, want: String)(read: => Any): Unit =
    try { read; fail(s"$what was read; want the error \"$want\"") }
    catch { case e: EncodeException => assertEquals(e.getMessage, want, what) }

  test("every Int reads back as written, at each edge between two msgpack integer forms") {
    for (i <- Seq(0L, 1L, 127L, 128L, 255L, 256L, 65535L, 65536L, (1L << 32) - 1, 1L << 32, Long.MaxValue,
        -1L, -32L, -33L, -128L, -129L, -32768L, -32769L, Int.MinValue.toLong, Int.MinValue.toLong - 1, Long.MinValue)) {
      val r = new Reader(written(_.int(i)))
      assertEquals(r.int(), i)
      r.done()
    }
  }

  test("an Int written in a longer form than needed is read; an unsigned value past the largest Int is refused") {
    for ((b, want) <- Seq(
        bytes(0xcf, 0, 0, 0, 0, 0, 0, 0, 5) -> 5L,
        bytes(0xd3, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xfb) -> -5L,
        bytes(0xd0, 0xfb) -> -5L,
        bytes(0xd1, 0xff, 0xfb) -> -5L,
        bytes(0xd2, 0xff, 0xff, 0xff, 0xfb) -> -5L))
      assertEquals(new Reader(b).int(), want)
    refused("0x8000000000000000", "the integer 9223372036854775808 at byte 0 is past the largest Int")(new Reader(bytes(0xcf, 0x80, 0, 0, 0, 0, 0, 0, 0)).int())
  }

  test("a Str and Bytes read back at each length where the msgpack form changes") {
    for (n <- Seq(0, 1, 31, 32, 255, 256, 65535, 65536)) {
      val s = "x" * n
      val r = new Reader(written { w => w.str(s); w.bytes(s.getBytes) })
      assertEquals(r.str(), s)
      assertEquals(r.bytes().toSeq, s.getBytes.toSeq)
      r.done()
    }
  }

  test("an array's count reads back, and a count the message cannot back is refused") {
    for (n <- Seq(0, 15, 16, 65535, 65536))
      assertEquals(new Reader(written(_.arrayLen(n)) ++ new Array[Byte](n)).arrayLen(), n)
    refused("an array of 2^31 - 1", "an array of 2147483647 values at byte 5, and the message has 0 bytes left")(new Reader(bytes(0xdd, 0x7f, 0xff, 0xff, 0xff)).arrayLen())
  }

  test("a map's count reads back, and a count the message cannot back is refused: an entry is two bytes at the least") {
    for (n <- Seq(0, 15, 16, 65535, 65536))
      assertEquals(new Reader(written(_.mapLen(n)) ++ new Array[Byte](2 * n)).mapLen(), n)
    refused("a map of 2", "a map of 2 entries at byte 1, and the message has 3 bytes left")(new Reader(bytes(0x82, 0, 0, 0)).mapLen())
    refused("an array", "expected a map and found an array at byte 0")(new Reader(bytes(0x90)).mapLen())
  }

  test("[index, value] answers the index and leaves the value next") {
    val r = new Reader(bytes(0x92, 0x03, 0xc3))
    assert(r.isArray, "an array is next")
    assertEquals(r.tagged(), 3L)
    assertEquals(r.bool(), true)
    r.done()
    assert(!new Reader(bytes(0x03)).isArray && !new Reader(Array.emptyByteArray).isArray, "an integer and the end of the message are not arrays")
    refused("[3]", "expected an index and a value and found an array of 1 values at byte 0")(new Reader(bytes(0x91, 0x03)).tagged())
    refused("[\"x\", true]", "expected an integer and found a string at byte 1")(new Reader(bytes(0x92, 0xa1, 'x', 0xc3)).tagged())
  }

  test("the error names what the schema has, what the wire has, and where") {
    val r = new Reader(written { w => w.bool(true); w.str("x") })
    refused("a boolean", "expected an integer and found a boolean at byte 0")(r.int())
    assertEquals(r.bool(), true)
    refused("a string", "expected bytes and found a string at byte 1")(r.bytes())
    assert(!r.nil(), "a string is not nil")
    refused("nothing", "expected a string and found the end of the message at byte 0")(new Reader(Array.emptyByteArray).str())
  }

  test("a value is read past without the thread's stack, no deeper than the limit") {
    def deep(levels: Int, opening: Int*): Array[Byte] = Array.tabulate(levels * opening.length)(k => opening(k % opening.length).toByte)
    for ((name, opening, end) <- Seq(
        ("arrays", Seq(0x91), (_: Int) => bytes(0xc0)),
        ("maps, each the value of one", Seq(0x81, 0x01), (_: Int) => bytes(0xc0)),
        ("maps, each the key of one", Seq(0x81), (levels: Int) => new Array[Byte](levels + 1)))) {
      val r = new Reader(deep(256, opening*) ++ end(256) ++ bytes(0x07))
      r.skip()
      assertEquals(r.int(), 7L, name)
      r.done()
      for (levels <- Seq(257, 1000000))
        refused(name, s"the message nests deeper than the limit of 256 levels at byte ${256 * opening.length}")(new Reader(deep(levels, opening*) ++ end(levels)).skip())
    }
    refused("arrays cut short", "an array of 1 values at byte 200, and the message has 0 bytes left")(new Reader(deep(200, 0x91)).skip())
  }

  test("each value is read past to its end, and a value cut short or of no type is refused where it is") {
    def unhex(s: String): Array[Byte] = s.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray
    for (text <- Seq("07", "ff", "c0", "c2", "c3", "cd0102", "a178", "d90178", "c40109", "90", "80", "dc0000", "de0000",
        "93019202c003", "82a161930102c3a16281a16301", "929182010203049105")) {
      val r = new Reader(unhex(text) ++ bytes(0x07))
      r.skip()
      assertEquals(r.int(), 7L, text)
      r.done()
    }
    for ((text, want) <- Seq(
        "" -> "expected a value and found the end of the message at byte 0",
        "ca00000000" -> "expected a value and found a float at byte 0",
        "c1" -> "expected a value and found the msgpack byte 0xc1 at byte 0",
        "cd01" -> "the message ends inside an integer at byte 0",
        "c403aa" -> "the message ends inside 3 bytes at byte 2",
        "92a178" -> "expected a value and found the end of the message at byte 3",
        "9201a378" -> "the message ends inside a string of 3 bytes at byte 3",
        "929101c1" -> "expected a value and found the msgpack byte 0xc1 at byte 3",
        "919301" -> "an array of 3 values at byte 2, and the message has 1 bytes left",
        "918201" -> "a map of 2 entries at byte 2, and the message has 1 bytes left",
        "8191c0" -> "2 values are still to come at byte 2, and the message has 1 bytes left"))
      refused(text, want)(new Reader(unhex(text)).skip())
  }
}
