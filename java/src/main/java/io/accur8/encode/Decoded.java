package io.accur8.encode;

/** A message read by MarshalContext.decodeFrom: the message, or with UnknownSchema.PASS the bytes undecoded. */
public sealed interface Decoded<T> {
  record Message<T>(T value) implements Decoded<T> {}

  /** A message whose writer's schema nothing resolved, as written: hash in hex, bytes in msgpack. */
  record Undecoded<T>(String hash, byte[] bytes) implements Decoded<T> {}
}
