package io.accur8.encode;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * What a process knows of schemas: its own, those it resolved and those callers sent, each compiled once, and which of
 * its own it has registered (spec/README.md, section 11). One per process, shared: MarshalContext.SHARED. Safe for use by
 * many threads. A thread interrupted while it waits for the resolver gets a CancellationException, and stays interrupted.
 */
public final class MarshalContext {

  /**
   * Bounds the schemas a process keeps from descriptors that callers send with their calls, which are untrusted input.
   * Past it a sent descriptor is compiled for the call and not kept.
   */
  public static final int MAX_SENT_SCHEMAS = 4096;

  /** Bounds them by their size too (Schema.size), and the transcoders by theirs: 4,096 of the largest would be gigabytes. */
  static final long MAX_SENT_BYTES = 8 << 20;

  /** The process's MarshalContext, shared by everything in the process that reads or writes messages. */
  public static final MarshalContext SHARED = new MarshalContext();

  private record Pair(String writer, String reader) {}

  /** A schema found, or none and the resolver's failure when there was one. */
  private record Found(Schema schema, String failure) {
    static final Found NOTHING = new Found(null, null);
  }

  private static final class Registration {
    final CountDownLatch done = new CountDownLatch(1);
    // both written before done is counted down; failure null: registered, or not known yet
    volatile String failure;
    volatile long failedAt; // System.nanoTime() when the registry failed

    boolean failedLongerAgoThan(Duration d) {
      return failure != null && System.nanoTime() - failedAt >= d.toNanos();
    }

    void finish(String failed) {
      failedAt = System.nanoTime();
      failure = failed;
      done.countDown();
    }
  }

  private volatile MarshalConfig config;
  // the program's own and those the resolver answered, for the life of the process
  private final ConcurrentHashMap<String, Schema> schemas = new ConcurrentHashMap<>();
  // from descriptors callers sent, at most MAX_SENT_SCHEMAS and MAX_SENT_BYTES
  private final ConcurrentHashMap<String, Schema> sent = new ConcurrentHashMap<>();
  private final AtomicLong sentBytes = new AtomicLong();
  private final ConcurrentHashMap<String, Registration> registered = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Pair, Transcoder> transcoders = new ConcurrentHashMap<>();
  private final AtomicLong transcoderBytes = new AtomicLong();

  // the hashes written or read since the last report to the resolver, all guarded by seenLock
  private final ReentrantLock seenLock = new ReentrantLock();
  private Set<String> seenHashes = new HashSet<>();
  private boolean everReported = false;
  private long reportedAt; // System.nanoTime() when the last report started
  private boolean reporting = false;

  public MarshalContext() {
    this(MarshalConfig.DEFAULT);
  }

  public MarshalContext(MarshalConfig config) {
    this.config = config;
  }

  /** Sets the context's configuration. What the context holds is kept: a schema does not change. */
  public void configure(MarshalConfig c) {
    config = c;
  }

  public MarshalConfig config() {
    return config;
  }

  /** How many levels deep a message this context reads may nest. */
  int maxDepth() {
    return config.maxDepth();
  }

  /** How many bytes long the canonical text of a schema this context compiles may be. */
  int maxSchemaText() {
    return config.maxSchemaText();
  }

  /** How many schemas are kept for callers, and how many transcoders. */
  List<Integer> kept() {
    return List.of(sent.size(), transcoders.size());
  }

  /** Keeps a value in a cache of MAX_SENT_SCHEMAS and MAX_SENT_BYTES, when there is room for it. */
  private static <K, V> void keep(ConcurrentHashMap<K, V> cache, AtomicLong bytes, K key, V value, long size) {
    if (cache.size() >= MAX_SENT_SCHEMAS) return;
    // counted before the value is kept, so threads that keep at once do not pass the bound together
    if (bytes.addAndGet(size) > MAX_SENT_BYTES || cache.putIfAbsent(key, value) != null) bytes.addAndGet(-size);
  }

  /**
   * Notes that the program wrote or read messages under these hashes (in hex). The context tells its resolver the hashes
   * it noted, in the background, at once the first time and then at most once per seenEvery; nothing waits on it, and
   * hashes a failed report did not tell are told with the next. writing and decodeFrom note what they write and read; a
   * program that reads by other means notes what it reads here.
   */
  public void seen(String... hashes) {
    MarshalConfig c = config;
    Set<String> told;
    seenLock.lock();
    try {
      seenHashes.addAll(List.of(hashes));
      boolean due = !everReported || System.nanoTime() - reportedAt >= c.seenEvery().toNanos();
      if (c.resolver().isEmpty() || reporting || seenHashes.isEmpty() || !due) return;
      told = seenHashes;
      seenHashes = new HashSet<>();
      everReported = true;
      reportedAt = System.nanoTime();
      reporting = true;
    } finally {
      seenLock.unlock();
    }
    Resolver resolver = c.resolver().get();
    Thread.ofVirtual().start(() -> {
      boolean failed = true;
      try {
        within(c.timeout(), () -> {
          resolver.seen(List.copyOf(told));
          return null;
        });
        failed = false;
      } catch (ResolverFailure e) {
        // told with the next report
      } finally {
        seenLock.lock();
        try {
          reporting = false;
          if (failed) seenHashes.addAll(told);
        } finally {
          seenLock.unlock();
        }
      }
    });
  }

  /** The schema of a codec the program holds, compiled from the codec's descriptor once. */
  public Schema own(Codec<?> codec) {
    Schema held = schemas.get(codec.schema());
    if (held != null) return held;
    Schema compiled;
    try {
      compiled = codec.compileDescriptor(maxSchemaText());
    } catch (EncodeException e) {
      throw codec.descriptor().isEmpty() ? e : e.at(codec.name());
    }
    schemas.put(codec.schema(), compiled);
    return compiled;
  }

  /** schema, with no descriptor sent. */
  public Optional<Schema> schema(String hash) {
    return schema(hash, new byte[0]);
  }

  /**
   * The schema of {@code hash} (64 hex digits), looked for in this order: what the context holds (the program's own
   * schemas and those resolved before), {@code sentDescriptor} (a descriptor a caller sent with the call, refused unless
   * it has that hash; empty for none), then the resolver. Empty: none of them has it, or the resolver failed or passed its
   * timeout; a server then asks the caller for its descriptors.
   */
  public Optional<Schema> schema(String hash, byte[] sentDescriptor) {
    return Optional.ofNullable(find(hash, sentDescriptor).schema);
  }

  private Found find(String hash, byte[] sentDescriptor) {
    Schema held = schemas.get(hash);
    if (held == null) held = sent.get(hash);
    if (held != null) return new Found(held, null);
    if (sentDescriptor.length > 0) {
      Schema s = Schema.compileDescriptorJson(sentDescriptor, hash, maxSchemaText());
      keep(sent, sentBytes, hash, s, s.size);
      return new Found(s, null);
    }
    MarshalConfig c = config;
    if (c.resolver().isEmpty()) return Found.NOTHING;
    Resolver resolver = c.resolver().get();
    try {
      byte[] text = within(c.timeout(), () -> resolver.resolve(List.of(hash)).get(hash));
      if (text == null) return Found.NOTHING;
      Schema s = Schema.compileDescriptorJson(text, hash, maxSchemaText());
      schemas.put(hash, s);
      return new Found(s, null);
    } catch (ResolverFailure e) {
      return new Found(null, "the schema registry: " + e.getMessage());
    } catch (EncodeException e) {
      return new Found(null, "the schema registry's answer: " + e.getMessage());
    }
  }

  /**
   * What a program does before the first write of a message under a codec's schema, and may do before every write: the
   * schema is registered once per process (MarshalConfig.waitForRegister says whether the write waits for the registry,
   * and so whether a registry's failure is thrown here). With no resolver, or a codec with no descriptor, there is nothing
   * to register.
   */
  public void writing(Codec<?> codec) {
    seen(codec.schema());
    MarshalConfig c = config;
    if (c.resolver().isEmpty() || codec.descriptor().isEmpty()) return;
    Registration r = registered.get(codec.schema());
    // a registration that failed retryAfter or more ago is replaced by a new one
    if (r == null || r.failedLongerAgoThan(c.retryAfter())) {
      var mine = new Registration();
      boolean won = r == null ? registered.putIfAbsent(codec.schema(), mine) == null : registered.replace(codec.schema(), r, mine);
      r = won ? mine : registered.get(codec.schema());
      if (won) register(codec, c, mine);
    }
    if (c.waitForRegister()) {
      try {
        r.done.await();
      } catch (InterruptedException e) {
        throw interrupted();
      }
      if (r.failure != null) throw new EncodeException(codec.name() + ": the schema " + codec.schema() + " is not registered: " + r.failure);
    }
  }

  private void register(Codec<?> codec, MarshalConfig c, Registration mine) {
    try {
      own(codec);
    } catch (RuntimeException e) {
      mine.finish(String.valueOf(e.getMessage()));
      throw e;
    }
    Resolver resolver = c.resolver().orElseThrow();
    Runnable run = () -> {
      // finished however the call ends: a registration left open would hold every later write that waits
      String failure = "the registration was interrupted";
      try {
        within(c.timeout(), () -> {
          resolver.register(List.of(codec.descriptorBytes()));
          return null;
        });
        failure = null;
      } catch (ResolverFailure e) {
        failure = e.getMessage();
      } finally {
        mine.finish(failure);
      }
    };
    if (c.waitForRegister()) run.run();
    else Thread.ofVirtual().start(run);
  }

  /** The transcoder from the writer's schema to the reader's, made once per pair. */
  public Transcoder transcoder(Schema writer, Schema reader) {
    var key = new Pair(writer.hashHex(), reader.hashHex());
    Transcoder held = transcoders.get(key);
    if (held != null) return held;
    var t = new Transcoder(writer, reader, maxSchemaText());
    keep(transcoders, transcoderBytes, key, t, t.size);
    return t;
  }

  /**
   * Reads a message in msgpack that was written under the schema hash {@code writer} (64 hex digits) as the codec's
   * message: as it is when the hash is the codec's, and otherwise transcoded from the writer's schema, which the context
   * looks for as schema does (spec section 10). A writer's hash nothing resolves is refused with an
   * UnknownSchemaException, or with UnknownSchema.PASS answered Undecoded. The message is held to this context's
   * maxDepth, as it is written and as it is transcoded.
   */
  public <T> Decoded<T> decodeFrom(Codec<T> codec, String writer, byte[] bytes) {
    seen(writer);
    int limit = maxDepth();
    if (writer.equals(codec.schema())) return new Decoded.Message<>(codec.decode(bytes, limit));
    String under = codec.name() + ": written under the schema " + writer;
    Schema reader;
    try {
      reader = own(codec);
    } catch (EncodeException e) {
      throw new EncodeException(under + ", and this program cannot read another schema: " + e.getMessage());
    }
    Found found = find(writer, new byte[0]);
    if (found.schema == null) {
      if (config.unknown() == UnknownSchema.PASS) return new Decoded.Undecoded<>(writer, bytes);
      throw new UnknownSchemaException(codec.name(), writer, found.failure);
    }
    Transcoder t;
    try {
      t = transcoder(found.schema, reader);
    } catch (EncodeException e) {
      throw new EncodeException(under + ", which this program cannot read: " + e.getMessage());
    }
    byte[] transcoded;
    try {
      transcoded = t.transcode(bytes, limit);
    } catch (EncodeException e) {
      throw e.at(codec.name());
    }
    return new Decoded.Message<>(codec.decode(transcoded, limit));
  }

  /**
   * The caller's thread was interrupted while it waited for the resolver: no answer about the schema or the message, so
   * neither an EncodeException nor an UnknownSchemaException. The thread is left interrupted.
   */
  private static CancellationException interrupted() {
    Thread.currentThread().interrupt();
    return new CancellationException("interrupted while waiting for the schema registry");
  }

  /** A resolver that threw, or did not answer in time. */
  private static final class ResolverFailure extends Exception {
    private static final long serialVersionUID = 1L;

    ResolverFailure(String message) {
      super(message, null, false, false);
    }
  }

  private record Outcome<A>(A value, Throwable failure) {}

  /**
   * f run on a virtual thread, and a ResolverFailure when f throws or takes longer than {@code timeout} (the thread is
   * then interrupted).
   */
  private static <A> A within(Duration timeout, Callable<A> f) throws ResolverFailure {
    var result = new AtomicReference<Outcome<A>>();
    Thread t = Thread.ofVirtual().start(() -> {
      try {
        result.set(new Outcome<>(f.call(), null));
      } catch (Throwable e) {
        result.set(new Outcome<>(null, e));
      }
    });
    boolean ended;
    try {
      ended = t.join(timeout);
    } catch (InterruptedException e) {
      t.interrupt();
      throw interrupted();
    }
    if (!ended) {
      t.interrupt();
      throw new ResolverFailure("did not answer within " + timeout.toMillis() + " ms");
    }
    Outcome<A> o = result.get();
    if (o.failure != null) throw new ResolverFailure(o.failure.getMessage() == null ? o.failure.toString() : o.failure.getMessage());
    return o.value;
  }
}
