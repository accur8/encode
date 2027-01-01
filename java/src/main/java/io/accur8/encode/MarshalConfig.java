package io.accur8.encode;

import java.time.Duration;
import java.util.Optional;

/**
 * An app's choice of how its MarshalContext behaves: DEFAULT, and a with for each setting. A class and not a record, so
 * a setting added later breaks no caller.
 */
public final class MarshalConfig {
  /** How many levels deep a message may nest when nothing is set. */
  public static final int DEFAULT_MAX_DEPTH = 1000;

  /**
   * The greatest maxDepth: a reader calls itself for each level of a type that holds itself, so no setting passes this
   * one number, the same in every library.
   */
  public static final int MAX_DEPTH_LIMIT = 2048;

  public static final MarshalConfig DEFAULT = new MarshalConfig(
      null, false, Duration.ofMinutes(1), Duration.ofSeconds(5), UnknownSchema.REFUSE, Duration.ofHours(1), DEFAULT_MAX_DEPTH);

  private final Resolver resolver;
  private final boolean waitForRegister;
  private final Duration retryAfter;
  private final Duration timeout;
  private final UnknownSchema unknown;
  private final Duration seenEvery;
  private final int maxDepth;

  private MarshalConfig(Resolver resolver, boolean waitForRegister, Duration retryAfter, Duration timeout, UnknownSchema unknown,
      Duration seenEvery, int maxDepth) {
    this.resolver = resolver;
    this.waitForRegister = waitForRegister;
    this.retryAfter = retryAfter;
    this.timeout = timeout;
    this.unknown = unknown;
    this.seenEvery = seenEvery;
    this.maxDepth = maxDepth;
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

  public MarshalConfig withResolver(Resolver v) {
    return new MarshalConfig(v, waitForRegister, retryAfter, timeout, unknown, seenEvery, maxDepth);
  }

  public MarshalConfig withWaitForRegister(boolean v) {
    return new MarshalConfig(resolver, v, retryAfter, timeout, unknown, seenEvery, maxDepth);
  }

  public MarshalConfig withRetryAfter(Duration v) {
    return new MarshalConfig(resolver, waitForRegister, v, timeout, unknown, seenEvery, maxDepth);
  }

  public MarshalConfig withTimeout(Duration v) {
    return new MarshalConfig(resolver, waitForRegister, retryAfter, v, unknown, seenEvery, maxDepth);
  }

  public MarshalConfig withUnknown(UnknownSchema v) {
    return new MarshalConfig(resolver, waitForRegister, retryAfter, timeout, v, seenEvery, maxDepth);
  }

  public MarshalConfig withSeenEvery(Duration v) {
    return new MarshalConfig(resolver, waitForRegister, retryAfter, timeout, unknown, v, maxDepth);
  }

  /** An IllegalArgumentException for a maxDepth below 1 or past MAX_DEPTH_LIMIT. */
  public MarshalConfig withMaxDepth(int v) {
    if (v < 1 || v > MAX_DEPTH_LIMIT)
      throw new IllegalArgumentException("encode: the maxDepth " + v + " is refused: a maxDepth is from 1 to " + MAX_DEPTH_LIMIT);
    return new MarshalConfig(resolver, waitForRegister, retryAfter, timeout, unknown, seenEvery, v);
  }
}
