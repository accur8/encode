package io.accur8.encode;

import static io.accur8.encode.Schema.lower;

import java.util.ArrayList;

/**
 * Writes the canonical text of a type. A type is written out at each place it is used, so the text can double with each
 * type of a descriptor: nothing is written past the limit, and the first byte that would be ends the writing.
 */
final class TextWriter {
  private final StringBuilder b = new StringBuilder();
  private final int limit;
  private int bytes = 0;
  // the records and enums being written, outermost first, and how many types are open, those with no name too
  private final ArrayList<Node> named = new ArrayList<>();
  private int open = 0;

  TextWriter(int limit) {
    this.limit = limit;
  }

  String text() {
    return b.toString();
  }

  /** The bytes written. */
  int length() {
    return bytes;
  }

  /** How many bytes s is in UTF-8. */
  static int utf8Length(String s) {
    int n = 0;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      // a character past 16 bits is two chars here and four bytes
      n += c < 0x80 ? 1 : c < 0x800 || Character.isSurrogate(c) ? 2 : 3;
    }
    return n;
  }

  /** How many of the open records and enums, outermost first, are inside n, which is the n of ^n; -1 when n is not open. */
  static int outward(ArrayList<Node> open, Node n) {
    int last = open.size() - 1;
    for (int i = last; i >= 0; i--) if (open.get(i) == n) return last - i;
    return -1;
  }

  private void put(String s) {
    int n = utf8Length(s);
    if (n > limit - bytes) throw new EncodeException("the canonical text is longer than the limit of " + limit + " bytes");
    b.append(s);
    bytes += n;
  }

  void write(Node n) {
    if (open == Schema.MAX_OPEN_TYPES) throw Schema.tooManyOpen();
    open++;
    switch (n.kind) {
      case PRIM -> put(lower(n.prim.word()));
      case LIST -> {
        put("[");
        write(n.elem);
        put("]");
      }
      case MAP -> {
        put("map[");
        write(n.key);
        put(",");
        write(n.elem);
        put("]");
      }
      case NULLABLE -> {
        write(n.elem);
        put("|null");
      }
      case UNION -> {
        for (int i = 0; i < n.members.length; i++) {
          if (i > 0) put("|");
          Node m = n.members[i];
          String name = n.memberNames.get(i);
          // A type over Str is a member by the type's own name.
          if (m.kind != Node.Kind.PRIM || !name.equalsIgnoreCase(m.prim.word())) {
            put(lower(name));
            put("=");
          }
          write(m);
        }
        if (n.nullable) put("|null");
      }
      case RECORD, ENUM -> {
        int out = outward(named, n);
        if (out >= 0) {
          put("^" + out);
        } else {
          named.add(n);
          if (n.kind == Node.Kind.RECORD) {
            put("record{");
            fields(n);
          } else {
            put("enum{");
            cases(n);
          }
          put("}");
          named.removeLast();
        }
      }
    }
    open--;
  }

  private void cases(Node n) {
    for (int i = 0; i < n.caseRecords.length; i++) {
      if (i > 0) put(",");
      put(lower(n.caseNames.get(i)));
      if (n.caseRecords[i] != null) {
        put("(");
        // A case's fields are not a record of their own in the text: ^n counts the enum.
        fields(n.caseRecords[i]);
        put(")");
      }
    }
  }

  private void fields(Node n) {
    for (int at = 0; at < n.wire.length; at++) {
      Node.Field f = n.fields[n.wire[at]];
      if (at > 0) put(",");
      put(f.lower);
      if (f.hasDefault) put("?");
      put(":");
      write(f.type);
    }
  }
}
