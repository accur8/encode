package io.accur8.encode;

import static io.accur8.encode.Testing.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * The JSON writer and reader at the level a codec drives them: the cases of the Go library's json_test.go, held here to
 * the same text and errors.
 */
class JsonTest {

  @Test
  void whatTheWriterWritesReadsBackAndALoneSurrogateIsWrittenAsFffd() {
    String all = IntStream.range(0, 0x80).mapToObj(Character::toString).collect(Collectors.joining());
    for (String s : List.of("", "plain", all, "é ☃ 😀", "a\u2028b", "back\\slash \"quoted\"")) {
      String text = written(w -> w.str(s));
      assertEquals(utf8(text).length, Prims.jsonEnd(utf8(text), 0, utf8(text).length), text + " is JSON");
      var r = json(text);
      assertEquals(s, r.str());
      r.done();
    }
    assertEquals("\"a\ufffdb\ufffd\"", written(w -> w.str("a\ud800b\udc00")));
  }

  @Test
  void theFormsOfAnObjectsKeysAndOfAUnionsMember() {
    assertEquals("""
        {"bytes":"AP8=","-7":-9223372036854775808,"null":null,"bool":true,"tag":{"Int":5}}""", written(w -> {
      w.raw('{');
      w.field(true, JsonWriter.member("bytes"));
      w.bytes(new byte[] {0, -1});
      w.field(false, JsonWriter.member("-7"));
      w.integer(Long.MIN_VALUE);
      w.field(false, JsonWriter.member("null"));
      w.nul();
      w.field(false, JsonWriter.member("bool"));
      w.bool(true);
      w.field(false, JsonWriter.member("tag"));
      w.tag("Int");
      w.integer(5);
      w.raw('}');
      w.raw('}');
    }));
  }

  @Test
  void eachKindOfValueReadsWithSpaceBetween() {
    var r = json("""
         [ 9007199254740993 , -9223372036854775808, "a\\n\\"\\u00e9\\ud83d\\ude00\\/" ,"AP8=", true,false , null, {"skipped": [1, {"a": "}]"}], "b": null} ]\s""");
    r.arrayOpen();
    assertTrue(r.arrayMore(true));
    assertEquals(9007199254740993L, r.integer()); // one past what a float holds exactly
    assertTrue(r.arrayMore(false));
    assertEquals(Long.MIN_VALUE, r.integer());
    assertTrue(r.arrayMore(false));
    assertEquals("a\n\"é😀/", r.str());
    assertTrue(r.arrayMore(false));
    assertArrayEquals(new byte[] {0, -1}, r.bytes());
    assertTrue(r.arrayMore(false));
    assertTrue(r.bool());
    assertTrue(r.arrayMore(false));
    assertFalse(r.bool());
    assertTrue(r.arrayMore(false));
    assertTrue(r.nul());
    assertTrue(r.arrayMore(false));
    r.skip();
    assertFalse(r.arrayMore(false));
    r.done();
  }

  @Test
  void aRecordsNamesAreMatchedWithoutRegardToCase() {
    var r = json("{\"JobUid\": 1, \"na\\u004de\": 2}");
    r.objectOpen();
    assertTrue(r.nextKey(true));
    assertTrue(r.keyIs(JsonReader.name("jobUid")));
    assertFalse(r.keyIs(JsonReader.name("jobUids")));
    r.integer();
    assertEquals("name", r.key(false));
    assertTrue(r.keyIs(JsonReader.name("Name")), "a name written with an escape");
    r.integer();
    assertFalse(r.nextKey(false));
  }

  @Test
  void aMapIsAListOfPairs() {
    var r = json(" [ [\"a\", 1] , [\"b\", 2] ] ");
    r.mapOpen();
    boolean first = true;
    for (String want : List.of("a", "b")) {
      assertTrue(r.mapMore(first));
      first = false;
      assertEquals(want, r.str());
      r.pairValue();
      r.integer();
      r.pairEnd();
    }
    assertFalse(r.mapMore(false));
    r.done();
    Map.of(
        "{\"a\": 1}", "expected a Map, which is a list of [key, value] pairs and found an object at byte 0",
        "[\"a\", 1]", "expected a [key, value] pair and found a string at byte 1",
        "[[\"a\"]]", "expected a comma and the pair's value and found ']' at byte 5",
        "[[\"a\",1,2]]", "expected the end of the pair: a key and a value and found ',' at byte 7").forEach((text, want) ->
            refused(text, want, () -> {
              var m = json(text);
              m.mapOpen();
              m.mapMore(true);
              m.str();
              m.pairValue();
              m.integer();
              m.pairEnd();
            }));
  }

  @Test
  void anEnumsCaseWithFieldsHasTheMemberCaseAnywhere() {
    var names = List.of("Failed", "Ok");
    assertEquals("{\"case\":\"Failed\",\"reason\":\"r\"}", written(w -> {
      w.caseFields("Failed");
      int at = w.buf().length();
      w.raw('{');
      w.field(true, JsonWriter.member("reason"));
      w.str("r");
      w.raw('}');
      w.caseEnd(at);
    }));
    for (String text : List.of("{\"reason\": {\"case\": \"Ok\"}, \"CASE\": \"failed\"}", "{\"case\": \"Failed\", \"reason\": \"r\"}")) {
      var r = json(text);
      assertEquals(-1, r.caseTag(names, "Outcome"), text); // -1 - the index: the reader is left at the object
      r.skip();
      r.done();
    }
    var bare = json("\"ok\"");
    assertEquals(1, bare.caseTag(names, "Outcome"));
    bare.done();
    var noFields = json("{\"case\": \"Ok\"}");
    assertEquals(-2, noFields.caseTag(names, "Outcome"));
    noFields.skip();
    noFields.done();
    String none = "Outcome: the object at byte 0 has no member \"case\", which names a case of Outcome (Failed, Ok)";
    Map.of(
        "{\"reason\": \"r\"}", none,
        "{}", none,
        "{\"Failed\": {}}", none,
        "{\"case\": \"No\"}", "Outcome: \"No\" is not a case of Outcome (Failed, Ok)",
        "{\"case\": 0}", "Outcome: expected a case by name and found a number at byte 9",
        "[0, {}]", "Outcome: expected a case by name and found an array at byte 0",
        "1", "Outcome: expected a case by name and found a number at byte 0").forEach((text, want) ->
            refused(text, want, () -> json(text).caseTag(names, "Outcome")));
  }

  @Test
  void theErrorNamesWhatWasWantedWhatTheTextHasAndWhere() {
    Map.of(
        "1.5", "the number 1.5 at byte 0 is not an Int",
        "1e3", "the number 1e3 at byte 0 is not an Int",
        "007", "the number 007 at byte 0 is not an Int",
        "-07", "the number -07 at byte 0 is not an Int",
        "00", "the number 00 at byte 0 is not an Int",
        "+5", "the number +5 at byte 0 is not an Int",
        "9223372036854775808", "the number 9223372036854775808 at byte 0 is not an Int",
        "\"1\"", "expected a number and found a string at byte 0",
        "", "expected a number and found the end of the text at byte 0").forEach((text, want) -> refused(text, want, () -> json(text).integer()));
    Map.of(
        "5", "expected a string and found a number at byte 0",
        "\"abc", "the text ends inside the string at byte 0",
        "\"abc\\", "the text ends inside the string at byte 0",
        "\"a\\qb\"", "\\q is not an escape, in the string at byte 0",
        "\"a\\u12\"", "a \\u that four hex digits do not follow, in the string at byte 0",
        "\"a\tb\"", "a control character inside the string at byte 0").forEach((text, want) -> refused(text, want, () -> json(text).str()));
    refused("a member's name", "Pet: \\e is not an escape, in the string at byte 1", () -> json("{\"D\\eg\" 1}").tag(List.of("Dog"), "Pet"));
    refused("a case's name", "Pet: \\e is not an escape, in the string at byte 1", () -> json("{\"ca\\e\" 1}").caseTag(List.of("Dog"), "Pet"));
    refusedWith("not base64", "the string at byte 0 is not base64: ", () -> json("\"not base64!\"").bytes());
    refused(" 2]", "expected a comma or ] and found a number at byte 1", () -> json(" 2]").arrayMore(false));
    Map.of(
        "]", "expected a value and found ']' at byte 0",
        "{\"a\": [1, 2}", "expected a value and found the end of the text at byte 12",
        "[1, 2", "expected a value and found the end of the text at byte 5",
        "nul", "expected a value and found null at byte 0").forEach((text, want) -> refused(text, want, () -> json(text).skip()));
    refused("{} x", "1 bytes follow the end of the message, from byte 3", () -> {
      var r = json("{} x");
      r.skip();
      r.done();
    });
  }

  @Test
  void aNameARecordDoesNotHaveIsRefusedOrReadPast() {
    String text = "{\"Text_Body\": [1, {\"a\": 2}]}";
    refused(text, "SendRequest: the text has the member \"Text_Body\", and SendRequest has no field of that name: the fields of SendRequest are to, textBody",
        () -> readUnknown(new JsonReader(utf8(text))));
    readUnknown(new JsonReader(utf8(text), true));
  }

  private static void readUnknown(JsonReader r) {
    r.objectOpen();
    assertTrue(r.nextKey(true));
    r.unknown("SendRequest", "to, textBody");
    assertFalse(r.nextKey(false));
    r.done();
  }
}
