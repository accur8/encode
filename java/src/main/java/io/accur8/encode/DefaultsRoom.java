package io.accur8.encode;

/** What defaults may come to, all told, and what is left of that. refusal: the error past the limit, a format of it. */
final class DefaultsRoom {
  private final long limit;
  private final String refusal;
  private long left;
  /** How deep the default being read nests, each record in it filled. */
  int deepest = 0;

  DefaultsRoom(long limit, String refusal) {
    this.limit = limit;
    this.refusal = refusal;
    this.left = limit;
  }

  long used() {
    return limit - left;
  }

  boolean passed() {
    return left < 0;
  }

  EncodeException error() {
    return new EncodeException(refusal.formatted(limit));
  }

  void take(long size) {
    left -= size;
    if (left < 0) throw error();
  }

  /** take, of what nests to the level given in the default being read. */
  void take(long size, int level) {
    take(size);
    deepest = Math.max(deepest, level);
    if (tooDeep()) throw tooDeepError();
  }

  boolean tooDeep() {
    return deepest > Schema.MAX_DESCRIPTOR_DEPTH;
  }

  EncodeException tooDeepError() {
    return new EncodeException("the default nests deeper than the limit of " + Schema.MAX_DESCRIPTOR_DEPTH + " levels, each record in it filled");
  }
}
