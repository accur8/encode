package io.accur8.encode;

/**
 * An enum's case, in a value a Schema reads or writes (Values): the case's index in the msgpack form, and the case's
 * fields when the case has fields, else null.
 */
public record CaseValue(int index, RecordValue fields) {
  public CaseValue(int index) {
    this(index, null);
  }
}
