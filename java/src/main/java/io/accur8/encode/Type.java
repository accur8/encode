package io.accur8.encode;

import java.util.Arrays;

/** A type where a type is used (spec/README.md, section 8). */
public sealed interface Type {

  /** The type's name in a descriptor. The name of a Scalar other than NULL in lower case is its canonical text. */
  String word();

  /** A type of the library's own, and Null. */
  enum Scalar implements Type {
    STR("Str"), INT("Int"), NUM("Num"), BOOL("Bool"), BYTES("Bytes"), TIMESTAMP("Timestamp"), DURATION("Duration"), JSON("Json"),
    DATE("Date"), TIME("Time"), MONEY("Money"), NULL("Null");

    private final String word;

    Scalar(String word) {
      this.word = word;
    }

    @Override
    public String word() {
      return word;
    }
  }

  record List(Type of) implements Type {
    @Override
    public String word() {
      return "List";
    }
  }

  record Map(Type key, Type value) implements Type {
    @Override
    public String word() {
      return "Map";
    }
  }

  record Union(java.util.List<Type> members) implements Type {
    public Union(Type... members) {
      this(java.util.List.of(members));
    }

    @Override
    public String word() {
      return "Union";
    }
  }

  /** A type of the descriptor's types, by its name. */
  record Named(String name) implements Type {
    @Override
    public String word() {
      return "Named";
    }
  }

  Type STR = Scalar.STR;
  Type INT = Scalar.INT;
  Type NUM = Scalar.NUM;
  Type BOOL = Scalar.BOOL;
  Type BYTES = Scalar.BYTES;
  Type TIMESTAMP = Scalar.TIMESTAMP;
  Type DURATION = Scalar.DURATION;
  Type JSON = Scalar.JSON;
  Type DATE = Scalar.DATE;
  Type TIME = Scalar.TIME;
  Type MONEY = Scalar.MONEY;
  Type NULL = Scalar.NULL;

  /** T?: a T, or null. */
  static Type nullable(Type t) {
    return new Union(t, NULL);
  }

  /** Every type's word: the words a declared type cannot take as its name. */
  static java.util.List<String> words() {
    var out = new java.util.ArrayList<>(Arrays.stream(Scalar.values()).map(Scalar::word).toList());
    out.addAll(java.util.List.of("List", "Map", "Union", "Named"));
    return java.util.List.copyOf(out);
  }
}
