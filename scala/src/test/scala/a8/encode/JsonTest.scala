package a8.encode

import java.nio.charset.StandardCharsets.UTF_8

/** The JSON writer and reader at the level a codec drives them: the cases of the Go library's json_test.go, held
  * here to the same text and errors.
  */
class JsonTest extends munit.FunSuite {

  private def reader(text: String, passUnknown: Boolean = false): JsonReader = new JsonReader(text.getBytes(UTF_8), passUnknown)

  private def written(write: JsonWriter => Unit): String = { val w = new JsonWriter; write(w); new String(w.toByteArray, UTF_8) }

  private def refused(text: String, want: String)(read: => Any): Unit =
    try { read; fail(s"$text was read; want the error \"$want\"") }
    catch { case e: EncodeException => assertEquals(e.getMessage, want, text) }

  test("what the writer writes reads back as the string written; a lone surrogate is written as U+FFFD") {
    val all = (0 until 0x80).map(_.toChar).mkString
    for (s <- Seq("", "plain", all, "é ☃ 😀", "a b", "back\\slash \"quoted\"")) {
      val text = written(_.str(s))
      assertEquals(Prims.jsonEnd(text.getBytes(UTF_8), 0, text.getBytes(UTF_8).length), text.getBytes(UTF_8).length, s"$s: $text is JSON")
      val r = reader(text)
      assertEquals(r.str(), s)
      r.done()
    }
    assertEquals(written(_.str("a\ud800b\udc00")), "\"a�b�\"")
  }

  test("the forms of an object's keys and of a union's member") {
    val text = written { w =>
      w.raw('{')
      w.field(true, JsonWriter.member("bytes")); w.bytes(Array[Byte](0, -1))
      w.field(false, JsonWriter.member("-7")); w.int(Long.MinValue)
      w.field(false, JsonWriter.member("null")); w.nul()
      w.field(false, JsonWriter.member("bool")); w.bool(true)
      w.field(false, JsonWriter.member("tag")); w.tag("Int"); w.int(5); w.raw('}')
      w.raw('}')
    }
    assertEquals(text, """{"bytes":"AP8=","-7":-9223372036854775808,"null":null,"bool":true,"tag":{"Int":5}}""")
  }

  test("each kind of value reads from the text, with space between") {
    val r = reader(""" [ 9007199254740993 , -9223372036854775808, "a\n\"é😀\/" ,"AP8=", true,false , null, {"skipped": [1, {"a": "}]"}], "b": null} ] """)
    r.arrayOpen()
    var first = true
    def next(): Unit = { assert(r.arrayMore(first), "the array should have another value"); first = false }
    next()
    // one past what a float holds exactly: an Int is read from the digits
    assertEquals(r.int(), 9007199254740993L)
    next(); assertEquals(r.int(), Long.MinValue)
    next(); assertEquals(r.str(), "a\n\"é😀/")
    next(); assertEquals(r.bytes().toSeq, Seq[Byte](0, -1))
    next(); assertEquals(r.bool(), true)
    next(); assertEquals(r.bool(), false)
    next(); assert(r.nul(), "a null is next")
    next(); r.skip()
    assert(!r.arrayMore(first), "the array should end")
    r.done()
  }

  test("a record's names come in lower case") {
    val r = reader("""{"JobUid": 1, "naMe": 2}""")
    r.objectOpen()
    var first = true
    for (want <- Seq("jobuid", "name")) {
      assertEquals(r.key(first), want)
      first = false
      r.int()
    }
    assertEquals(r.key(first), null)
  }

  test("a Map is a list of [key, value] pairs, written and read") {
    val text = written { w =>
      w.raw('['); w.raw('['); w.str("a"); w.raw(','); w.int(1); w.raw(']')
      w.raw(','); w.raw('['); w.int(-7); w.raw(','); w.int(2); w.raw(']'); w.raw(']')
    }
    assertEquals(text, """[["a",1],[-7,2]]""")
    val r = reader(""" [ ["a", 1] , ["b", 2] ] """)
    r.mapOpen()
    var first = true
    for (want <- Seq("a", "b")) {
      assert(r.mapMore(first), "a pair should be next")
      first = false
      assertEquals(r.str(), want)
      r.pairValue()
      r.int()
      r.pairEnd()
    }
    assert(!r.mapMore(first), "the Map should end")
    r.done()
    for ((text, want) <- Seq(
        """{"a": 1}""" -> "expected a Map, which is a list of [key, value] pairs and found an object at byte 0",
        """["a", 1]""" -> "expected a [key, value] pair and found a string at byte 1",
        """[["a"]]""" -> "expected a comma and the pair's value and found ']' at byte 5",
        """[["a",1,2]]""" -> "expected the end of the pair: a key and a value and found ',' at byte 7")) {
      refused(text, want) {
        val r = reader(text)
        r.mapOpen(); r.mapMore(true); r.str(); r.pairValue(); r.int(); r.pairEnd()
      }
    }
  }

  test("an enum's case with fields is {\"case\": name, ...fields}, the member \"case\" anywhere in the object") {
    val names = IndexedSeq("Failed", "Ok")
    val text = written { w =>
      w.caseFields("Failed")
      val at = w.buf.length
      w.raw('{'); w.field(true, JsonWriter.member("reason")); w.str("r"); w.raw('}')
      w.caseEnd(at)
    }
    assertEquals(text, """{"case":"Failed","reason":"r"}""")
    for (text <- Seq("""{"reason": {"case": "Ok"}, "CASE": "failed"}""", """{"case": "Failed", "reason": "r"}""")) {
      val r = reader(text)
      assertEquals(r.caseTag(names, "Outcome"), -1, text) // -1 - the index: the reader is left at the object
      r.skip() // the fields are next: the object, whole
      r.done()
    }
    val bare = reader("\"ok\"")
    assertEquals(bare.caseTag(names, "Outcome"), 1)
    bare.done()
    val noFields = reader("""{"case": "Ok"}""")
    assertEquals(noFields.caseTag(names, "Outcome"), -2)
    noFields.skip()
    noFields.done()
    for ((text, want) <- Seq(
        """{"reason": "r"}""" -> """Outcome: the object at byte 0 has no member "case", which names a case of Outcome (Failed, Ok)""",
        "{}" -> """Outcome: the object at byte 0 has no member "case", which names a case of Outcome (Failed, Ok)""",
        """{"case": "No"}""" -> """Outcome: "No" is not a case of Outcome (Failed, Ok)""",
        """{"Failed": {}}""" -> """Outcome: the object at byte 0 has no member "case", which names a case of Outcome (Failed, Ok)""",
        """{"case": 0}""" -> "Outcome: expected a case by name and found a number at byte 9",
        "[0, {}]" -> "Outcome: expected a case by name and found an array at byte 0",
        "1" -> "Outcome: expected a case by name and found a number at byte 0"))
      refused(text, want)(reader(text).caseTag(names, "Outcome"))
  }

  test("the error names what was wanted, what the text has, and where") {
    for ((text, want) <- Seq(
        "1.5" -> "the number 1.5 at byte 0 is not an Int",
        "1e3" -> "the number 1e3 at byte 0 is not an Int",
        "007" -> "the number 007 at byte 0 is not an Int",
        "-07" -> "the number -07 at byte 0 is not an Int",
        "00" -> "the number 00 at byte 0 is not an Int",
        "+5" -> "the number +5 at byte 0 is not an Int",
        "9223372036854775808" -> "the number 9223372036854775808 at byte 0 is not an Int",
        "\"1\"" -> "expected a number and found a string at byte 0",
        "" -> "expected a number and found the end of the text at byte 0"))
      refused(text, want)(reader(text).int())
    for ((text, want) <- Seq(
        "5" -> "expected a string and found a number at byte 0",
        "\"abc" -> "the text ends inside the string at byte 0",
        "\"a\\qb\"" -> "\\q is not an escape, in the string at byte 0",
        "\"a\\u12\"" -> "a \\u that four hex digits do not follow, in the string at byte 0",
        "\"a\tb\"" -> "a control character inside the string at byte 0"))
      refused(text, want)(reader(text).str())
    // what follows the colon is java.util.Base64's own word for what is wrong
    try { reader("\"not base64!\"").bytes(); fail("text that is not base64 was read") }
    catch { case e: EncodeException => assert(e.getMessage.startsWith("the string at byte 0 is not base64: "), e.getMessage) }
    refused(" 2]", "expected a comma or ] and found a number at byte 1")(reader(" 2]").arrayMore(false))
    for ((text, want) <- Seq(
        "]" -> "expected a value and found ']' at byte 0",
        """{"a": [1, 2}""" -> "expected a value and found the end of the text at byte 12",
        "[1, 2" -> "expected a value and found the end of the text at byte 5",
        "nul" -> "expected a value and found null at byte 0"))
      refused(text, want)(reader(text).skip())
    refused("{} x", "1 bytes follow the end of the message, from byte 3") { val r = reader("{} x"); r.skip(); r.done() }
  }

  test("a name a record does not have is refused as the text has the name, or read past") {
    def read(pass: Boolean): Unit = {
      val r = reader("""{"Text_Body": [1, {"a": 2}]}""", pass)
      r.objectOpen()
      assert(r.nextKey(true))
      r.unknown("SendRequest", "to, textBody")
      assert(!r.nextKey(false), "the object should end")
      r.done()
    }
    refused("Text_Body", "SendRequest: the text has the member \"Text_Body\", and SendRequest has no field of that name: the fields of SendRequest are to, textBody")(read(false))
    read(true)
  }
}
