package io.accur8.encode;

import static io.accur8.encode.Testing.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * A Codec's descriptor, and a codec in the shape generated code is to have (Orders), held to the Schema of the same
 * descriptor.
 */
class CodecTest {
  private static final String DESCRIPTOR = text(DescriptorMessage.json(DescriptorMessage.OF_DESCRIPTOR));
  private static final String HASH = DescriptorMessage.SCHEMA.hashHex();

  private static Codec<Object> codec(String schema, String descriptor) {
    return new Codec<>("Descriptor", schema, (w, m) -> {}, r -> null, (w, m) -> {}, r -> null, "{}", descriptor);
  }

  @Test
  void aCodecsDescriptorCompilesOnlyToTheCodecsHash() {
    assertEquals(HASH, codec(HASH, DESCRIPTOR).compileDescriptor().hashHex());
    assertEquals(HASH, hex(codec(HASH, DESCRIPTOR).schemaBytes()));
    String other = "00".repeat(32);
    refused("another hash", "the descriptor has the schema hash " + HASH + ", not " + other, () -> codec(other, DESCRIPTOR).compileDescriptor());
    refused("no descriptor", "Descriptor: the codec has no descriptor", () -> codec(HASH, "").compileDescriptor());
    refusedWith("not a descriptor", "the descriptor: ", () -> codec(HASH, "{\"types\":[]}").compileDescriptor());
  }

  private static final Orders.Order ORDER =
      new Orders.Order("A1", Optional.empty(), 7, new Orders.Outcome.Failed("late", 3), List.of(new Orders.Outcome.Ok()), true);

  @Test
  void aCodecOfGeneratedShapeWritesWhatTheSchemaWrites() {
    var codec = Orders.Order.CODEC;
    Schema s = codec.compileDescriptor();
    String json = """
        {"id":"A1","note":null,"qty":7,"outcome":{"case":"Failed","reason":"late","code":3},"past":["Ok"],"default":true}""";
    assertEquals(json, text(codec.encodeJson(ORDER)));
    assertEquals(hex(s.encode(s.decodeJson(utf8(json)))), hex(codec.encode(ORDER)));
    assertEquals(ORDER, codec.decode(codec.encode(ORDER)));
    assertEquals(ORDER, codec.decodeJson(json));
    assertEquals(ORDER, codec.decodeJson("{\"QTY\":7,\"uid\":\"A1\",\"outcome\":{\"status\":3,\"case\":\"failed\",\"reason\":\"late\"},\"past\":[\"ok\"],\"default\":true}"));
  }

  @Test
  void aCodecOfGeneratedShapeRefusesWithTheSchemasWords() {
    var codec = Orders.Order.CODEC;
    Schema s = codec.compileDescriptor();
    String rest = ",\"outcome\":\"Ok\",\"past\":[],\"default\":true}";
    for (String text : List.of(
        "5", "{", "{\"id\":\"A\",\"id\":\"B\"" + rest, "{\"id\":\"A\",\"uid\":\"B\"" + rest, "{\"id\":5" + rest, "{\"id\":\"A\",\"other\":1" + rest,
        "{\"note\":null" + rest, "{\"id\":\"A\",\"qty\":1.5" + rest, "{\"id\":\"A\",\"outcome\":\"Failed\"}", "{\"id\":\"A\",\"outcome\":\"No\"}",
        "{\"id\":\"A\",\"outcome\":{\"case\":\"Failed\",\"reason\":\"r\"}}", "{\"id\":\"A\",\"outcome\":{\"case\":\"Failed\",\"code\":\"x\"}}",
        "{\"id\":\"A\"" + rest + " x"))
      if (!text.endsWith(" x")) refused(text, assertThrows(EncodeException.class, () -> s.decodeJson(utf8(text))).getMessage(), () -> codec.decodeJson(text));
      else refusedWith(text, "Order: 1 bytes follow", () -> codec.decodeJson(text));
    byte[] whole = codec.encode(ORDER);
    for (int n = 0; n < whole.length; n++) {
      byte[] cut = java.util.Arrays.copyOf(whole, n);
      String want = assertThrows(EncodeException.class, () -> s.decode(cut)).getMessage();
      refused("cut to " + n, want, () -> codec.decode(cut));
    }
  }
}
