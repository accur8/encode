package io.accur8.encode;

import static io.accur8.encode.Schema.lower;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Rewrites a message written in the msgpack form of one schema, the writer's, into the msgpack form of another, the
 * reader's (spec/README.md, section 10). The reader's generated code, or the reader's Schema, then reads the rewritten
 * message as one written under the reader's own schema. As the Go library's Transcoder.
 *
 * <p>The constructor compares the two schemas once and refuses a pair it cannot rewrite, naming the type and the field.
 * transcode then follows that plan for each message:
 *
 * <ul>
 *   <li>a field is matched by name, or by an alias on either side, so fields can be added, dropped, moved and renamed
 *       under an alias;
 *   <li>a field the reader has and the writer does not is given the reader's default, or null when the field is
 *       nullable;
 *   <li>a field the writer has and the reader does not is passed over;
 *   <li>an enum's case and a union's member are matched by name, so cases and members can be added;
 *   <li>a part whose canonical text is the same in both schemas is copied as bytes.
 * </ul>
 *
 * What the plan refuses: a field the reader needs with no default and not nullable, a field whose type changed, and a
 * field that was nullable for the writer and is not for the reader. What transcode refuses, at the message: a case or a
 * member the writer has and the reader does not, when the message holds one.
 */
public final class Transcoder {
  // null: the two schemas have one hash
  private final Plan root;

  /** What the transcoder holds, in proportion: the sizes of the two schemas and of the plan. */
  final long size;

  /**
   * How many steps two schemas may take to compare, for each byte their text may be long. A step is a type met or a byte of
   * a name compared, and a part of the plan is PART_STEPS of them. Each pair of types is compared apart from the others, and
   * two schemas that hold themselves can have as many pairs as the one's types times the other's.
   */
  private static final int PLAN_STEPS = 64;

  private static final long PART_STEPS = 32;

  /**
   * The writer's defaults that transcode puts in the place of nils may come to DEFAULTS_BYTES bytes in a message, and
   * DEFAULTS_PER_BYTE more for each byte of the message: a nil is one byte, and a default as long as the schema's text may
   * be.
   */
  private static final long DEFAULTS_BYTES = 1 << 20;

  private static final long DEFAULTS_PER_BYTE = 16;

  /**
   * The plan that rewrites messages of the writer's schema into the reader's; an EncodeException for a pair it cannot
   * rewrite. What the two schemas may take to compare goes by the maxSchemaText of MarshalContext.SHARED.
   */
  public Transcoder(Schema writer, Schema reader) {
    this(writer, reader, MarshalContext.SHARED.maxSchemaText());
  }

  Transcoder(Schema writer, Schema reader, int maxText) {
    var planner = new Planner(PLAN_STEPS * maxText);
    root = writer.hashHex().equals(reader.hashHex()) ? null : planner.plan(writer.root, reader.root);
    size = writer.size + reader.size + planner.parts * PART_STEPS;
  }

  /**
   * One message of the writer's schema in the reader's. A message of two schemas with one hash is answered as it is.
   */
  public byte[] transcode(byte[] msg) {
    return transcode(msg, MarshalContext.SHARED.maxDepth());
  }

  byte[] transcode(byte[] msg, int limit) {
    if (root == null) return msg;
    var r = new Reader(msg, limit);
    var w = new Writer(new Buf(msg.length));
    w.room = new DefaultsRoom(DEFAULTS_BYTES + DEFAULTS_PER_BYTE * msg.length, "the writer's defaults are longer than the limit of %d bytes in this message");
    root.run(r, w);
    r.done();
    return w.toByteArray();
  }

  private enum Step {
    /** The two types are one on the wire: the value is copied as bytes. */
    COPY, NULLABLE, LIST, MAP, RECORD, ENUM, UNION
  }

  private static String describe(Node n) {
    return n.kind == Node.Kind.PRIM ? n.prim.word() : n.name;
  }

  /** Reads past one value and writes its bytes as they are. */
  private static void copy(Reader r, Writer w) {
    int start = r.i;
    r.skip();
    w.buf.put(r.b, start, r.i - start);
  }

  /**
   * One field of the reader's record: the writer's field at position {@code from} in the writer's msgpack form, read by
   * {@code plan}; or, with from -1, null, which the reader reads as the field's default or as null.
   */
  private record FieldPlan(int from, Plan plan, Node.Field writerField, String place) {}

  /** How one value of the writer's type becomes a value of the reader's type. */
  private static final class Plan {
    final Node writer;
    final Node reader;
    Step step = Step.COPY;
    Plan elem; // NULLABLE's type, LIST's element, MAP's value
    FieldPlan[] fields; // RECORD, in the order of the reader's msgpack form
    int[] to; // ENUM and UNION: for each of the writer's cases or members, the reader's, or -1
    Plan[] parts; // ENUM: a case's fields, null when the reader's case takes none. UNION: the members.

    Plan(Node writer, Node reader) {
      this.writer = writer;
      this.reader = reader;
    }

    /** Reads one value of the writer's type from r and writes the reader's form of the value to w. */
    void run(Reader r, Writer w) {
      switch (step) {
        case COPY -> {
          try {
            copy(r, w);
          } catch (EncodeException e) {
            throw e.at(describe(writer));
          }
        }
        case NULLABLE -> {
          if (r.nil()) w.nil();
          else elem.run(r, w);
        }
        case LIST, MAP -> runElements(r, w);
        case RECORD -> runRecord(r, w);
        case ENUM -> runEnum(r, w);
        case UNION -> runUnion(r, w);
      }
    }

    private void runElements(Reader r, Writer w) {
      boolean map = step == Step.MAP;
      int count;
      try {
        count = map ? r.mapLen() : r.arrayLen();
      } catch (EncodeException e) {
        throw e.at(describe(writer));
      }
      if (map) w.mapLen(count);
      else w.arrayLen(count);
      for (int k = 0; k < count; k++) {
        if (map) copy(r, w);
        try {
          elem.run(r, w);
        } catch (EncodeException e) {
          throw e.at("[" + k + "]");
        }
      }
    }

    private void runRecord(Reader r, Writer w) {
      r.record(writer.fields.length, writer.name);
      int depth = r.depth();
      // Where each of the writer's fields starts: the reader's order is not the writer's.
      var starts = new int[writer.fields.length];
      for (int k = 0; k < starts.length; k++) {
        starts[k] = r.i;
        try {
          r.skip();
        } catch (EncodeException e) {
          throw e.at(writer.name + "." + writer.fields[writer.wire[k]].name);
        }
      }
      w.arrayLen(fields.length);
      for (FieldPlan f : fields) {
        if (f.from < 0) {
          w.nil();
          continue;
        }
        // A reader of its own at the field's place, as deep as the field is: r has read past the whole record.
        var field = r.inner(r.b, starts[f.from], depth);
        try {
          if (f.writerField.hasDefault && field.nil()) {
            // A nil for a field with a default is the writer's default (spec/README.md, section 3), which may not be
            // the reader's: the writer's default, in the writer's form, is rewritten in its place.
            var d = new Writer();
            Values.write(f.writerField.type, d, f.writerField.defaultValue);
            w.room.take(d.buf.length());
            field = r.inner(d.toByteArray(), 0, depth);
          }
          f.plan.run(field, w);
        } catch (EncodeException e) {
          throw e.at(f.place);
        }
      }
    }

    private void runEnum(Reader r, Writer w) {
      boolean tagged = r.isArray();
      String what = tagged ? "a case with fields" : "a case without fields";
      int i = Values.index(writer, r, tagged, writer.caseRecords.length, what);
      if ((writer.caseRecords[i] != null) != tagged) throw Encode.noCase(writer.name, i, what);
      String name = writer.caseNames.get(i);
      int j = to[i];
      if (j < 0) throw new EncodeException(writer.name + ": the writer's case " + name + " is not a case of the reader's " + reader.name);
      if (reader.caseRecords[j] == null) {
        if (tagged) {
          try {
            r.skip();
          } catch (EncodeException e) {
            throw e.at(writer.name + "." + name);
          }
        }
        w.integer(j);
      } else {
        w.arrayLen(2);
        w.integer(j);
        // A writer's case with no fields: an empty record stands for them, which is not the message's and is no level
        // of it.
        parts[i].run(tagged ? r : new Reader(new byte[] {(byte) 0x90}), w);
      }
    }

    private void runUnion(Reader r, Writer w) {
      if (writer.nullable && r.nil()) {
        w.nil();
        return;
      }
      int i = Values.index(writer, r, true, writer.members.length, "a member");
      int j = to[i];
      if (j < 0)
        throw new EncodeException(writer.name + ": the writer's member " + writer.memberNames.get(i) + " is not a member of the reader's " + reader.name);
      w.arrayLen(2);
      w.integer(j);
      try {
        parts[i].run(r, w);
      } catch (EncodeException e) {
        throw e.at(writer.name);
      }
    }
  }

  private static final class Planner {
    // Node has no equals of its own, so a Pair is of two nodes by identity.
    private record Pair(Node writer, Node reader) {}

    private final Map<Pair, Plan> plans = new HashMap<>();
    private final int limit;
    private long room; // the steps left
    /** The plans, and the fields, the cases and the members in them. */
    long parts = 0;
    private int open = 0; // the plans being made, each inside the one before
    // the records and enums open in the two types being compared, outermost first, and how many types are open there, those
    // with no name too
    private final ArrayList<Node> openWriter = new ArrayList<>();
    private final ArrayList<Node> openReader = new ArrayList<>();
    private int comparing = 0;

    /** limit: the steps the plan may take. */
    Planner(int limit) {
      this.limit = limit;
      this.room = limit;
    }

    /**
     * Whether two types have one canonical text, each standing alone: then they are one on the wire. Neither text is made,
     * and the first difference ends the comparing, as no room for a step does.
     */
    private boolean same(Node w, Node r) {
      room--;
      if (room < 0 || w.kind != r.kind) return false;
      if (comparing == Schema.MAX_OPEN_TYPES) throw Schema.tooManyOpen();
      comparing++;
      boolean is = switch (w.kind) {
        case PRIM -> w.prim == r.prim;
        case LIST, NULLABLE -> same(w.elem, r.elem);
        case MAP -> same(w.key, r.key) && same(w.elem, r.elem);
        case UNION -> sameMembers(w, r);
        case RECORD, ENUM -> sameNamed(w, r);
      };
      comparing--;
      return is;
    }

    private boolean sameNamed(Node w, Node r) {
      int out = TextWriter.outward(openWriter, w);
      int other = TextWriter.outward(openReader, r);
      if (out >= 0 || other >= 0) return out == other;
      openWriter.add(w);
      openReader.add(r);
      boolean is = w.kind == Node.Kind.RECORD ? sameFields(w, r) : sameCases(w, r);
      openWriter.removeLast();
      openReader.removeLast();
      return is;
    }

    private boolean sameName(String w, String r) {
      room -= TextWriter.utf8Length(w);
      return w.equals(r);
    }

    private boolean sameMembers(Node w, Node r) {
      if (w.nullable != r.nullable || w.members.length != r.members.length) return false;
      for (int i = 0; i < w.members.length; i++)
        if (!sameName(lower(w.memberNames.get(i)), lower(r.memberNames.get(i))) || !same(w.members[i], r.members[i])) return false;
      return true;
    }

    private boolean sameFields(Node w, Node r) {
      if (w.wire.length != r.wire.length) return false;
      for (int i = 0; i < w.wire.length; i++) {
        Node.Field wf = w.fields[w.wire[i]];
        Node.Field rf = r.fields[r.wire[i]];
        if (wf.hasDefault != rf.hasDefault || !sameName(wf.lower, rf.lower) || !same(wf.type, rf.type)) return false;
      }
      return true;
    }

    private boolean sameCases(Node w, Node r) {
      if (w.caseRecords.length != r.caseRecords.length) return false;
      for (int i = 0; i < w.caseRecords.length; i++) {
        Node wk = w.caseRecords[i];
        Node rk = r.caseRecords[i];
        if ((wk == null) != (rk == null) || !sameName(lower(w.caseNames.get(i)), lower(r.caseNames.get(i)))) return false;
        if (wk != null && !sameFields(wk, rk)) return false;
      }
      return true;
    }

    /** Counts a plan of so many parts, and refuses one there is no room for. */
    private void takes(int n) {
      parts += n;
      room -= n * PART_STEPS;
      if (room < 0) throw new EncodeException("the two schemas take more than the limit of " + limit + " steps to compare");
    }

    Plan plan(Node w, Node r) {
      var key = new Pair(w, r);
      Plan held = plans.get(key);
      if (held != null) return held;
      boolean is = same(w, r);
      takes(1 + w.byLower.size() + r.byLower.size() + w.caseRecords.length + r.caseRecords.length + w.members.length + r.members.length);
      var p = new Plan(w, r);
      // A plan is in the map before its parts are made, so a type that holds itself finds its own plan. A pair that is
      // refused ends the Planner, so a plan half made is never used.
      plans.put(key, p);
      if (!is) {
        if (open == Schema.MAX_OPEN_TYPES) throw Schema.tooManyOpen();
        open++;
        fill(p, w, r);
        open--;
      }
      return p;
    }

    private Plan planAt(String place, Node w, Node r) {
      try {
        return plan(w, r);
      } catch (EncodeException e) {
        throw e.at(place);
      }
    }

    private static EncodeException changed(Node w, Node r) {
      return new EncodeException("the writer's type is " + describe(w) + " and the reader's is " + describe(r));
    }

    private static EncodeException mayBeNull(Node w, Node r) {
      return new EncodeException("the writer's type is " + describe(w) + ", which may be null, and the reader's is " + describe(r) + ", which may not");
    }

    private void fill(Plan p, Node w, Node r) {
      if (r.kind == Node.Kind.NULLABLE) {
        p.step = Step.NULLABLE;
        // A type that is nullable for the reader and not for the writer: the writer's value as it is.
        p.elem = plan(w.kind == Node.Kind.NULLABLE ? w.elem : w, r.elem);
        return;
      }
      if (w.kind == Node.Kind.NULLABLE) throw r.mayBeNull() ? changed(w, r) : mayBeNull(w, r);
      if (w.kind != r.kind) throw changed(w, r);
      switch (w.kind) {
        case LIST -> {
          p.step = Step.LIST;
          p.elem = plan(w.elem, r.elem);
        }
        case MAP -> {
          if (w.key.prim != r.key.prim) throw changed(w, r);
          p.step = Step.MAP;
          p.elem = plan(w.elem, r.elem);
        }
        case RECORD -> {
          p.step = Step.RECORD;
          p.fields = fields(w, r);
        }
        case ENUM -> {
          p.step = Step.ENUM;
          fillEnum(p, w, r);
        }
        case UNION -> {
          p.step = Step.UNION;
          fillUnion(p, w, r);
        }
        case PRIM, NULLABLE -> throw changed(w, r); // two prims of different texts are different prims
      }
    }

    /** A field's names in lower case: the name and the aliases. */
    private static List<String> names(Node.Field f) {
      var out = new ArrayList<String>();
      out.add(f.lower);
      out.addAll(f.aliases);
      return out;
    }

    private FieldPlan[] fields(Node w, Node r) {
      // The writer's fields by each of their names, at their positions in the writer's msgpack form. A record's names
      // are distinct, so each name is one field's.
      var position = new HashMap<String, Integer>();
      for (int at = 0; at < w.wire.length; at++) for (String name : names(w.fields[w.wire[at]])) position.put(name, at);
      // For each of the writer's positions, the reader's field that matched the field there.
      var claimed = new HashMap<Integer, Node.Field>();
      var out = new FieldPlan[r.wire.length];
      for (int k = 0; k < out.length; k++) {
        Node.Field rf = r.fields[r.wire[k]];
        String place = r.name + "." + rf.name;
        // The writer's fields that share a name with rf (spec/README.md, section 12), in the order of the writer's text.
        var matches = new TreeSet<Integer>();
        for (String name : names(rf)) if (position.containsKey(name)) matches.add(position.get(name));
        if (matches.size() > 1) {
          var two = matches.stream().limit(2).map(at -> w.fields[w.wire[at]].name).toList();
          throw new EncodeException(r.name + ": the reader's " + rf.name + " matches two of the writer's fields, " + two.get(0) + " and " + two.get(1));
        }
        if (matches.isEmpty()) {
          if (!rf.hasDefault && !rf.type.mayBeNull())
            throw new EncodeException(r.name + ": the reader needs " + rf.name + ", the writer's schema has no " + rf.name + ", and " + rf.name + " has no default");
          out[k] = new FieldPlan(-1, null, null, place);
          continue;
        }
        int from = matches.first();
        Node.Field wf = w.fields[w.wire[from]];
        Node.Field other = claimed.putIfAbsent(from, rf);
        if (other != null)
          throw new EncodeException(r.name + ": the writer's " + wf.name + " matches two of the reader's fields, " + other.name + " and " + rf.name);
        out[k] = new FieldPlan(from, planAt(place, wf.type, rf.type), wf, place);
      }
      return out;
    }

    /** For each of the writer's names, the place of the same name among the reader's, or -1. */
    private static int[] matched(List<String> writer, List<String> reader) {
      var byName = new HashMap<String, Integer>();
      for (int i = 0; i < reader.size(); i++) byName.put(lower(reader.get(i)), i);
      return writer.stream().mapToInt(name -> byName.getOrDefault(lower(name), -1)).toArray();
    }

    private void fillEnum(Plan p, Node w, Node r) {
      p.to = matched(w.caseNames, r.caseNames);
      p.parts = new Plan[p.to.length];
      // A case's fields are not a type of their own: the plan of them is not counted as open beside the enum's.
      open--;
      for (int i = 0; i < p.to.length; i++) {
        Node rk = p.to[i] < 0 ? null : r.caseRecords[p.to[i]];
        if (rk == null) continue;
        Node wk = w.caseRecords[i];
        // A writer's case with no fields: each of the reader's fields is given its default or null.
        p.parts[i] = plan(wk != null ? wk : new Node(Node.Kind.RECORD, w.name + "." + w.caseNames.get(i)), rk);
      }
      open++;
    }

    private void fillUnion(Plan p, Node w, Node r) {
      if (w.nullable && !r.nullable) throw mayBeNull(w, r);
      p.to = matched(w.memberNames, r.memberNames);
      p.parts = new Plan[p.to.length];
      for (int i = 0; i < p.to.length; i++) {
        int j = p.to[i];
        if (j >= 0) p.parts[i] = planAt(r.name + "." + r.memberNames.get(j), w.members[i], r.members[j]);
      }
    }
  }
}
