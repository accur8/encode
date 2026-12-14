package a8.encode

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration

/** The forms of a Num, a Timestamp, a Duration and a Str that the vectors do not reach: the cases of the Go
  * library's prims_test.go, held here to the same bytes and text.
  */
class PrimsTest extends munit.FunSuite {

  private def hex(b: Array[Byte]): String = b.map(x => f"${x & 0xff}%02x").mkString

  private def unhex(s: String): Array[Byte] = s.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray

  private def json(text: String): JsonReader = new JsonReader(text.getBytes(UTF_8))

  private def packed(n: java.math.BigDecimal): Array[Byte] = { val w = new Writer; w.num(n); w.toByteArray }

  private def refused(what: String, want: String)(read: => Any): Unit =
    try { read; fail(s"$what was read; want an error with \"$want\"") }
    catch { case e: EncodeException => assert(e.getMessage.contains(want), s"$what: ${e.getMessage}; want \"$want\"") }

  test("a Num's msgpack bytes and JSON text, each read back to the same coefficient and scale") {
    for ((text, msgpack) <- Seq(
        "0" -> "920000", "12.50" -> "92cd04e202", "1.5" -> "920f01", "1.50" -> "92cc9602", "-0.001" -> "92ff03",
        "9223372036854775807" -> "92d37fffffffffffffff00", "-9223372036854775808" -> "92d3800000000000000000",
        "9223372036854775808" -> "92c40900800000000000000000", "-9223372036854775809" -> "92c409ff7fffffffffffffff00",
        "18446744073709551616.5" -> "92c4090a000000000000000501", "-18446744073709551616" -> "92c409ff000000000000000000")) {
      val n = Prims.parseNum(text)
      assertEquals(hex(packed(n)), msgpack, text)
      assertEquals(Prims.numText(n), text)
      val r = new Reader(unhex(msgpack))
      val back = r.num()
      r.done()
      assertEquals(back, n, s"$text read back") // BigDecimal.equals holds the scale too
      assertEquals(json(text).num(), n, s"$text read back from JSON")
    }
  }

  test("a Num whose plain notation would not hold the scale, or would be mostly zeros, is written with an exponent") {
    for ((text, want) <- Seq(
        "1e3" -> "1E+3", "1.5E-3" -> "0.0015", "-2e0" -> "-2", "15e2" -> "1.5E+3", "0.000001" -> "0.000001",
        "0.0000001" -> "1E-7", "-1.25e-9" -> "-1.25E-9", "0e5" -> "0E+5", "0.00" -> "0.00", "1E-999999999" -> "1E-999999999",
        "1e999999999" -> "1E+999999999", "-9223372036854775808e1" -> "-9.223372036854775808E+19")) {
      val n = json(text).num()
      assertEquals(Prims.numText(n), want, text)
      assertEquals(json(want).num(), n, s"$text: $want read back")
      assertEquals(new Reader(packed(n)).num(), n, s"$text through msgpack")
    }
    // No count of digits is refused.
    val long = "-" + "7" * 5000 + "." + "3" * 5000
    val n = json(long).num()
    assertEquals(Prims.numText(n), long)
    assertEquals(Prims.numText(new Reader(packed(n)).num()), long)
  }

  test("what a reader does not take as a Num") {
    for ((raw, want) <- Seq(
        "a431322e35" -> "expected a Num: an array of the coefficient and the scale", "9100" -> "the array of 1 at byte 0 is not a Num",
        "92c4010500" -> "are not a Num's coefficient", "92c40900000000000000000100" -> "are not a Num's coefficient",
        "92c409ffffffffffffffffff00" -> "are not a Num's coefficient", "9201d30000000080000000" -> "is past what a scale holds",
        "9201a130" -> "expected an integer"))
      refused(raw, want)(new Reader(unhex(raw)).num())
    for ((text, want) <- Seq(
        "\"1.5\"" -> "expected a number and found a string", "01" -> "is not a Num", "1." -> "is not a Num",
        "1e2147483649" -> "is past what a scale holds", "1e99999999999999999999" -> "is past what a scale holds"))
      refused(text, want)(json(text).num())
  }

  test("a reader of JSON cuts a Timestamp and a Duration finer than a millisecond to the millisecond") {
    for ((text, want) <- Seq(
        "\"2026-10-26T14:30:00.1239Z\"" -> "2026-10-26T14:30:00.123Z", "\"2026-10-26T16:30:00.999999999+02:00\"" -> "2026-10-26T14:30:00.999Z",
        "\"1969-12-31T23:59:59.9999Z\"" -> "1969-12-31T23:59:59.999Z", "\"2026-10-26T14:30:00Z\"" -> "2026-10-26T14:30:00.000Z",
        "\"2026-10-26T14:30:00.12345678901234Z\"" -> "2026-10-26T14:30:00.123Z"))
      assertEquals(Prims.timestampText(json(text).timestamp()), want, text)
    for ((text, want) <- Seq(
        "\"0.5 ms\"" -> 0L, "\"1.0009 s\"" -> 1000L, "1.9" -> 1L, "-1.9" -> -1L, "\"165.1 s\"" -> 165100L, "2.5e2" -> 250L, "\"0.5 m\"" -> 30000L))
      assertEquals(json(text).duration().toMillis, want, text)
    for (text <- Seq("\"yesterday\"", "\"2026-10-26 14:30:00Z\"", "\"2026-10-26T14:30Z\"", "\"2026-13-26T14:30:00Z\"", "5"))
      refused(text, "Timestamp")(json(text).timestamp())
  }

  test("a Duration's text, written and read back") {
    for ((ms, want) <- Seq(0L -> "0 s", 7200000L -> "2 h", 5400000L -> "90 m", 45000L -> "45 s", 165100L -> "165.1 s", 250L -> "250 ms", -1500L -> "-1.5 s", -250L -> "-250 ms")) {
      assertEquals(Prims.durationText(Duration.ofMillis(ms)), want)
      assertEquals(Prims.parseDuration(want).toMillis, ms, want)
    }
    // a part of a millisecond is dropped toward zero, as the Go library drops the part
    assertEquals(Prims.millis(Duration.ofNanos(-1500000)), -1L)
    assertEquals(Prims.millis(Duration.ofNanos(1999999)), 1L)
    for ((text, want) <- Seq("\"5 minutes\"" -> "the unit \"minutes\" is not one of ms, s, m or h", "\"5\"" -> "an amount and a unit", "\"x s\"" -> "is not a number", "\"1e30 h\"" -> "longer than a Duration holds", "true" -> "expected a Duration"))
      refused(text, want)(json(text).duration())
  }

  test("a Str through JSON and through msgpack") {
    val text = "é😀\"\\\n\t\u0001 plain"
    val w = new JsonWriter
    w.str(text)
    assertEquals(new String(w.toByteArray, UTF_8), "\"é😀\\\"\\\\\\n\\t\\u0001 plain\"")
    assertEquals(new JsonReader(w.toByteArray).str(), text)
    assertEquals(json("\"\\u00e9\\ud83d\\ude00\\/\\b\\f\"").str(), "é😀/\b\f")
    // half of a surrogate pair with no other half is U+FFFD
    assertEquals(json("\"\\ud83dx\"").str(), "\ufffdx")
    refused("\\q", "is not an escape")(json("\"\\q\"").str())
    refused("\\u12", "four hex digits")(json("\"\\u12\"").str())
    refused("no close", "the text ends inside the string")(json("\"abc").str())
    val m = new Writer
    m.str(text)
    assertEquals(hex(m.toByteArray), hex(Array((0xa0 | text.getBytes(UTF_8).length).toByte) ++ text.getBytes(UTF_8)))
    assertEquals(new Reader(m.toByteArray).str(), text)
    val unpaired = new Writer
    unpaired.str("\ud83d")
    assertEquals(hex(unpaired.toByteArray), "a3efbfbd")
  }

  test("a Str whose bytes take a longer opening than its chars would") {
    for ((chars, opening) <- Seq(20 -> "d928", 31 -> "d93e", 200 -> "da0190", 40000 -> "db00013880")) {
      val text = "é" * chars
      val w = new Writer
      w.int(7)
      w.str(text)
      w.int(8)
      val bytes = w.toByteArray
      assert(hex(bytes).startsWith("07" + opening + "c3a9"), s"$chars chars")
      val r = new Reader(bytes)
      assertEquals(r.int(), 7L)
      assertEquals(r.str(), text)
      assertEquals(r.int(), 8L)
      r.done()
    }
  }

  test("a field's name is matched without regard to case, an escape in the name read") {
    val r = json("{\"OrderId\": 1, \"not\\u0065\": 2, \"other\": 3}")
    r.objectOpen()
    assert(r.nextKey(true))
    assert(r.keyIs(JsonReader.name("orderId")) && !r.keyIs(JsonReader.name("order")) && !r.keyIs(JsonReader.name("orderIdx")))
    assertEquals(r.keyText, "OrderId")
    assertEquals(r.int(), 1L)
    assert(r.nextKey(false))
    assert(r.keyIs(JsonReader.name("Note")))
    assertEquals(r.int(), 2L)
    assertEquals(r.key(false), "other")
    assertEquals(r.int(), 3L)
    assert(!r.nextKey(false))
    r.done()
  }

  test("a Timestamp's date and time are held to the calendar") {
    for ((text, want) <- Seq(
        "2024-02-29T00:00:00Z" -> "2024-02-29T00:00:00.000Z", "2000-02-29T23:59:59.5-23:59" -> "2000-03-01T23:58:59.500Z",
        "0001-01-01T00:00:00Z" -> "0001-01-01T00:00:00.000Z", "9999-12-31T23:59:59.999Z" -> "9999-12-31T23:59:59.999Z",
        "1970-01-01T00:00:00+00:00" -> "1970-01-01T00:00:00.000Z", " 2026-10-26T14:30:00Z " -> "2026-10-26T14:30:00.000Z")) {
      val t = Prims.parseTimestamp(text).getOrElse(fail(s"$text is not read"))
      assertEquals(Prims.timestampText(t), want, text)
      assertEquals(t, java.time.OffsetDateTime.parse(want).toInstant, s"$text against java.time")
    }
    for (text <- Seq("2023-02-29T00:00:00Z", "1900-02-29T00:00:00Z", "2026-04-31T00:00:00Z", "2026-00-10T00:00:00Z", "2026-10-26T24:00:00Z",
        "2026-10-26T14:60:00Z", "2026-10-26T14:30:60Z", "2026-10-26T14:30:00", "2026-10-26T14:30:00.Z", "2026-10-26T14:30:00+0200",
        "2026-10-26T14:30:00+24:00", "2026-10-26t14:30:00z", "26-10-26T14:30:00Z", "2026-10-26T14:30:00Zx"))
      assertEquals(Prims.parseTimestamp(text), None, text)
    // every day of four hundred years is written and read back
    var day = -200L * 366
    while (day < 200L * 366) {
      val t = java.time.Instant.ofEpochMilli(day * 86400000L + 43200123L)
      assertEquals(Prims.timestampText(t), java.time.format.DateTimeFormatter.ISO_INSTANT.format(t))
      assertEquals(Prims.parseTimestamp(Prims.timestampText(t)), Some(t))
      day += 1
    }
  }

  test("an Int in every msgpack width, and what is not an Int") {
    for ((i, want) <- Seq(0L -> "00", 127L -> "7f", -32L -> "e0", 128L -> "cc80", 255L -> "ccff", 256L -> "cd0100", 65536L -> "ce00010000",
        4294967296L -> "d30000000100000000", -33L -> "d0df", -129L -> "d1ff7f", -32769L -> "d2ffff7fff", Long.MinValue -> "d38000000000000000", Long.MaxValue -> "d37fffffffffffffff")) {
      val w = new Writer
      w.int(i)
      assertEquals(hex(w.toByteArray), want, i.toString)
      assertEquals(new Reader(w.toByteArray).int(), i)
    }
    assertEquals(new Reader(unhex("cf7fffffffffffffff")).int(), Long.MaxValue)
    refused("cf8000000000000000", "is past the largest Int")(new Reader(unhex("cf8000000000000000")).int())
    for ((text, want) <- Seq("0" -> 0L, "-0" -> 0L, "-17" -> -17L, "999999999999999999" -> 999999999999999999L, "1000000000000000000" -> 1000000000000000000L,
        "9223372036854775807" -> Long.MaxValue, "-9223372036854775808" -> Long.MinValue))
      assertEquals(json(text).int(), want, text)
    refused("1e3", "is not an Int")(json("1e3").int())
    refused("-", "is not an Int")(json("-").int())
    refused("1.5", "is not an Int")(json("1.5").int())
    refused("9223372036854775808", "is not an Int")(json("9223372036854775808").int())
  }

  test("what is and is not JSON") {
    for (text <- Seq("null", " [1, {\"a\": [true, false, null]}, \"x\\u00e9\", -0.5e+10] ", "{}", "[]", "{\"a\":{\"b\":[[]]}}", "0", "\"\""))
      assert(Prims.isJson(text), text)
    for (text <- Seq("", "[1,]", "{\"a\":1,}", "{a:1}", "01", "1.", "[1 2]", "\"a", "nul", "[1]]", "{\"a\"}", "\"\\x\"", "1 2", "-"))
      assert(!Prims.isJson(text), text)
    // nesting is not held on the thread's stack
    assert(Prims.isJson("[" * 100000 + "]" * 100000))
  }

  test("every Date from 0000-01-01 to 9999-12-31 is written as text and read back; the days either side are refused") {
    var days = Prims.MinDateDays
    while (days <= Prims.MaxDateDays) {
      val d = Prims.dateOfDays(days)
      assertEquals(Prims.parseDate(Prims.dateText(d)), d)
      days += 1
    }
    assertEquals(Prims.dateText(Prims.dateOfDays(Prims.MinDateDays)), "0000-01-01")
    assertEquals(Prims.dateText(Prims.dateOfDays(Prims.MaxDateDays)), "9999-12-31")
    refused("a day before 0000", "outside the years 0000 to 9999")(Prims.dateOfDays(Prims.MinDateDays - 1))
    refused("a day after 9999", "outside the years 0000 to 9999")(Prims.dateOfDays(Prims.MaxDateDays + 1))
    // a LocalDate a reader does not take is refused when it is written
    refused("the year 10000", "outside the years 0000 to 9999")(new Writer().date(java.time.LocalDate.of(10000, 1, 1)))
    refused("the year -1", "outside the years 0000 to 9999")(new JsonWriter().date(java.time.LocalDate.of(-1, 12, 31)))
  }

  test("a Timestamp is from 0000-01-01T00:00:00.000Z to 9999-12-31T23:59:59.999Z; a writer refuses one outside, naming the field") {
    import java.time.Instant
    assertEquals(Prims.timestampText(Instant.ofEpochMilli(Prims.MinTimestampMillis)), "0000-01-01T00:00:00.000Z")
    assertEquals(Prims.timestampText(Instant.ofEpochMilli(Prims.MaxTimestampMillis)), "9999-12-31T23:59:59.999Z")
    assertEquals(Prims.timestampText(Instant.ofEpochMilli(Prims.MaxTimestampMillis).plusNanos(999999)), "9999-12-31T23:59:59.999Z")
    for (t <- Seq(Instant.ofEpochMilli(Prims.MinTimestampMillis - 1), Instant.ofEpochMilli(Prims.MaxTimestampMillis + 1),
        Instant.ofEpochMilli(Prims.MinTimestampMillis).minusNanos(1), Instant.MIN, Instant.MAX)) {
      refused(s"$t in JSON", "outside the years 0000 to 9999")(Prims.timestampText(t))
      refused(s"$t in JSON", "outside the years 0000 to 9999")(new JsonWriter().timestamp(t))
      refused(s"$t in msgpack", "outside the years 0000 to 9999")(new Writer().timestamp(t))
    }
    // generated code writes each field in Encode.at, so the error says which field
    val tooLate = Instant.ofEpochMilli(Prims.MaxTimestampMillis + 1)
    refused("a Timestamp of the year 10000, as generated code writes one", "Order.placed: the Timestamp")(
      Encode.at("Order.placed")(new Writer().timestamp(tooLate)))
    // and so does a Schema
    val s = Schema.compile(Descriptor(root = Type.Named("Order"), types = Vector(Declared("Order", Shape.Record(Vector(Field("placed", Type.Timestamp)))))))
    refused("a Timestamp of the year 10000 in msgpack", "Order.placed")(s.encode(Record(Vector(tooLate))))
    refused("a Timestamp of the year 10000 in JSON", "Order.placed")(s.encodeJson(Record(Vector(tooLate))))
  }

  test("a Time is cut to the millisecond when it is written") {
    val t = java.time.LocalTime.of(14, 30, 0, 120999999)
    val w = new Writer; w.time(t)
    assertEquals(hex(w.toByteArray), "ce031c82b8")
    assertEquals(Prims.timeText(t), "14:30:00.120")
  }

  test("a Money is made only with a currency of three upper-case letters, and its text keeps the amount's scale") {
    refused("usd", "is not three upper-case letters")(Money(new java.math.BigDecimal("12.50"), "usd"))
    refused("no currency", "is not three upper-case letters")(Money(new java.math.BigDecimal("12.50"), ""))
    for ((text, want) <- Seq("12.50 USD" -> "12.50 USD", "1e3 JPY" -> "1E+3 JPY", "-0.0000001 EUR" -> "-1E-7 EUR", "1250E-2 USD" -> "12.50 USD"))
      assertEquals(Prims.parseMoney(text).toString, want)
  }
}
