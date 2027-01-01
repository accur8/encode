package io.accur8.encode;

import static io.accur8.encode.Testing.*;
import static org.junit.jupiter.api.Assertions.*;

import io.accur8.encode.Descriptor.Case;
import io.accur8.encode.Descriptor.Declared;
import io.accur8.encode.Descriptor.EnumShape;
import io.accur8.encode.Descriptor.Field;
import io.accur8.encode.Descriptor.RecordShape;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** What a descriptor may cost (../spec/README.md, sections 8, 10 and 11): the vectors of ../vectors/limits, and the setting. */
class SchemaLimitsTest {
  private static final int DEFAULT = MarshalConfig.DEFAULT_MAX_SCHEMA_TEXT;

  private static String textRefusal(String name, int limit) {
    return name + ": the canonical text is longer than the limit of " + limit + " bytes";
  }

  private static Declared record(String name, Field... fields) {
    return new Declared(name, new RecordShape(fields));
  }

  /** n records, each of two fields of the one before: a text that doubles with each. */
  private static Descriptor doubling(int n) {
    var types = new ArrayList<Declared>();
    types.add(record("T0", new Field("a", Type.INT)));
    for (int i = 1; i < n; i++) {
      var before = new Type.Named("T" + (i - 1));
      types.add(record("T" + i, new Field("a", before), new Field("b", before)));
    }
    return new Descriptor(types, new Type.Named("T" + (n - 1)));
  }

  /** f on a thread of a stack of 384 KB, so that 512 KB has room for the calls around a compile. */
  private static void onSmallStack(Runnable f) {
    var failure = new Throwable[1];
    var t = new Thread(null, () -> {
      try {
        f.run();
      } catch (Throwable e) {
        failure[0] = e;
      }
    }, "small", 384 << 10);
    t.start();
    try {
      t.join();
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
    if (failure[0] instanceof Error e) throw e;
    if (failure[0] instanceof RuntimeException e) throw e;
  }

  @Test
  void aTextIsRefusedAtTheByteThatPassesTheLimitWhileItIsWritten() {
    Schema whole = Schema.compile(doubling(6), DEFAULT, 0);
    int size = whole.canonicalText().length();
    assertEquals(whole.hashHex(), Schema.compile(doubling(6), size, 0).hashHex());
    refused("a byte past", textRefusal("T5", size - 1), () -> Schema.compile(doubling(6), size - 1, 0));
    for (int limit = 1; limit < size; limit++) {
      var w = new TextWriter(limit);
      assertThrows(EncodeException.class, () -> w.write(whole.root));
      assertTrue(w.length() <= limit && w.text().length() == w.length(), limit + ": " + w.length() + " bytes are held");
    }
    // 15 types are a text of 426 KB.
    refused("15 types", textRefusal("T14", 2048), () -> Schema.compile(doubling(15), 2048, 0));
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long before = threads.getCurrentThreadAllocatedBytes();
    assertThrows(EncodeException.class, () -> Schema.compile(doubling(15), 2048, 0));
    long used = threads.getCurrentThreadAllocatedBytes() - before;
    assertTrue(used < 300_000, "refusing 15 types at 2 KB allocated " + used + " bytes");
  }

  /** 15 types at the most, whose text is 426 KB: a library that lost the limit fails, and takes no more than that. */
  @Test
  void aTextPastTheLimitIsRefusedAtTheDefault() {
    for (int n : new int[] {13, 15}) refused(n + " types", textRefusal("T" + (n - 1), 65536), () -> Schema.compile(doubling(n)));
  }

  // --- the vectors ---

  private static final Declared PART = record("Part", new Field("text", Type.STR), new Field("times", Type.nullable(Type.INT)));
  private static final Type PARTS = new Type.List(new Type.Named("Part"));

  private static List<List<Object>> file(String name, Declared... types) {
    var all = new ArrayList<>(List.of(types));
    all.add(PART);
    var schema = Schema.compile(new Descriptor(all, new Type.List(new Type.Named("Group"))));
    var file = vectorFiles("vectors/limits").stream().filter(f -> f.endsWith(name)).findFirst().orElseThrow();
    return records(schema.decodeJson(bytesOf(file)));
  }

  /** A long text by a rule: {i} in a part is the number of the repetition, from 0, and {i+1} the next. */
  private static String numbered(Object parts) {
    var b = new StringBuilder();
    for (var p : records(parts)) {
      String text = (String) p.get(0);
      if (p.get(1) == null) b.append(text);
      else for (long i = 0; i < (Long) p.get(1); i++) b.append(text.replace("{i+1}", "" + (i + 1)).replace("{i}", "" + i));
    }
    return b.toString();
  }

  private static Schema compiled(Object parts) {
    return Schema.compile(DescriptorMessage.readJson(utf8(numbered(parts))));
  }

  /** f is refused with an error that ends with want, and with none when want is empty. */
  private static void refusedAs(String about, Object want, Runnable f) {
    if (want.equals("")) f.run();
    else refusedEnding(about, (String) want, f::run);
  }

  @TestFactory
  Stream<DynamicTest> descriptors() {
    return file("descriptors.json", record("Group", new Field("about", Type.STR), new Field("descriptor", PARTS),
        new Field("hash", Type.STR, "\"\""), new Field("refused", Type.STR, "\"\""))).stream().map(g -> {
          String about = (String) g.get(0);
          return DynamicTest.dynamicTest(about,
              () -> onSmallStack(() -> refusedAs(about, g.get(3), () -> assertEquals(g.get(2), compiled(g.get(1)).hashHex()))));
        });
  }

  @TestFactory
  Stream<DynamicTest> pairs() {
    return file("pairs.json",
        record("Group", new Field("about", Type.STR), new Field("writer", PARTS), new Field("reader", PARTS), new Field("refused", Type.STR, "\"\""),
            new Field("messages", new Type.List(new Type.Named("Message")), "[]")),
        record("Message", new Field("about", Type.STR), new Field("msgpack", PARTS), new Field("refused", Type.STR, "\"\""))).stream().map(g -> {
          String about = (String) g.get(0);
          return DynamicTest.dynamicTest(about, () -> onSmallStack(() -> {
            Schema writer = compiled(g.get(1));
            Schema reader = compiled(g.get(2));
            refusedAs(about, g.get(3), () -> {
              var t = new Transcoder(writer, reader);
              for (var m : records(g.get(4)))
                refusedAs(about + ": " + m.get(0), m.get(2), () -> reader.decode(t.transcode(unhex(numbered(m.get(1))))));
            });
          }));
        });
  }

  private static Schema enums(int from, Field... end) {
    int n = Schema.MAX_OPEN_TYPES;
    var types = new ArrayList<Declared>();
    for (int i = 0; i < n; i++)
      types.add(new Declared("E" + i, new EnumShape(new Case("Only", new Field("a", new Type.Named(i < n - 1 ? "E" + (i + 1) : "End"))))));
    types.add(record("End", end));
    return Schema.compile(new Descriptor(types, new Type.Named("E" + from)));
  }

  @Test
  void enumsEachInACaseOfTheOneBeforeTakeNoLargeStack() {
    onSmallStack(() -> {
      new Transcoder(enums(2), enums(2, new Field("b", Type.INT, "1")));
      refusedEnding("65 types", "the types nest deeper than the limit of 64", () -> enums(0));
    });
  }

  // --- the setting, and the caches ---

  @Test
  void aContextsSettingHoldsForTheSchemasItCompilesAndTheSharedOnesForTheOthers() {
    Schema s = Schema.compile(doubling(6));
    int size = s.canonicalText().length();
    byte[] descriptor = DescriptorMessage.json(doubling(6));
    var codec = new Codec<Object>("C", s.hashHex(), (w, v) -> Values.write(s.root, w, v), r -> Values.read(s.root, r),
        (w, v) -> Values.writeJson(s.root, w, v), r -> Values.readJson(s.root, r), "", text(descriptor));
    for (int limit : new int[] {size, MarshalConfig.MAX_SCHEMA_TEXT_LIMIT, 1, size - 1}) {
      var config = MarshalConfig.DEFAULT.withMaxSchemaText(limit).withMaxDepth(7);
      assertEquals(limit, config.maxSchemaText());
      var own = new MarshalContext(config);
      var sent = new MarshalContext(config);
      if (limit >= size) {
        own.own(codec);
        assertTrue(sent.schema(s.hashHex(), descriptor).isPresent());
        continue;
      }
      String want = "the descriptor: " + textRefusal("T5", limit);
      refused("own", "C: " + want, () -> own.own(codec));
      refused("sent", want, () -> sent.schema(s.hashHex(), descriptor));
    }
    var before = MarshalContext.SHARED.config();
    try {
      MarshalContext.SHARED.configure(before.withMaxSchemaText(size - 1));
      refused("compiled with no context", textRefusal("T5", size - 1), () -> Schema.compile(doubling(6)));
      refused("a codec", "the descriptor: " + textRefusal("T5", size - 1), codec::compileDescriptor);
    } finally {
      MarshalContext.SHARED.configure(before);
    }
    Schema.compile(doubling(6));
  }

  @Test
  void aSettingPastTheMaximumOrBelowOneIsRefused() {
    for (int size : new int[] {(1 << 20) + 1, Integer.MAX_VALUE, 0, -1}) {
      String error = assertThrows(IllegalArgumentException.class, () -> MarshalConfig.DEFAULT.withMaxSchemaText(size)).getMessage();
      assertEquals("encode: the maxSchemaText " + size + " is refused: a maxSchemaText is from 1 to 1048576", error);
    }
    assertEquals(65536, MarshalConfig.DEFAULT.maxSchemaText());
  }

  @Test
  void whatIsKeptForCallersIsHeldTo8MB() {
    var m = new MarshalContext();
    Schema own = Schema.compile(new Descriptor(List.of(record("R")), new Type.Named("R")));
    for (int i = 0; i < 100; i++) {
      var d = new Descriptor(List.of(record("R", new Field("f" + i, Type.INT, Optional.empty(), List.of("x".repeat(100_000))))), new Type.Named("R"));
      String hash = Schema.compile(d).hashHex();
      for (int k = 0; k < 2; k++) m.transcoder(m.schema(hash, DescriptorMessage.json(d)).orElseThrow(), own);
    }
    assertEquals(List.of(83, 83), m.kept());
  }
}
