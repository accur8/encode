package io.accur8.encode;

import java.time.Duration;
import java.util.Optional;

/**
 * An app's choice of how its MarshalContext behaves: DEFAULT, and a with for each setting. A class and not a record, so
 * a setting added later breaks no caller.
 */
public final class MarshalConfig {
  public static final MarshalConfig DEFAULT =
      new MarshalConfig(null, false, Duration.ofMinutes(1), Duration.ofSeconds(5), UnknownSchema.REFUSE, Duration.ofHours(1));

  private final Resolver resolver;
  private final boolean waitForRegister;
  private final Duration retryAfter;
  private final Duration timeout;
  private final UnknownSchema unknown;
  private final Duration seenEvery;

  private MarshalConfig(Resolver resolver, boolean waitForRegister, Duration retryAfter, Duration timeout, UnknownSchema unknown, Duration seenEvery) {
    this.resolver = resolver;
    this.waitForRegister = waitForRegister;
    this.retryAfter = retryAfter;
    this.timeout = timeout;
    this.unknown = unknown;
    this.seenEvery = seenEvery;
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

  public MarshalConfig withResolver(Resolver v) {
    return new MarshalConfig(v, waitForRegister, retryAfter, timeout, unknown, seenEvery);
  }

  public MarshalConfig withWaitForRegister(boolean v) {
    return new MarshalConfig(resolver, v, retryAfter, timeout, unknown, seenEvery);
  }

  public MarshalConfig withRetryAfter(Duration v) {
    return new MarshalConfig(resolver, waitForRegister, v, timeout, unknown, seenEvery);
  }

  public MarshalConfig withTimeout(Duration v) {
    return new MarshalConfig(resolver, waitForRegister, retryAfter, v, unknown, seenEvery);
  }

  public MarshalConfig withUnknown(UnknownSchema v) {
    return new MarshalConfig(resolver, waitForRegister, retryAfter, timeout, v, seenEvery);
  }

  public MarshalConfig withSeenEvery(Duration v) {
    return new MarshalConfig(resolver, waitForRegister, retryAfter, timeout, unknown, v);
  }
}
