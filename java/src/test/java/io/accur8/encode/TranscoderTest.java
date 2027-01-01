package io.accur8.encode;

import static io.accur8.encode.Testing.*;
import static org.junit.jupiter.api.Assertions.*;

import io.accur8.encode.Descriptor.Declared;
import io.accur8.encode.Descriptor.Field;
import io.accur8.encode.Descriptor.RecordShape;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Runs every vector of ../vectors/resolve (vectors/README.md): the writer's message written by the writer's Schema,
 * transcoded, read by the reader's Schema and written as JSON by the reader's; a pair or a message the vector refuses,
 * refused with the vector's words.
 */
class TranscoderTest {

  private static final Schema FILE = Schema.compile(new Descriptor(
      List.of(
          new Declared("Group", new RecordShape(
              new Field("about", Type.STR), new Field("writer", Type.JSON), new Field("reader", Type.JSON),
              new Field("refused", Type.STR, "\"\""), new Field("messages", new Type.List(new Type.Named("Message")), "[]"),
              new Field("refusedMessages", new Type.List(new Type.Named("RefusedMessage")), "[]"),
              new Field("deep", new Type.List(new Type.Named("Deep")), "[]"))),
          new Declared("Deep", new RecordShape(
              new Field("about", Type.STR), new Field("msgpack", PARTS), new Field("reader", PARTS), new Field("refused", Type.nullable(Type.STR)))),
          PART, PARTS_LIST,
          new Declared("Message", new RecordShape(
              new Field("writer", Type.JSON, "null"), new Field("writerMsgpack", Type.STR, "\"\""), new Field("reader", Type.JSON))),
          new Declared("RefusedMessage", new RecordShape(new Field("writer", Type.JSON), new Field("at", Type.STR)))),
      new Type.List(new Type.Named("Group"))));

  private static Schema schemaOf(Object json) {
    return Schema.compile(DescriptorMessage.readJson(utf8(jsonText(json))));
  }

  @TestFactory
  Stream<DynamicTest> vectors() {
    var files = vectorFiles("vectors/resolve");
    assertFalse(files.isEmpty());
    return files.stream().flatMap(file -> records(FILE.decodeJson(bytesOf(file))).stream()
        .map(group -> DynamicTest.dynamicTest(file.getFileName() + ": " + group.get(0), () -> run(group))));
  }

  private static void run(List<Object> group) {
    Schema writer = schemaOf(group.get(1));
    Schema reader = schemaOf(group.get(2));
    String refusal = (String) group.get(3);
    if (!refusal.isEmpty()) {
      refused("the pair", refusal, () -> new Transcoder(writer, reader));
      return;
    }
    var t = new Transcoder(writer, reader);
    for (var m : records(group.get(4))) {
      String msgpack = (String) m.get(1);
      byte[] packed = msgpack.isEmpty() ? writer.encode(writer.decodeJson(utf8(jsonText(m.get(0))))) : unhex(msgpack);
      assertEquals(compact(jsonText(m.get(2))), text(reader.encodeJson(reader.decode(t.transcode(packed)))));
      // A message cut short is refused, never read past its end.
      if (msgpack.isEmpty())
        for (int n = 0; n < packed.length; n++) {
          byte[] cut = Arrays.copyOf(packed, n);
          assertThrows(EncodeException.class, () -> t.transcode(cut));
        }
    }
    for (var m : records(group.get(5))) {
      byte[] packed = writer.encode(writer.decodeJson(utf8(jsonText(m.get(0)))));
      String error = assertThrows(EncodeException.class, () -> t.transcode(packed)).getMessage();
      assertTrue(error.startsWith((String) m.get(1)), error + "; want an error at " + m.get(1));
    }
    for (var d : records(group.get(6))) {
      String about = (String) d.get(0);
      byte[] packed = unhex(repeated(d.get(1)));
      if (d.get(3) instanceof String refused) {
        refusedEnding(about, refused, () -> t.transcode(packed));
        continue;
      }
      byte[] out = t.transcode(packed);
      assertTrue(repeated(d.get(2)).equals(hex(out)), about + ": rewritten otherwise");
      reader.decode(out);
    }
  }

  @Test
  void aMessageOfTwoSchemasOfOneHashIsAnsweredAsItIs() {
    Schema s = Schema.compile(DescriptorMessage.OF_DESCRIPTOR);
    byte[] msg = {1, 2, 3};
    assertSame(msg, new Transcoder(s, s).transcode(msg));
  }
}
