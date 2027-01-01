package io.accur8.encode;

import static io.accur8.encode.Testing.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** How deep a message may nest (../spec/README.md, sections 3, 4 and 11): what a reader counts, and the setting. */
class DepthTest {
  private static final List<String> NAMES = List.of("Ok", "Held");

  private static String tooDeep(int limit, int at) {
    return "the message nests deeper than the limit of " + limit + " levels at byte " + at;
  }

  private static JsonReader json(String text, int limit) {
    return new JsonReader(utf8(text), false, limit);
  }

  /** After each kind of value the count of what is open is what the wire says: the next array's depth is right. */
  @Test
  void everyReadIsCounted() {
    Map<String, Consumer<Reader>> reads = new LinkedHashMap<>();
    reads.put("c0", r -> assertTrue(r.nil()));
    reads.put("c3", Reader::bool);
    reads.put("05", Reader::integer);
    reads.put("ff", Reader::integer);
    reads.put("cd0102", Reader::integer);
    reads.put("d3ffffffffffffff00", Reader::integer);
    reads.put("a178", Reader::str);
    reads.put("c40109", Reader::bytes);
    reads.put("06", Reader::timestamp);
    reads.put("07", Reader::duration);
    reads.put("08", Reader::date);
    reads.put("09", Reader::time);
    reads.put("a25b5d", Reader::json);
    reads.put("920502", Reader::num);
    reads.put("92c40900ffffffffffffffff02", Reader::num);
    reads.put("930502a3555344", Reader::money);
    reads.put("90", Reader::arrayLen);
    reads.put("80", Reader::mapLen);
    reads.put("dc0000", r -> r.record(0, "R"));
    reads.put("9203c0", r -> { r.tagged(); r.nil(); });
    reads.put("81a161930102c3", r -> { r.mapLen(); r.str(); r.skip(); });
    reads.put("c4020909", Reader::skip);
    reads.put("82a161930102c3a16281a16301", Reader::skip);
    reads.put("91919190", Reader::skip);
    reads.forEach((wire, read) -> {
      // [value, [value], value], [[]]: the last value ends the array, and what opens after is at the first level.
      var r = new Reader(unhex("93" + wire + "91" + wire + wire + "9190"), 8);
      r.arrayLen();
      assertEquals(1, r.depth(), wire);
      read.accept(r);
      // a read of another kind fails and is not counted
      assertThrows(EncodeException.class, r::str, wire);
      assertThrows(EncodeException.class, r::mapLen, wire);
      assertFalse(r.nil());
      r.arrayLen();
      assertEquals(2, r.depth(), wire);
      read.accept(r);
      read.accept(r);
      r.arrayLen();
      assertEquals(1, r.depth(), wire);
      r.arrayLen();
      r.done();
    });
  }

  @Test
  void anOpeningPastTheLimitIsRefusedAtItsByteAndNotRead() {
    Map<String, Consumer<Reader>> reads = Map.of(
        "9100", Reader::arrayLen, "90", Reader::arrayLen, "dc000100", Reader::skip, "810000", Reader::mapLen, "920000", Reader::tagged,
        "92c0c0", r -> r.record(2, "R"), "920001", Reader::num, "930000a3555344", Reader::money);
    reads.forEach((wire, read) -> {
      var at = new Reader(unhex("91".repeat(19) + wire), 20);
      for (int k = 0; k < 19; k++) at.arrayLen();
      read.accept(at);
      var past = new Reader(unhex("91".repeat(20) + wire), 20);
      for (int k = 0; k < 20; k++) past.arrayLen();
      refused(wire, (wire.equals("92c0c0") ? "R: " : "") + tooDeep(20, 20), () -> read.accept(past));
      assertEquals(20, past.i, wire);
    });
  }

  @Test
  void anOpeningInJsonPastTheLimitIsRefusedAtItsByte() {
    Map<String, Consumer<JsonReader>> reads = Map.of(
        "[]", JsonReader::arrayOpen, "[ ]", JsonReader::mapOpen, "{}", JsonReader::objectOpen, "{\"Ok\":1}", r -> r.tag(NAMES, "U"),
        "{\"case\":\"Ok\"}", r -> r.caseTag(NAMES, "E"), "{\"a\":1}", JsonReader::skip);
    reads.forEach((text, read) -> {
      var at = json("[[ " + text, 3);
      at.arrayOpen();
      at.arrayOpen();
      read.accept(at);
      var past = json("[[[ " + text, 3);
      for (int k = 0; k < 3; k++) past.arrayOpen();
      String place = text.contains("Ok") ? text.contains("case") ? "E: " : "U: " : "";
      refused(text, place + tooDeep(3, 4), () -> read.accept(past));
    });
  }

  @Test
  void aPairOfAMapIsALevelAndAJsonHasNone() {
    var r = json("[[1,[[[[]]]]],[2,0]] [[[]]]", 2);
    r.mapOpen();
    for (boolean first = true; r.mapMore(first); first = false) {
      r.integer();
      r.pairValue();
      r.json();
      r.pairEnd();
    }
    refused("three arrays after", tooDeep(2, 23), r::skip);
    var one = json("[[1,2]]", 1);
    one.mapOpen();
    refused("a pair", tooDeep(1, 1), () -> one.mapMore(true));
  }

  @Test
  void theWayToTheMemberCaseRefusesNoJsonAndTheObjectIsCountedOnce() {
    var r = json("{\"any\":[[[[]]]],\"case\":\"Held\"}", 1);
    assertEquals(-2, r.caseTag(NAMES, "E"));
    r.objectOpen();
    assertTrue(r.nextKey(true));
    r.json();
    assertTrue(r.nextKey(false));
    r.skip();
    assertFalse(r.nextKey(false));
    r.done();
    var none = json("{\"any\":[[]],\"case\":\"Ok\"}", 2);
    assertEquals(-1, none.caseTag(NAMES, "E"));
    refused("a case with no fields", tooDeep(2, 8), none::skip);
  }

  @Test
  void whatAReaderPassesOverIsCounted() {
    for (boolean deep : new boolean[] {false, true}) {
      var r = new JsonReader(utf8(deep ? "{\"later\":[[1],[[2]]]}" : "{\"later\":[[1],[2]]}"), true, 3);
      r.objectOpen();
      r.nextKey(true);
      if (deep) refused("four levels", "R: " + tooDeep(3, 15), () -> r.unknown("R", "a"));
      else r.unknown("R", "a");
    }
  }

  // --- the setting ---

  private static Codec<Object> codec(String fields) {
    String descriptor = "{\"types\":[{\"name\":\"Link\",\"is\":{\"case\":\"Record\",\"fields\":[" + fields
        + "{\"name\":\"next\",\"type\":{\"case\":\"Union\",\"members\":[{\"case\":\"Named\",\"name\":\"Link\"},\"Null\"]},\"default\":null,\"aliases\":null}]}}],"
        + "\"root\":{\"case\":\"Named\",\"name\":\"Link\"}}";
    Schema s = Schema.compile(DescriptorMessage.readJson(utf8(descriptor)));
    return new Codec<>("Link", s.hashHex(), (w, v) -> Values.write(s.root, w, v), r -> Values.read(s.root, r),
        (w, v) -> Values.writeJson(s.root, w, v), r -> Values.readJson(s.root, r), "", descriptor);
  }

  private static byte[] links(int n) {
    byte[] b = new byte[n + 1];
    Arrays.fill(b, (byte) 0x91);
    b[n] = (byte) 0xc0;
    return b;
  }

  @Test
  void aContextsSettingHoldsForWhatItReads() {
    var codec = codec("");
    var later = codec("{\"name\":\"added\",\"type\":\"Int\",\"default\":{\"value\":7},\"aliases\":null},");
    for (int limit : new int[] {1, 50, 300, MarshalConfig.MAX_DEPTH_LIMIT}) {
      var m = new MarshalContext(MarshalConfig.DEFAULT.withMaxDepth(limit));
      m.own(codec); // a descriptor is not held to the setting
      for (var reader : List.of(codec, later)) {
        m.decodeFrom(reader, codec.schema(), links(limit));
        refusedEnding(limit + " levels and one", tooDeep(limit, limit), () -> m.decodeFrom(reader, codec.schema(), links(limit + 1)));
      }
    }
  }

  @Test
  void aMessageInJsonAsDeepAsTheMaximumIsReadAndWritten() {
    Schema s = codec("").compileDescriptor();
    int max = MarshalConfig.MAX_DEPTH_LIMIT;
    String text = "{\"next\":".repeat(max) + "null" + "}".repeat(max);
    assertTrue(text.equals(text(s.encodeJson(s.decodeJson(utf8(text), false, max)))));
    refusedEnding("one level more", tooDeep(max, max * 8), () -> s.decodeJson(utf8("{\"next\":".repeat(max + 1) + "null" + "}".repeat(max + 1)), false, max));
  }

  /** 1 MB is a thread's default stack on Linux. */
  @Test
  void aMessageAsDeepAsTheDefaultIsReadTranscodedAndWrittenOnAStackOf1MB() throws InterruptedException {
    var failure = new Throwable[1];
    var t = new Thread(null, () -> {
      try {
        int limit = MarshalConfig.DEFAULT_MAX_DEPTH;
        var first = codec("");
        var later = codec("{\"name\":\"added\",\"type\":\"Int\",\"default\":{\"value\":7},\"aliases\":null},");
        var m = new MarshalContext();
        m.own(first);
        for (var reader : List.of(first, later)) {
          var read = (Decoded.Message<Object>) m.decodeFrom(reader, first.schema(), links(limit));
          reader.decodeJson(reader.encodeJson(read.value()));
          refusedEnding("one level more", tooDeep(limit, limit), () -> m.decodeFrom(reader, first.schema(), links(limit + 1)));
        }
      } catch (Throwable e) {
        failure[0] = e;
      }
    }, "small", 1 << 20);
    t.start();
    t.join();
    assertNull(failure[0], () -> String.valueOf(failure[0]));
  }

  @Test
  void aReaderWithNoContextTakesTheSharedContextsSetting() {
    var codec = codec("");
    var before = MarshalContext.SHARED.config();
    try {
      // not below what the tests that run beside this one read
      MarshalContext.SHARED.configure(before.withMaxDepth(300));
      codec.decode(links(300));
      refusedEnding("the codec", tooDeep(300, 300), () -> codec.decode(links(301)));
      refused("a reader", tooDeep(300, 300), () -> new Reader(links(301)).skip());
      refused("a JSON reader", tooDeep(300, 300), () -> new JsonReader(utf8("[".repeat(301))).skip());
    } finally {
      MarshalContext.SHARED.configure(before);
    }
    assertEquals(256, MarshalConfig.DEFAULT_MAX_DEPTH);
    refusedEnding("the default", tooDeep(256, 256), () -> codec.decode(links(257)));
  }

  @Test
  void aSettingPastTheMaximumOrBelowOneIsRefused() {
    for (int depth : new int[] {1001, Integer.MAX_VALUE, 0, -1}) {
      String error = assertThrows(IllegalArgumentException.class, () -> MarshalConfig.DEFAULT.withMaxDepth(depth)).getMessage();
      assertEquals("encode: the maxDepth " + depth + " is refused: a maxDepth is from 1 to 1000", error);
    }
  }
}
