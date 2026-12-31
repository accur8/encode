package io.accur8.encode;

import static io.accur8.encode.Testing.*;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The marshal context (spec section 11): a schema registered on first use, once; a writer's schema resolved, and kept; a
 * hash nothing resolves refused naming the hash, or passed undecoded; a descriptor of another hash not trusted.
 */
class MarshalContextTest {

  // Two schemas of one message, Order, from vectors/resolve/fields.json.
  private static final String WRITER = """
      {"types":[{"name":"Order","is":{"case":"Record","fields":[{"name":"id","type":"Str","default":null},{"name":"note","type":{"case":"Union","members":["Str","Null"]},"default":null},{"name":"qty","type":"Int","default":null},{"name":"legacy","type":"Str","default":null}]}}],"root":{"case":"Named","name":"Order"}}""";
  private static final String READER = """
      {"types":[{"name":"Order","is":{"case":"Record","fields":[{"name":"id","type":"Str","default":null},{"name":"note","type":{"case":"Union","members":["Str","Null"]},"default":null},{"name":"qty","type":"Int","default":null},{"name":"priority","type":"Int","default":{"value":3}},{"name":"tags","type":{"case":"Union","members":[{"case":"List","of":"Str"},"Null"]},"default":null}]}}],"root":{"case":"Named","name":"Order"}}""";
  private static final String ORDER = "{\"id\":\"A1\",\"note\":null,\"qty\":2,\"legacy\":\"x\"}";

  /** A Codec of a value by a descriptor, as generated code is a Codec of a record. */
  private static Codec<Object> valueCodec(String descriptor) {
    Schema s = Schema.compile(DescriptorMessage.readJson(utf8(descriptor)));
    return new Codec<>("Order", s.hashHex(), (w, v) -> Values.write(s.root, w, v), r -> Values.read(s.root, r), (w, v) -> {}, r -> null, "{}", descriptor);
  }

  private final Codec<Object> writer = valueCodec(WRITER);
  private final Codec<Object> reader = valueCodec(READER);
  private final byte[] order = writer.compileDescriptor().encode(writer.compileDescriptor().decodeJson(utf8(ORDER)));

  /** A Resolver over a map, which counts its calls and can be made to fail or to hold. */
  private static class FakeRegistry implements Resolver {
    final Map<String, byte[]> kept = new HashMap<>();
    final List<List<String>> told = new ArrayList<>();
    volatile String failure;
    volatile String seenFailure;
    volatile CountDownLatch hold = new CountDownLatch(0);
    int resolves = 0;
    int registers = 0;

    @Override
    public synchronized Map<String, byte[]> resolve(List<String> hashes) throws Exception {
      resolves++;
      if (failure != null) throw new Exception(failure);
      var out = new HashMap<>(kept);
      out.keySet().retainAll(hashes);
      return out;
    }

    @Override
    public void register(List<byte[]> descriptors) throws Exception {
      hold.await();
      synchronized (this) {
        registers++;
        if (failure != null) throw new Exception(failure);
        for (byte[] d : descriptors) kept.put(Schema.compile(DescriptorMessage.readJson(d)).hashHex(), d);
      }
    }

    @Override
    public synchronized void seen(List<String> hashes) throws Exception {
      if (seenFailure != null) throw new Exception(seenFailure);
      told.add(hashes.stream().sorted().toList());
    }

    synchronized int registers() {
      return registers;
    }

    synchronized int resolves() {
      return resolves;
    }

    synchronized List<List<String>> told() {
      return List.copyOf(told);
    }
  }

  private static MarshalConfig with(Resolver r) {
    return MarshalConfig.DEFAULT.withResolver(r);
  }

  private static void waitFor(BooleanSupplier ok) throws InterruptedException {
    long deadline = System.nanoTime() + 5_000_000_000L;
    while (!ok.getAsBoolean()) {
      if (System.nanoTime() > deadline) fail("timed out");
      Thread.sleep(1);
    }
  }

  private static Object message(Decoded<Object> d) {
    return switch (d) {
      case Decoded.Message(Object v) -> v;
      case Decoded.Undecoded<Object> u -> fail("not read: " + u);
    };
  }

  @Test
  void aWriterRegistersItsSchemaOnceAndAReaderResolvesItOnce() {
    var registry = new FakeRegistry();
    var writing = new MarshalContext(with(registry).withWaitForRegister(true));
    for (int k = 0; k < 3; k++) writing.writing(writer);
    assertEquals(1, registry.registers());
    assertTrue(registry.kept.containsKey(writer.schema()));
    var reading = new MarshalContext(with(registry));
    for (int k = 0; k < 2; k++) assertEquals(writer.schema(), reading.schema(writer.schema()).orElseThrow().hashHex());
    assertEquals(1, registry.resolves());
  }

  @Test
  void aMessageUnderTheCodecsOwnHashIsReadAsItIs() {
    var registry = new FakeRegistry();
    Object v = message(new MarshalContext(with(registry)).decodeFrom(writer, writer.schema(), order));
    assertEquals(ORDER, text(writer.compileDescriptor().encodeJson(v)));
    assertEquals(0, registry.resolves());
  }

  @Test
  void aHashNothingResolvesIsRefusedOrPassedUndecoded() {
    var registry = new FakeRegistry();
    var e = assertThrows(UnknownSchemaException.class, () -> new MarshalContext(with(registry)).decodeFrom(reader, writer.schema(), order));
    assertEquals(writer.schema(), e.hash());
    assertTrue(e.resolverFailure().isEmpty());
    assertTrue(e.getMessage().contains(writer.schema()), e.getMessage());

    var passed = new MarshalContext(with(registry).withUnknown(UnknownSchema.PASS)).decodeFrom(reader, writer.schema(), order);
    if (!(passed instanceof Decoded.Undecoded<Object>(String hash, byte[] bytes))) throw new AssertionError("not passed: " + passed);
    assertEquals(writer.schema(), hash);
    assertArrayEquals(order, bytes);

    registry.failure = "the registry is down";
    var down = assertThrows(UnknownSchemaException.class, () -> new MarshalContext(with(registry)).decodeFrom(reader, writer.schema(), order));
    assertTrue(down.getMessage().contains("the registry is down"), down.getMessage());
  }

  @Test
  void aMessageUnderAnotherSchemaIsTranscodedAndTheSchemaResolvedOnce() {
    var registry = new FakeRegistry();
    registry.kept.put(writer.schema(), utf8(WRITER));
    var m = new MarshalContext(with(registry));
    for (int k = 0; k < 2; k++)
      assertEquals("{\"id\":\"A1\",\"note\":null,\"qty\":2,\"priority\":3,\"tags\":null}",
          text(reader.compileDescriptor().encodeJson(message(m.decodeFrom(reader, writer.schema(), order)))));
    assertEquals(1, registry.resolves());
  }

  @Test
  void aDescriptorOfAnotherHashIsNotTrusted() {
    assertThrows(EncodeException.class, () -> new MarshalContext().schema(writer.schema(), utf8(READER)));
    var lying = new FakeRegistry();
    lying.kept.put(writer.schema(), utf8(READER));
    assertTrue(new MarshalContext(with(lying)).schema(writer.schema()).isEmpty());
    var e = assertThrows(UnknownSchemaException.class, () -> new MarshalContext(with(lying)).decodeFrom(reader, writer.schema(), order));
    assertTrue(e.getMessage().contains("the schema registry's answer"), e.getMessage());
  }

  @Test
  void aSentDescriptorIsUsedBeforeTheRegistryIsAskedAndKept() {
    var registry = new FakeRegistry();
    var m = new MarshalContext(with(registry));
    assertTrue(m.schema(writer.schema(), utf8(WRITER)).isPresent());
    assertTrue(m.schema(writer.schema()).isPresent());
    assertEquals(0, registry.resolves());
  }

  @Test
  void inTheBackgroundAWriteDoesNotWaitAndAFailedRegistrationIsTriedAgainAfterRetryAfter() throws Exception {
    var held = new FakeRegistry();
    held.hold = new CountDownLatch(1);
    new MarshalContext(with(held)).writing(writer);
    assertEquals(0, held.registers());
    held.hold.countDown();
    waitFor(() -> held.registers() == 1);

    var failing = new FakeRegistry();
    failing.failure = "refused";
    var m = new MarshalContext(with(failing).withRetryAfter(Duration.ofMillis(300)));
    m.writing(writer);
    waitFor(() -> failing.registers() == 1);
    // writes soon after the failure do not ask the registry again
    for (int k = 0; k < 5; k++) m.writing(writer);
    assertEquals(1, failing.registers());
    Thread.sleep(350);
    m.writing(writer);
    waitFor(() -> failing.registers() == 2);

    refusedWith("a write that waits", "is not registered: refused", () -> new MarshalContext(with(failing).withWaitForRegister(true)).writing(writer));
  }

  @Test
  void aResolverThatDoesNotAnswerWithinTheTimeoutIsAFailure() {
    var slow = new Resolver() {
      @Override
      public Map<String, byte[]> resolve(List<String> hashes) throws Exception {
        Thread.sleep(10_000);
        return Map.of();
      }

      @Override
      public void register(List<byte[]> descriptors) {}

      @Override
      public void seen(List<String> hashes) {}
    };
    var m = new MarshalContext(with(slow).withTimeout(Duration.ofMillis(50)));
    var e = assertThrows(UnknownSchemaException.class, () -> m.decodeFrom(reader, writer.schema(), order));
    assertTrue(e.getMessage().contains("did not answer within 50 ms"), e.getMessage());
  }

  @Test
  void aReaderOrAWriterInterruptedWhileItWaitsIsNotToldTheSchemaIsUnknown() {
    var held = new FakeRegistry() {
      @Override
      public Map<String, byte[]> resolve(List<String> hashes) throws Exception {
        Thread.sleep(10_000);
        return Map.of();
      }
    };
    held.hold = new CountDownLatch(1);
    var m = new MarshalContext(with(held).withWaitForRegister(true).withUnknown(UnknownSchema.PASS));
    for (Runnable wait : List.<Runnable>of(() -> m.decodeFrom(reader, writer.schema(), order), () -> m.writing(writer))) {
      Thread.currentThread().interrupt();
      assertThrows(CancellationException.class, wait::run);
      assertTrue(Thread.interrupted(), "the thread stays interrupted");
    }
  }

  @Test
  @Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void aRegistrationInterruptedIsAFailedOneWhichALaterWriteTriesAgain() {
    var registry = new FakeRegistry();
    registry.hold = new CountDownLatch(1);
    var m = new MarshalContext(with(registry).withWaitForRegister(true).withRetryAfter(Duration.ZERO));
    Thread.currentThread().interrupt();
    assertThrows(CancellationException.class, () -> m.writing(writer));
    assertTrue(Thread.interrupted());
    registry.hold = new CountDownLatch(0);
    m.writing(writer);
    assertTrue(registry.kept.containsKey(writer.schema()));
  }

  @Test
  void whatAProgramWritesAndReadsIsToldWithSeen() throws Exception {
    var every = Duration.ofMillis(300);
    var registry = new FakeRegistry();
    var m = new MarshalContext(with(registry).withSeenEvery(every));
    m.writing(writer);
    waitFor(() -> registry.told().size() == 1);
    assertEquals(List.of(writer.schema()), registry.told().getFirst());
    // within seenEvery nothing is told; the next note after it tells every hash noted since, once each
    for (int k = 0; k < 2; k++) m.decodeFrom(reader, writer.schema(), order);
    m.seen("cc");
    assertEquals(1, registry.told().size());
    Thread.sleep(350);
    m.seen();
    waitFor(() -> registry.told().size() == 2);
    assertEquals(List.of(writer.schema(), "cc").stream().sorted().toList(), registry.told().get(1));

    var failing = new FakeRegistry();
    failing.seenFailure = "down";
    var f = new MarshalContext(with(failing).withSeenEvery(every));
    f.seen("aa");
    Thread.sleep(350);
    failing.seenFailure = null;
    f.seen("bb");
    waitFor(() -> failing.told().size() == 1);
    assertEquals(List.of("aa", "bb"), failing.told().getFirst());
  }
}
