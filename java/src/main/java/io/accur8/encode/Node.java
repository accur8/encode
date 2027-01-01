package io.accur8.encode;

import java.util.List;
import java.util.Map;

/** One type of a compiled Schema. */
final class Node {
  enum Kind {
    PRIM, LIST, MAP, RECORD, ENUM, UNION,
    /** T?: one type, or null. */
    NULLABLE
  }

  final Kind kind;
  final String name;
  Type.Scalar prim; // PRIM
  Node elem; // LIST: the element. MAP: the value. NULLABLE: the type.
  Node key; // MAP

  // RECORD. fields are in the order the model declares them, which is the order a JSON writer writes; wire holds the
  // fields' indexes in the order of the msgpack form.
  Field[] fields = new Field[0];
  int[] wire = new int[0];
  Map<String, Integer> byLower = Map.of();
  String fieldList = "";

  // ENUM. cases are in the order of the msgpack form's indexes; a case's record is null for a case with no fields.
  List<String> caseNames = List.of();
  Node[] caseRecords = new Node[0];
  boolean anyFields = false;

  // UNION. members are the members that are not null, in the order of the msgpack form's indexes.
  Node[] members = new Node[0];
  List<String> memberNames = List.of();
  boolean nullable = false;

  Node(Kind kind, String name) {
    this.kind = kind;
    this.name = name;
  }

  /** The same union or nullable type under a name of the model's. */
  Node named(String newName) {
    var n = new Node(kind, newName);
    n.elem = elem;
    n.members = members;
    n.memberNames = memberNames;
    n.nullable = nullable;
    return n;
  }

  /** Whether a value of the type may be null. */
  boolean mayBeNull() {
    return kind == Kind.NULLABLE || (kind == Kind.UNION && nullable);
  }

  static final class Field {
    final String name;
    final String lower;
    final Node type;
    /** The name as a JSON writer writes it before the value. */
    final byte[] member;
    /** The field's aliases in lower case. */
    List<String> aliases = List.of();
    boolean hasDefault = false;
    Object defaultValue = null;
    /** What the default takes of the room for the schema's defaults (Compiler). */
    long defaultSize = 0;
    /** How many levels deep the default nests, each record in it filled. */
    int defaultDepth = 0;

    Field(String name, String lower, Node type) {
      this.name = name;
      this.lower = lower;
      this.type = type;
      this.member = JsonWriter.member(name);
    }
  }
}
