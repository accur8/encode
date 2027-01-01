package io.accur8.encode;

/** The errors generated code throws beside those of the readers and writers. */
public final class Encode {
  private Encode() {}

  private static final byte[] CASE_NAME = JsonReader.name("case");

  /** Whether the name a reader read last is "case", which in a JSON object that is an enum's case is no field. */
  public static boolean isCaseName(JsonReader r) {
    return r.keyIs(CASE_NAME);
  }

  /**
   * The error of reading an index the enum or union {@code name} has nothing at. what: "a case", "a case without
   * fields", "a case with fields", "a member".
   */
  public static EncodeException noCase(String name, long index, String what) {
    return new EncodeException(name + ": the index " + index + " is not " + what + " of " + name);
  }

  /** The error of writing an enum or a union that holds no case: null. */
  public static EncodeException noCaseSet(String name) {
    return new EncodeException(name + ": no case is set");
  }

  /** The error of a JSON object that does not have a field that has no default. path: the record and the field. */
  public static EncodeException jsonMissing(String path) {
    return new EncodeException(path + ": the field is missing and has no default");
  }

  /** The error of a JSON object that holds one field twice: under one name, or under two that differ only in case. */
  public static EncodeException jsonTwice(String path) {
    return new EncodeException(path + ": the object holds the field twice");
  }

  /** The error of a case that has fields written in JSON as the case's name alone. */
  public static EncodeException jsonNoValue(String path) {
    return new EncodeException(path + ": the case has fields, and the text has the case with none");
  }
}
