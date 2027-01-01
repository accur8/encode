package io.accur8.encode;

import static io.accur8.encode.Testing.*;
import static org.junit.jupiter.api.Assertions.*;

import io.accur8.encode.Descriptor.Declared;
import io.accur8.encode.Descriptor.Field;
import io.accur8.encode.Descriptor.RecordShape;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** Runs every vector of ../vectors through the Schema of the vector's descriptor (vectors/README.md). */
class VectorsTest {

  // A vector file is a list of groups: one type, values of the type in both forms, and inputs a reader refuses. The
  // file is itself read by this library, by the Schema of this descriptor.
  private static final Schema FILE = Schema.compile(new Descriptor(
      List.of(
          new Declared("Group", new RecordShape(
              new Field("about", Type.STR), new Field("descriptor", Type.JSON), new Field("text", Type.STR, "\"\""),
              new Field("hash", Type.STR, "\"\""), new Field("values", new Type.List(new Type.Named("Held")), "[]"),
              new Field("refused", new Type.List(new Type.Named("Refused")), "[]"),
              // refusedDescriptor: compiling the descriptor is refused with this error, and the group has nothing else
              new Field("refusedDescriptor", Type.nullable(Type.STR)),
              new Field("deep", new Type.List(new Type.Named("Deep")), "[]"))),
          new Declared("Deep", new RecordShape(
              new Field("about", Type.STR), new Field("json", PARTS), new Field("msgpack", PARTS), new Field("reads", PARTS),
              new Field("refused", Type.nullable(Type.STR)))),
          PART, PARTS_LIST,
          new Declared("Held", new RecordShape(
              new Field("json", Type.JSON), new Field("msgpack", Type.STR), new Field("reads", new Type.List(Type.JSON), "[]"))),
          new Declared("Refused", new RecordShape(
              new Field("json", Type.JSON, "null"), new Field("msgpack", Type.nullable(Type.STR)), new Field("at", Type.STR),
              // text: a text for the JSON reader that is not JSON, in place of json
              new Field("text", Type.nullable(Type.STR))))),
      new Type.List(new Type.Named("Group"))));

  @TestFactory
  Stream<DynamicTest> vectors() {
    var files = vectorFiles("vectors");
    assertFalse(files.isEmpty());
    return files.stream().flatMap(file -> records(FILE.decodeJson(bytesOf(file))).stream()
        .map(group -> DynamicTest.dynamicTest(file.getFileName() + ": " + group.get(0), () -> run(group))));
  }

  private static void run(List<Object> group) {
    String descriptorText = compact(jsonText(group.get(1)));
    Descriptor d = DescriptorMessage.readJson(utf8(descriptorText));
    assertEquals(descriptorText, text(DescriptorMessage.json(d)), "the descriptor written back");
    assertEquals(d, DescriptorMessage.read(DescriptorMessage.msgpack(d)), "the descriptor through msgpack");
    if (group.get(6) instanceof String refusal) {
      refused("the descriptor", refusal, () -> Schema.compile(d));
      return;
    }
    Schema s = Schema.compile(d);
    assertEquals(group.get(2), s.canonicalText());
    assertEquals(group.get(3), s.hashHex());
    for (var held : records(group.get(4))) {
      String want = compact(jsonText(held.get(0)));
      byte[] packed = s.encode(s.decodeJson(utf8(want)));
      assertEquals(held.get(1), hex(packed), want + ": msgpack");
      assertEquals(want, text(s.encodeJson(s.decode(packed))), want + ": JSON");
      for (Object other : (List<?>) held.get(2))
        assertEquals(hex(packed), hex(s.encode(s.decodeJson(utf8(jsonText(other))))), want + " read from " + jsonText(other));
      // A message cut short is refused, never read past its end.
      for (int n = 0; n < packed.length; n++) {
        byte[] cut = java.util.Arrays.copyOf(packed, n);
        assertThrows(EncodeException.class, () -> s.decode(cut), want + " cut to " + n);
      }
    }
    for (var refused : records(group.get(5))) {
      String at = (String) refused.get(2);
      Object packed = refused.get(1);
      String input = packed != null ? (String) packed : refused.get(3) instanceof String text ? text : jsonText(refused.get(0));
      String error = assertThrows(EncodeException.class,
          () -> { if (packed != null) s.decode(unhex(input)); else s.decodeJson(utf8(input)); }, input).getMessage();
      assertTrue(error.startsWith(at), input + ": " + error + "; want an error at \"" + at + "\"");
    }
    for (var deep : records(group.get(7))) deep(s, deep);
  }

  /** A message that nests deep, or is wide: refused, or read from each form given and written in each. */
  private static void deep(Schema s, List<Object> d) {
    String about = (String) d.get(0);
    String json = d.get(1) == null ? null : repeated(d.get(1));
    String msgpack = d.get(2) == null ? null : repeated(d.get(2));
    if (d.get(4) instanceof String refusal) {
      refusedEnding(about, refusal, () -> { if (json != null) s.decodeJson(utf8(json)); else s.decode(unhex(msgpack)); });
      return;
    }
    var values = new java.util.ArrayList<Object>();
    if (json != null) values.add(s.decodeJson(utf8(json)));
    if (d.get(3) != null) values.add(s.decodeJson(utf8(repeated(d.get(3)))));
    if (msgpack != null) values.add(s.decode(unhex(msgpack)));
    for (Object v : values) {
      if (json != null) assertTrue(json.equals(text(s.encodeJson(v))), about + ": written in JSON otherwise");
      if (msgpack != null) assertTrue(msgpack.equals(hex(s.encode(v))), about + ": written in msgpack otherwise");
    }
  }

  @Test
  void theTypeDescriptorDescribesItselfWithTheHashTheGoLibraryHas() {
    assertEquals("96a06d54246e809b7364e7f1f2cdc4c7180e5d51eb901177e5f1ebe1c81eb4d7", DescriptorMessage.SCHEMA.hashHex());
    Descriptor d = DescriptorMessage.OF_DESCRIPTOR;
    assertEquals(d, DescriptorMessage.readJson(DescriptorMessage.json(d)));
    assertEquals(d, DescriptorMessage.read(DescriptorMessage.msgpack(d)));
  }
}
