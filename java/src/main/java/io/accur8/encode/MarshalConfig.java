package io.accur8.encode;

import java.time.Duration;
import java.util.Optional;

/**
 * An app's choice of how its MarshalContext behaves: DEFAULT, and a with for each setting. A class and not a record, so
 * a setting added later breaks no caller.
 */
public final class MarshalConfig {
  /**
   * How many levels deep a message may nest when nothing is set: the same in every library, so a message within it is read
   * by each. 256 is under half of what overflowed a 512 KB stack in the libraries of the JVM, measured on Linux (576
   * levels), and some twenty times the deepest message measured (13). On Apple silicon 256 levels overflow 512 KB; a
   * thread's default there is 2 MB.
   */
  public static final int DEFAULT_MAX_DEPTH = 256;

  /**
   * The greatest maxDepth, which no setting passes, and is this library's own (spec/README.md, section 11): a reader calls
   * itself for each level of a type that holds itself. On Linux the least that overflowed a thread's default stack was 1,080
   * levels, and on a stack of 512 KB 576: a program that sets more than the default gives its threads the stack for it.
   */
  public static final int MAX_DEPTH_LIMIT = 1000;

  /** How many bytes long a schema's canonical text may be when nothing is set. */
  public static final int DEFAULT_MAX_SCHEMA_TEXT = 64 << 10;

  /**
   * The greatest maxSchemaText: a descriptor of a few kilobytes can describe a text of any length, and the text is made
   * whole to be hashed, so no setting passes this one number, the same in every library.
   */
  public static final int MAX_SCHEMA_TEXT_LIMIT = 1 << 20;

  public static final MarshalConfig DEFAULT = new MarshalConfig(
      null, false, Duration.ofMinutes(1), Duration.ofSeconds(5), UnknownSchema.REFUSE, Duration.ofHours(1), DEFAULT_MAX_DEPTH,
      DEFAULT_MAX_SCHEMA_TEXT);

  private final Resolver resolver;
  private final boolean waitForRegister;
  private final Duration retryAfter;
  private final Duration timeout;
  private final UnknownSchema unknown;
  private final Duration seenEvery;
  private final int maxDepth;
  private final int maxSchemaText;

  private MarshalConfig(Resolver resolver, boolean waitForRegister, Duration retryAfter, Duration timeout, UnknownSchema unknown,
      Duration seenEvery, int maxDepth, int maxSchemaText) {
    this.resolver = resolver;
    this.waitForRegister = waitForRegister;
    this.retryAfter = retryAfter;
    this.timeout = timeout;
    this.unknown = unknown;
    this.seenEvery = seenEvery;
    this.maxDepth = maxDepth;
    this.maxSchemaText = maxSchemaText;
  }

  /** The app's schema registry; empty: a schema is only what the program holds and what a caller sends. */
  public Optional<Resolver> resolver() {
    return Optional.ofNullable(resolver);
  }

  /**
   * The first write of a message under a schema waits until the registry confirms the schema, and fails when the registry
   * cannot; otherwise the schema is registered in the background and the write goes on.
   */
  public boolean waitForRegister() {
    return waitForRegister;
  }

  /**
   * A registration that fails is tried again at the first write this long or longer after, so a registry that is down, or
   * an environment with none, is not asked again at every write.
   */
  public Duration retryAfter() {
    return retryAfter;
  }

  /** How long one call to the resolver may take. */
  public Duration timeout() {
    return timeout;
  }

  /** What reading does with a writer's hash nothing resolves. */
  public UnknownSchema unknown() {
    return unknown;
  }

  /**
   * How often the context tells the resolver the hashes the program wrote or read since it last did (Resolver.seen); the
   * first at once.
   */
  public Duration seenEvery() {
    return seenEvery;
  }

  /**
   * How many levels deep a message may nest (spec/README.md, sections 3 and 4): one that nests deeper is refused. A
   * reader made with no context (new Reader, Codec.decode) takes the setting of MarshalContext.SHARED.
   */
  public int maxDepth() {
    return maxDepth;
  }

  /**
   * How many bytes long a schema's canonical text may be (spec/README.md, section 8): a descriptor whose text is longer is
   * refused, and so is one whose defaults are (section 11). A schema compiled with no context (Schema.compile) takes the
   * setting of MarshalContext.SHARED.
   */
  public int maxSchemaText() {
    return maxSchemaText;
  }

  public MarshalConfig withResolver(Resolver v) {
    return new MarshalConfig(v, waitForRegister, retryAfter, timeout, unknown, seenEvery, maxDepth, maxSchemaText);
  }

  public MarshalConfig withWaitForRegister(boolean v) {
    return new MarshalConfig(resolver, v, retryAfter, timeout, unknown, seenEvery, maxDepth, maxSchemaText);
  }

  public MarshalConfig withRetryAfter(Duration v) {
    return new MarshalConfig(resolver, waitForRegister, v, timeout, unknown, seenEvery, maxDepth, maxSchemaText);
  }

  public MarshalConfig withTimeout(Duration v) {
    return new MarshalConfig(resolver, waitForRegister, retryAfter, v, unknown, seenEvery, maxDepth, maxSchemaText);
  }

  public MarshalConfig withUnknown(UnknownSchema v) {
    return new MarshalConfig(resolver, waitForRegister, retryAfter, timeout, v, seenEvery, maxDepth, maxSchemaText);
  }

  public MarshalConfig withSeenEvery(Duration v) {
    return new MarshalConfig(resolver, waitForRegister, retryAfter, timeout, unknown, v, maxDepth, maxSchemaText);
  }

  /** An IllegalArgumentException for a maxDepth below 1 or past MAX_DEPTH_LIMIT. */
  public MarshalConfig withMaxDepth(int v) {
    if (v < 1 || v > MAX_DEPTH_LIMIT)
      throw new IllegalArgumentException("encode: the maxDepth " + v + " is refused: a maxDepth is from 1 to " + MAX_DEPTH_LIMIT);
    return new MarshalConfig(resolver, waitForRegister, retryAfter, timeout, unknown, seenEvery, v, maxSchemaText);
  }

  /** An IllegalArgumentException for a maxSchemaText below 1 or past MAX_SCHEMA_TEXT_LIMIT. */
  public MarshalConfig withMaxSchemaText(int v) {
    if (v < 1 || v > MAX_SCHEMA_TEXT_LIMIT)
      throw new IllegalArgumentException("encode: the maxSchemaText " + v + " is refused: a maxSchemaText is from 1 to " + MAX_SCHEMA_TEXT_LIMIT);
    return new MarshalConfig(resolver, waitForRegister, retryAfter, timeout, unknown, seenEvery, maxDepth, v);
  }
}
