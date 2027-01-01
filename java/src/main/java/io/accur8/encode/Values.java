package io.accur8.encode;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Reads and writes a value of a Schema's type, held with no generated code:
 *
 * <pre>
 *   Str        String
 *   Int        Long
 *   Num        java.math.BigDecimal
 *   Bool       Boolean
 *   Bytes      byte[]
 *   Timestamp  java.time.Instant
 *   Duration   java.time.Duration
 *   Json       Json
 *   Date       java.time.LocalDate
 *   Time       java.time.LocalTime
 *   Money      Money
 *   null       null
 *   a list     List
 *   a Map      List of Entry, in the order read
 *   a record   RecordValue
 *   an enum    CaseValue
 *   a union    MemberValue
 * </pre>
 *
 * A Schema's readers answer these, and a Schema's writers take these and refuse anything else. This is the path of a
 * test vector and of a tool; a generated codec reads a message straight into the message's own type.
 */
final class Values {
  private Values() {}

  private static EncodeException notA(Node n, Object v) {
    String held = v == null ? "null" : v.getClass().getSimpleName();
    return new EncodeException(n.name + ": the value is a " + held + ", which is not how a " + n.name + " is held");
  }

  /** v, when v is a c. */
  private static <T> T held(Node n, Object v, Class<T> c) {
    if (!c.isInstance(v)) throw notA(n, v);
    return c.cast(v);
  }

  private static String place(Node n, Node.Field f) {
    return n.name + "." + f.name;
  }

  // --- JSON ---

  // readJson is on the thread's stack for each level of a message, with room for all its locals: so a method for each kind,
  // and a T? is no call more.
  static Object readJson(Node n, JsonReader r) {
    if (n.kind == Node.Kind.NULLABLE) {
      if (r.nul()) return null;
      n = n.elem; // which is no T? itself
    }
    return switch (n.kind) {
      case PRIM -> readJsonPrim(n, r);
      case NULLABLE -> throw new IllegalStateException("a T? of a T?");
      case LIST -> readJsonList(n, r);
      case MAP -> readJsonMap(n, r);
      case RECORD -> readJsonRecord(n, r, false);
      case ENUM -> readJsonEnum(n, r);
      case UNION -> readJsonUnion(n, r);
    };
  }

  private static Object readJsonList(Node n, JsonReader r) {
    r.arrayOpen();
    var list = new ArrayList<Object>();
    while (r.arrayMore(list.isEmpty())) {
      try {
        list.add(readJson(n.elem, r));
      } catch (EncodeException e) {
        throw e.at("[" + list.size() + "]");
      }
    }
    return Collections.unmodifiableList(list);
  }

  private static Object readJsonMap(Node n, JsonReader r) {
    r.mapOpen();
    var entries = new ArrayList<Object>();
    while (r.mapMore(entries.isEmpty())) {
      Object key = readJson(n.key, r);
      r.pairValue();
      Object value;
      try {
        value = readJson(n.elem, r);
      } catch (EncodeException e) {
        throw e.at("[" + key + "]");
      }
      r.pairEnd();
      entries.add(new Entry(key, value));
    }
    return Collections.unmodifiableList(entries);
  }

  private static Object readJsonUnion(Node n, JsonReader r) {
    if (n.nullable && r.nul()) return null;
    int i = r.tag(n.memberNames, n.name);
    Object v;
    try {
      v = readJson(n.members[i], r);
    } catch (EncodeException e) {
      throw e.at(n.name);
    }
    r.tagEnd();
    return new MemberValue(i, v);
  }

  private static Object readJsonPrim(Node n, JsonReader r) {
    return switch (n.prim) {
      case STR -> r.str();
      case INT -> r.integer();
      case NUM -> r.num();
      case BOOL -> r.bool();
      case BYTES -> r.bytes();
      case TIMESTAMP -> r.timestamp();
      case DURATION -> r.duration();
      case DATE -> r.date();
      case TIME -> r.time();
      case MONEY -> r.money();
      case JSON -> r.json();
      case NULL -> throw new IllegalStateException("Null is no type of its own");
    };
  }

  private static CaseValue readJsonEnum(Node n, JsonReader r) {
    if (!n.anyFields) return new CaseValue(r.caseOf(n.caseNames, n.name));
    int tag = r.caseTag(n.caseNames, n.name);
    boolean bare = tag >= 0;
    int i = bare ? tag : -1 - tag;
    Node record = n.caseRecords[i];
    if (record == null) {
      if (!bare) r.skip();
      return new CaseValue(i);
    }
    if (bare) throw Encode.jsonNoValue(record.name);
    return new CaseValue(i, readJsonRecord(record, r, true));
  }

  /**
   * Reads an object as the record's fields. caseFields: the object is an enum's case, whose member "case" is not a
   * field.
   */
  private static RecordValue readJsonRecord(Node n, JsonReader r, boolean caseFields) {
    var values = new Object[n.fields.length];
    var seen = new boolean[n.fields.length];
    String at = n.name;
    try {
      r.objectOpen();
      if (r.room != null) takeRecord(n, r);
      for (String key = r.key(true); key != null; key = r.key(false)) {
        Integer i = n.byLower.get(key);
        if (i != null) {
          at = null;
          if (seen[i]) throw Encode.jsonTwice(place(n, n.fields[i]));
          seen[i] = true;
          at = place(n, n.fields[i]);
          values[i] = readJson(n.fields[i].type, r);
        } else if (caseFields && key.equals("case")) r.skip();
        else {
          at = null; // unknown's error says the record
          r.unknown(n.name, n.fieldList);
        }
        at = n.name;
      }
    } catch (EncodeException e) {
      throw e.at(at);
    }
    fill(n, r, values, seen);
    return new RecordValue(values);
  }

  /**
   * Counts a record of a default that has been opened. A method apart, as fill is: readJsonRecord is on the stack for each
   * level of a message.
   */
  private static void takeRecord(Node n, JsonReader r) {
    r.room.take(n.fields.length, r.openContainers());
  }

  /** Gives each field the object did not have its default, or null. */
  private static void fill(Node n, JsonReader r, Object[] values, boolean[] seen) {
    for (int i = 0; i < values.length; i++) {
      if (seen[i]) continue;
      Node.Field f = n.fields[i];
      if (f.hasDefault) {
        // the object has been closed, and was one level more
        if (r.room != null) r.room.take(f.defaultSize, r.openContainers() + 1 + f.defaultDepth);
        values[i] = f.defaultValue;
      } else if (!f.type.mayBeNull()) throw Encode.jsonMissing(place(n, f));
    }
  }

  static void writeJson(Node n, JsonWriter w, Object v) {
    switch (n.kind) {
      case PRIM -> writeJsonPrim(n, w, v);
      case NULLABLE -> {
        if (v == null) w.nul();
        else writeJson(n.elem, w, v);
      }
      case LIST -> {
        if (!(v instanceof List<?> list)) throw notA(n, v);
        w.raw('[');
        int i = 0;
        for (Object x : list) {
          if (i > 0) w.raw(',');
          try {
            writeJson(n.elem, w, x);
          } catch (EncodeException e) {
            throw e.at("[" + i + "]");
          }
          i++;
        }
        w.raw(']');
      }
      case MAP -> {
        if (!(v instanceof List<?> entries)) throw notA(n, v);
        w.raw('[');
        boolean first = true;
        for (Object x : entries) {
          if (!(x instanceof Entry(Object key, Object value))) throw notA(n, v);
          if (!first) w.raw(',');
          first = false;
          w.raw('[');
          writeJson(n.key, w, key);
          w.raw(',');
          try {
            writeJson(n.elem, w, value);
          } catch (EncodeException e) {
            throw e.at("[" + key + "]");
          }
          w.raw(']');
        }
        w.raw(']');
      }
      case RECORD -> {
        if (!(v instanceof RecordValue rec)) throw notA(n, v);
        writeJsonRecord(n, w, rec);
      }
      case ENUM -> {
        if (!(v instanceof CaseValue c)) throw notA(n, v);
        Node record = caseOf(n, c);
        if (record == null) w.str(n.caseNames.get(c.index()));
        else {
          w.caseFields(n.caseNames.get(c.index()));
          int at = w.buf.length();
          writeJsonRecord(record, w, c.fields());
          w.caseEnd(at);
        }
      }
      case UNION -> {
        if (v == null && n.nullable) {
          w.nul();
          return;
        }
        if (!(v instanceof MemberValue m)) throw notA(n, v);
        Node member = memberOf(n, m);
        w.tag(n.memberNames.get(m.index()));
        try {
          writeJson(member, w, m.value());
        } catch (EncodeException e) {
          throw e.at(n.name);
        }
        w.raw('}');
      }
    }
  }

  private static void writeJsonPrim(Node n, JsonWriter w, Object v) {
    switch (n.prim) {
      case STR -> w.str(held(n, v, String.class));
      case INT -> w.integer(held(n, v, Long.class));
      case NUM -> w.num(held(n, v, BigDecimal.class));
      case BOOL -> w.bool(held(n, v, Boolean.class));
      case BYTES -> w.bytes(held(n, v, byte[].class));
      case TIMESTAMP -> w.timestamp(held(n, v, Instant.class));
      case DURATION -> w.duration(held(n, v, Duration.class));
      case DATE -> w.date(held(n, v, LocalDate.class));
      case TIME -> w.time(held(n, v, LocalTime.class));
      case MONEY -> w.money(held(n, v, Money.class));
      case JSON -> w.json(held(n, v, Json.class));
      case NULL -> throw new IllegalStateException("Null is no type of its own");
    }
  }

  /**
   * The record of the case a CaseValue holds, null for a case with no fields, when the enum has the case and the fields
   * are held as the case has them.
   */
  private static Node caseOf(Node n, CaseValue c) {
    if (c.index() < 0 || c.index() >= n.caseRecords.length) throw Encode.noCase(n.name, c.index(), "a case");
    Node record = n.caseRecords[c.index()];
    if ((record == null) != (c.fields() == null))
      throw new EncodeException(n.name + "." + n.caseNames.get(c.index()) + ": the value and the case do not agree on whether the case has fields");
    return record;
  }

  private static Node memberOf(Node n, MemberValue m) {
    if (m.index() < 0 || m.index() >= n.members.length) throw Encode.noCase(n.name, m.index(), "a member");
    return n.members[m.index()];
  }

  private static void sameCount(Node n, RecordValue rec) {
    if (rec.fields().size() != n.fields.length)
      throw new EncodeException(n.name + ": the value has " + rec.fields().size() + " fields and " + n.name + " has " + n.fields.length);
  }

  private static void writeJsonRecord(Node n, JsonWriter w, RecordValue rec) {
    sameCount(n, rec);
    w.raw('{');
    for (int i = 0; i < n.fields.length; i++) {
      Node.Field f = n.fields[i];
      w.field(i == 0, f.member);
      try {
        writeJson(f.type, w, rec.fields().get(i));
      } catch (EncodeException e) {
        throw e.at(place(n, f));
      }
    }
    w.raw('}');
  }

  // --- msgpack ---

  static Object read(Node n, Reader r) {
    return switch (n.kind) {
      case PRIM -> readPrim(n, r);
      case NULLABLE -> r.nil() ? null : read(n.elem, r);
      case LIST -> {
        int count = r.arrayLen();
        var list = new ArrayList<Object>();
        for (int i = 0; i < count; i++) {
          try {
            list.add(read(n.elem, r));
          } catch (EncodeException e) {
            throw e.at("[" + i + "]");
          }
        }
        yield Collections.unmodifiableList(list);
      }
      case MAP -> {
        int count = r.mapLen();
        var entries = new ArrayList<Object>();
        for (int i = 0; i < count; i++) {
          Object key = read(n.key, r);
          try {
            entries.add(new Entry(key, read(n.elem, r)));
          } catch (EncodeException e) {
            throw e.at("[" + key + "]");
          }
        }
        yield Collections.unmodifiableList(entries);
      }
      case RECORD -> readRecord(n, r);
      case ENUM -> {
        boolean tagged = r.isArray();
        int i = index(n, r, tagged, n.caseRecords.length, tagged ? "a case with fields" : "a case without fields");
        Node record = n.caseRecords[i];
        if ((record != null) != tagged) throw Encode.noCase(n.name, i, tagged ? "a case with fields" : "a case without fields");
        yield tagged ? new CaseValue(i, readRecord(record, r)) : new CaseValue(i);
      }
      case UNION -> {
        if (n.nullable && r.nil()) yield null;
        int i = index(n, r, true, n.members.length, "a member");
        try {
          yield new MemberValue(i, read(n.members[i], r));
        } catch (EncodeException e) {
          throw e.at(n.name);
        }
      }
    };
  }

  /** The index of a case or a member, below count, alone or as the opening of [index, value]. */
  static int index(Node n, Reader r, boolean tagged, int count, String what) {
    long i;
    try {
      i = tagged ? r.tagged() : r.integer();
    } catch (EncodeException e) {
      throw e.at(n.name);
    }
    if (i < 0 || i >= count) throw Encode.noCase(n.name, i, what);
    return (int) i;
  }

  private static Object readPrim(Node n, Reader r) {
    return switch (n.prim) {
      case STR -> r.str();
      case INT -> r.integer();
      case NUM -> r.num();
      case BOOL -> r.bool();
      case BYTES -> r.bytes();
      case TIMESTAMP -> r.timestamp();
      case DURATION -> r.duration();
      case DATE -> r.date();
      case TIME -> r.time();
      case MONEY -> r.money();
      case JSON -> r.json();
      case NULL -> throw new IllegalStateException("Null is no type of its own");
    };
  }

  private static RecordValue readRecord(Node n, Reader r) {
    r.record(n.fields.length, n.name);
    var values = new Object[n.fields.length];
    for (int i : n.wire) {
      Node.Field f = n.fields[i];
      if (f.hasDefault && r.nil()) {
        values[i] = f.defaultValue;
        continue;
      }
      try {
        values[i] = read(f.type, r);
      } catch (EncodeException e) {
        throw e.at(place(n, f));
      }
    }
    return new RecordValue(values);
  }

  static void write(Node n, Writer w, Object v) {
    switch (n.kind) {
      case PRIM -> writePrim(n, w, v);
      case NULLABLE -> {
        if (v == null) w.nil();
        else write(n.elem, w, v);
      }
      case LIST -> {
        if (!(v instanceof List<?> list)) throw notA(n, v);
        w.arrayLen(list.size());
        int i = 0;
        for (Object x : list) {
          try {
            write(n.elem, w, x);
          } catch (EncodeException e) {
            throw e.at("[" + i + "]");
          }
          i++;
        }
      }
      case MAP -> {
        if (!(v instanceof List<?> entries)) throw notA(n, v);
        w.mapLen(entries.size());
        for (Object x : entries) {
          if (!(x instanceof Entry(Object key, Object value))) throw notA(n, v);
          write(n.key, w, key);
          try {
            write(n.elem, w, value);
          } catch (EncodeException e) {
            throw e.at("[" + key + "]");
          }
        }
      }
      case RECORD -> {
        if (!(v instanceof RecordValue rec)) throw notA(n, v);
        writeRecord(n, w, rec);
      }
      case ENUM -> {
        if (!(v instanceof CaseValue c)) throw notA(n, v);
        Node record = caseOf(n, c);
        if (record == null) w.integer(c.index());
        else {
          w.arrayLen(2);
          w.integer(c.index());
          writeRecord(record, w, c.fields());
        }
      }
      case UNION -> {
        if (v == null && n.nullable) {
          w.nil();
          return;
        }
        if (!(v instanceof MemberValue m)) throw notA(n, v);
        Node member = memberOf(n, m);
        w.arrayLen(2);
        w.integer(m.index());
        try {
          write(member, w, m.value());
        } catch (EncodeException e) {
          throw e.at(n.name);
        }
      }
    }
  }

  private static void writePrim(Node n, Writer w, Object v) {
    switch (n.prim) {
      case STR -> w.str(held(n, v, String.class));
      case INT -> w.integer(held(n, v, Long.class));
      case NUM -> w.num(held(n, v, BigDecimal.class));
      case BOOL -> w.bool(held(n, v, Boolean.class));
      case BYTES -> w.bytes(held(n, v, byte[].class));
      case TIMESTAMP -> w.timestamp(held(n, v, Instant.class));
      case DURATION -> w.duration(held(n, v, Duration.class));
      case DATE -> w.date(held(n, v, LocalDate.class));
      case TIME -> w.time(held(n, v, LocalTime.class));
      case MONEY -> w.money(held(n, v, Money.class));
      case JSON -> w.json(held(n, v, Json.class));
      case NULL -> throw new IllegalStateException("Null is no type of its own");
    }
  }

  private static void writeRecord(Node n, Writer w, RecordValue rec) {
    sameCount(n, rec);
    w.arrayLen(n.fields.length);
    for (int i : n.wire) {
      Node.Field f = n.fields[i];
      try {
        write(f.type, w, rec.fields().get(i));
      } catch (EncodeException e) {
        throw e.at(place(n, f));
      }
    }
  }
}
