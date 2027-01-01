package io.accur8.encode;

/** Any JSON value, held as the value's text (spec/README.md, sections 3 and 4). */
public record Json(String text) {
  public static final Json NULL = new Json("null");
}
