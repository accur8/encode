package io.accur8.encode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Reads and writes the values of one type with no generated code: the type's Descriptor, compiled. Values says how a
 * value of each type is held.
 */
public final class Schema {
  final Node root;
  private final String canonicalText;
  private final byte[] hash;
  private final String hashHex;

  Schema(Node root) {
    this.root = root;
    this.canonicalText = textOf(root);
    try {
      this.hash = MessageDigest.getInstance("SHA-256").digest(canonicalText.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e); // every JDK has SHA-256
    }
    this.hashHex = HexFormat.of().formatHex(hash);
  }

  /** The type's canonical text (spec/README.md, section 2). */
  public String canonicalText() {
    return canonicalText;
  }

  /** The type's schema hash: the SHA-256 of the canonical text. */
  public byte[] hash() {
    return hash.clone();
  }

  /** The schema hash as 64 hex digits. */
  public String hashHex() {
    return hashHex;
  }

  /** One value from JSON text. A name a record does not have is refused. */
  public Object decodeJson(byte[] text) {
    return decodeJson(text, false);
  }

  /** One value from JSON text. passUnknown: a name a record does not have is read past. */
  public Object decodeJson(byte[] text, boolean passUnknown) {
    return decodeJson(text, passUnknown, MarshalContext.SHARED.maxDepth());
  }

  Object decodeJson(byte[] text, boolean passUnknown, int limit) {
    var r = new JsonReader(text, passUnknown, limit);
    Object v = Values.readJson(root, r);
    r.done();
    return v;
  }

  /** The value in the JSON form. */
  public byte[] encodeJson(Object v) {
    var w = new JsonWriter();
    Values.writeJson(root, w, v);
    return w.toByteArray();
  }

  /** One value from the msgpack form. */
  public Object decode(byte[] b) {
    return decode(b, MarshalContext.SHARED.maxDepth());
  }

  Object decode(byte[] b, int limit) {
    var r = new Reader(b, limit);
    Object v = Values.read(root, r);
    r.done();
    return v;
  }

  /** The value in the msgpack form. */
  public byte[] encode(Object v) {
    var w = new Writer();
    Values.write(root, w, v);
    return w.toByteArray();
  }

  /** Checks a Descriptor and makes the Schema of the Descriptor's root. */
  public static Schema compile(Descriptor d) {
    return new Schema(new Compiler(d).root());
  }

  /**
   * Reads a descriptor in the JSON form and compiles it, and refuses one whose schema hash is not {@code hash} (64 hex
   * digits): a descriptor is trusted for the hash it says it has only when it has that hash. As the Go library's
   * CompileDescriptorJSON.
   */
  public static Schema compileDescriptorJson(byte[] text, String hash) {
    Schema s;
    try {
      s = compile(DescriptorMessage.readJson(text));
    } catch (EncodeException e) {
      throw e.at("the descriptor");
    }
    if (!s.hashHex.equals(hash)) throw new EncodeException("the descriptor has the schema hash " + s.hashHex + ", not " + hash);
    return s;
  }

  /** The canonical text of a type, standing alone. */
  static String textOf(Node n) {
    var b = new StringBuilder();
    writeText(b, n, new ArrayDeque<>());
    return b.toString();
  }

  static String lower(String s) {
    return s.toLowerCase(Locale.ROOT);
  }

  /** Writes a node's canonical text. open: the records and enums being written, innermost first. */
  private static void writeText(StringBuilder b, Node n, Deque<Node> open) {
    switch (n.kind) {
      case PRIM -> b.append(lower(n.name));
      case LIST -> {
        b.append('[');
        writeText(b, n.elem, open);
        b.append(']');
      }
      case MAP -> {
        b.append("map[");
        writeText(b, n.key, open);
        b.append(',');
        writeText(b, n.elem, open);
        b.append(']');
      }
      case NULLABLE -> {
        writeText(b, n.elem, open);
        b.append("|null");
      }
      case UNION -> {
        for (int i = 0; i < n.members.length; i++) {
          if (i > 0) b.append('|');
          Node m = n.members[i];
          String name = n.memberNames.get(i);
          // A type over Str is a member by the type's own name.
          if (m.kind != Node.Kind.PRIM || !name.equalsIgnoreCase(m.prim.word())) b.append(lower(name)).append('=');
          writeText(b, m, open);
        }
        if (n.nullable) b.append("|null");
      }
      case RECORD, ENUM -> {
        int at = 0;
        for (Node o : open) {
          if (o == n) {
            b.append('^').append(at);
            return;
          }
          at++;
        }
        open.push(n);
        if (n.kind == Node.Kind.RECORD) {
          b.append("record{");
          writeFields(b, n, open);
        } else {
          b.append("enum{");
          for (int i = 0; i < n.caseRecords.length; i++) {
            if (i > 0) b.append(',');
            b.append(lower(n.caseNames.get(i)));
            if (n.caseRecords[i] != null) {
              b.append('(');
              // A case's fields are not a record of their own in the text: ^n counts the enum.
              writeFields(b, n.caseRecords[i], open);
              b.append(')');
            }
          }
        }
        b.append('}');
        open.pop();
      }
    }
  }

  private static void writeFields(StringBuilder b, Node n, Deque<Node> open) {
    for (int at = 0; at < n.wire.length; at++) {
      Node.Field f = n.fields[n.wire[at]];
      if (at > 0) b.append(',');
      b.append(f.lower);
      if (f.hasDefault) b.append('?');
      b.append(':');
      writeText(b, f.type, open);
    }
  }
}
