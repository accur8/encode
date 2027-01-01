package io.accur8.encode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Written by hand in the shape codecgen_java.cp is to write (README.md, "A generated message"), to hold the library to
 * what generated code needs:
 *
 * <pre>
 *   enum Outcome { Ok, Failed(reason: Str, code: Int) }           -- code has the alias status
 *   type Order = { id: Str, note: Str?, qty: Int = 7, outcome: Outcome, past: [Outcome], default: Bool }   -- id: uid
 * </pre>
 */
final class Orders {
  private Orders() {}

  record Order(String id, Optional<String> note, long qty, Outcome outcome, List<Outcome> past, boolean default_) {
    static final String DESCRIPTOR = """
        {"types":[{"name":"Order","is":{"case":"Record","fields":[{"name":"id","type":"Str","default":null,"aliases":["uid"]},\
        {"name":"note","type":{"case":"Union","members":["Str","Null"]},"default":null,"aliases":null},\
        {"name":"qty","type":"Int","default":{"value":7},"aliases":null},\
        {"name":"outcome","type":{"case":"Named","name":"Outcome"},"default":null,"aliases":null},\
        {"name":"past","type":{"case":"List","of":{"case":"Named","name":"Outcome"}},"default":null,"aliases":null},\
        {"name":"default","type":"Bool","default":null,"aliases":null}]}},\
        {"name":"Outcome","is":{"case":"Enum","cases":[{"name":"Ok","fields":null},\
        {"name":"Failed","fields":[{"name":"reason","type":"Str","default":null,"aliases":null},\
        {"name":"code","type":"Int","default":null,"aliases":["status"]}]}]}}],"root":{"case":"Named","name":"Order"}}""";
    static final String SCHEMA = Schema.compile(DescriptorMessage.readJson(Testing.utf8(DESCRIPTOR))).hashHex();
    static final Codec<Order> CODEC =
        new Codec<>("Order", SCHEMA, Order::write, Order::read, Order::writeJson, Order::readJson, "{}", DESCRIPTOR);

    private static final byte[] KEY0 = JsonWriter.member("id"), NAME0 = JsonReader.name("id"), ALIAS0_0 = JsonReader.name("uid");
    private static final byte[] KEY1 = JsonWriter.member("note"), NAME1 = JsonReader.name("note");
    private static final byte[] KEY2 = JsonWriter.member("qty"), NAME2 = JsonReader.name("qty");
    private static final byte[] KEY3 = JsonWriter.member("outcome"), NAME3 = JsonReader.name("outcome");
    private static final byte[] KEY4 = JsonWriter.member("past"), NAME4 = JsonReader.name("past");
    private static final byte[] KEY5 = JsonWriter.member("default"), NAME5 = JsonReader.name("default");

    static void write(Writer w, Order m) {
      String at = null;
      try {
        w.arrayLen(6);
        at = "Order.default"; w.bool(m.default_);
        at = "Order.id"; w.str(m.id);
        at = "Order.note"; if (m.note.isPresent()) w.str(m.note.get()); else w.nil();
        at = "Order.outcome"; Outcome.write(w, m.outcome);
        at = "Order.past"; w.arrayLen(m.past.size()); for (var e0 : m.past) Outcome.write(w, e0);
        at = "Order.qty"; w.integer(m.qty);
      } catch (EncodeException e) { throw e.at(at); }
    }

    static Order read(Reader r) {
      String at = null;
      try {
        r.record(6, "Order");
        at = "Order.default"; var v5 = r.bool();
        at = "Order.id"; var v0 = r.str();
        at = "Order.note"; var v1 = r.nil() ? Optional.<String>empty() : Optional.of(r.str());
        at = "Order.outcome"; var v3 = Outcome.read(r);
        at = "Order.past"; int n4 = r.arrayLen(); var v4 = new ArrayList<Outcome>(n4);
        for (int i0 = 0; i0 < n4; i0++) {
          // The Schema says the element's place; so does this hand-written codec, to be held to its words.
          try { v4.add(Outcome.read(r)); } catch (EncodeException e) { throw e.at("[" + i0 + "]"); }
        }
        at = "Order.qty"; var v2 = r.nil() ? 7 : r.integer();
        return new Order(v0, v1, v2, v3, List.copyOf(v4), v5);
      } catch (EncodeException e) { throw e.at(at); }
    }

    static void writeJson(JsonWriter w, Order m) {
      String at = null;
      try {
        w.raw('{');
        w.field(true, KEY0); at = "Order.id"; w.str(m.id);
        w.field(false, KEY1); at = "Order.note"; if (m.note.isPresent()) w.str(m.note.get()); else w.nul();
        w.field(false, KEY2); at = "Order.qty"; w.integer(m.qty);
        w.field(false, KEY3); at = "Order.outcome"; Outcome.writeJson(w, m.outcome);
        w.field(false, KEY4); at = "Order.past"; w.raw('['); boolean f0 = true;
        for (var e0 : m.past) { if (!f0) w.raw(','); f0 = false; Outcome.writeJson(w, e0); }
        w.raw(']');
        w.field(false, KEY5); at = "Order.default"; w.bool(m.default_);
        w.raw('}');
      } catch (EncodeException e) { throw e.at(at); }
    }

    static Order readJson(JsonReader r) {
      String v0 = null; boolean s0 = false;
      Optional<String> v1 = Optional.empty(); boolean s1 = false;
      long v2 = 7; boolean s2 = false;
      Outcome v3 = null; boolean s3 = false;
      List<Outcome> v4 = null; boolean s4 = false;
      boolean v5 = false; boolean s5 = false;
      String at = "Order";
      try {
        r.objectOpen();
        for (boolean first = true; r.nextKey(first); first = false) {
          at = null; // the errors of a field met twice and of an unknown name say their place
          if (r.keyIs(NAME0) || r.keyIs(ALIAS0_0)) { if (s0) throw Encode.jsonTwice("Order.id"); s0 = true; at = "Order.id"; v0 = r.str(); }
          else if (r.keyIs(NAME1)) { if (s1) throw Encode.jsonTwice("Order.note"); s1 = true; at = "Order.note"; v1 = r.nul() ? Optional.empty() : Optional.of(r.str()); }
          else if (r.keyIs(NAME2)) { if (s2) throw Encode.jsonTwice("Order.qty"); s2 = true; at = "Order.qty"; v2 = r.integer(); }
          else if (r.keyIs(NAME3)) { if (s3) throw Encode.jsonTwice("Order.outcome"); s3 = true; at = "Order.outcome"; v3 = Outcome.readJson(r); }
          else if (r.keyIs(NAME4)) {
            if (s4) throw Encode.jsonTwice("Order.past");
            s4 = true; at = "Order.past"; r.arrayOpen(); var b0 = new ArrayList<Outcome>();
            for (boolean f0 = true; r.arrayMore(f0); f0 = false) b0.add(Outcome.readJson(r));
            v4 = List.copyOf(b0);
          }
          else if (r.keyIs(NAME5)) { if (s5) throw Encode.jsonTwice("Order.default"); s5 = true; at = "Order.default"; v5 = r.bool(); }
          else r.unknown("Order", "id, note, qty, outcome, past, default");
          at = "Order";
        }
      } catch (EncodeException e) { throw e.at(at); }
      if (!s0) throw Encode.jsonMissing("Order.id");
      if (!s3) throw Encode.jsonMissing("Order.outcome");
      if (!s4) throw Encode.jsonMissing("Order.past");
      if (!s5) throw Encode.jsonMissing("Order.default");
      return new Order(v0, v1, v2, v3, v4, v5);
    }
  }

  sealed interface Outcome {
    record Failed(String reason, long code) implements Outcome {}

    record Ok() implements Outcome {}

    List<String> NAMES = List.of("Failed", "Ok");
    byte[] KEY_FAILED0 = JsonWriter.member("reason"), NAME_FAILED0 = JsonReader.name("reason");
    byte[] KEY_FAILED1 = JsonWriter.member("code"), NAME_FAILED1 = JsonReader.name("code"), ALIAS_FAILED1_0 = JsonReader.name("status");

    static void write(Writer w, Outcome m) {
      switch (m) {
        case null -> throw Encode.noCaseSet("Outcome");
        case Failed c -> {
          String at = null;
          try {
            w.arrayLen(2); w.integer(0); w.arrayLen(2);
            at = "Outcome.Failed.code"; w.integer(c.code);
            at = "Outcome.Failed.reason"; w.str(c.reason);
          } catch (EncodeException e) { throw e.at(at); }
        }
        case Ok c -> w.integer(1);
      }
    }

    static Outcome read(Reader r) {
      String at = "Outcome";
      try {
        if (!r.isArray()) {
          long i = r.integer();
          at = null;
          if (i == 1) return new Ok();
          throw Encode.noCase("Outcome", i, "a case without fields");
        }
        long i = r.tagged();
        at = null;
        if (i != 0) throw Encode.noCase("Outcome", i, "a case with fields");
        r.record(2, "Outcome.Failed");
        at = "Outcome.Failed.code"; var v1 = r.integer();
        at = "Outcome.Failed.reason"; var v0 = r.str();
        return new Failed(v0, v1);
      } catch (EncodeException e) { throw e.at(at); }
    }

    static void writeJson(JsonWriter w, Outcome m) {
      switch (m) {
        case null -> throw Encode.noCaseSet("Outcome");
        case Failed c -> {
          w.caseFields("Failed");
          int start = w.buf().length();
          w.raw('{');
          w.field(true, KEY_FAILED0); w.str(c.reason);
          w.field(false, KEY_FAILED1); w.integer(c.code);
          w.raw('}');
          w.caseEnd(start);
        }
        case Ok c -> w.str("Ok");
      }
    }

    static Outcome readJson(JsonReader r) {
      int tag = r.caseTag(NAMES, "Outcome");
      if (tag == 1) return new Ok();
      if (tag == -2) { r.skip(); return new Ok(); }
      if (tag == 0) throw Encode.jsonNoValue("Outcome.Failed");
      String v0 = null; boolean s0 = false;
      long v1 = 0; boolean s1 = false;
      String at = "Outcome.Failed";
      try {
        r.objectOpen();
        for (boolean first = true; r.nextKey(first); first = false) {
          at = null;
          if (r.keyIs(NAME_FAILED0)) { if (s0) throw Encode.jsonTwice("Outcome.Failed.reason"); s0 = true; at = "Outcome.Failed.reason"; v0 = r.str(); }
          else if (r.keyIs(NAME_FAILED1) || r.keyIs(ALIAS_FAILED1_0)) { if (s1) throw Encode.jsonTwice("Outcome.Failed.code"); s1 = true; at = "Outcome.Failed.code"; v1 = r.integer(); }
          else if (Encode.isCaseName(r)) { at = "Outcome.Failed"; r.skip(); }
          else r.unknown("Outcome.Failed", "reason, code");
          at = "Outcome.Failed";
        }
      } catch (EncodeException e) { throw e.at(at); }
      if (!s0) throw Encode.jsonMissing("Outcome.Failed.reason");
      if (!s1) throw Encode.jsonMissing("Outcome.Failed.code");
      return new Failed(v0, v1);
    }
  }
}
