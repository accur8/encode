package io.accur8.encode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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

  /**
   * How many types may be open at once, a type being open while the types inside it are compiled or written: the compiler,
   * the writer of the text and a transcoder's planner call themselves for each. The same in every library (spec/README.md,
   * section 8).
   */
  static final int MAX_OPEN_TYPES = 64;

  /**
   * How many bytes long a declared type's name may be: the name is in the name of each list, Map and T? of the type, and
   * of each of an enum's cases.
   */
  static final int MAX_TYPE_NAME = 256;

  /**
   * How many levels deep a descriptor may nest as a message, in either form, and a default with each record in it filled,
   * whatever the context's maxDepth: a caller of a server sends a descriptor, and it is read on a thread's stack. Only
   * a type written inside another nests a descriptor, as a list of lists does, and not one that is named: a descriptor
   * with every type named is some 15 levels.
   */
  static final int MAX_DESCRIPTOR_DEPTH = 100;

  /**
   * The bytes the schema is made from, its canonical text and its descriptor in JSON: what it takes to hold is in
   * proportion.
   */
  final long size;

  private Schema(Node root, int maxText, int descriptorBytes) {
    this.root = root;
    var w = new TextWriter(maxText);
    try {
      w.write(root);
    } catch (EncodeException e) {
      throw e.at(root.name);
    }
    this.canonicalText = w.text();
    this.size = (long) w.length() + descriptorBytes;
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

  /**
   * Checks a Descriptor and makes the Schema of the Descriptor's root. The schema is held to the maxSchemaText of
   * MarshalContext.SHARED.
   */
  public static Schema compile(Descriptor d) {
    return compile(d, MarshalContext.SHARED.maxSchemaText(), 0);
  }

  /** descriptorBytes: the length of the descriptor in JSON, 0 when it was not read from there. */
  static Schema compile(Descriptor d, int maxText, int descriptorBytes) {
    return new Schema(new Compiler(d, maxText).root(), maxText, descriptorBytes);
  }

  static EncodeException tooManyOpen() {
    return new EncodeException("the types nest deeper than the limit of " + MAX_OPEN_TYPES);
  }

  /**
   * Reads a descriptor in the JSON form and compiles it, and refuses one whose schema hash is not {@code hash} (64 hex
   * digits): a descriptor is trusted for the hash it says it has only when it has that hash. As the Go library's
   * CompileDescriptorJSON.
   */
  public static Schema compileDescriptorJson(byte[] text, String hash) {
    return compileDescriptorJson(text, hash, MarshalContext.SHARED.maxSchemaText());
  }

  static Schema compileDescriptorJson(byte[] text, String hash, int maxText) {
    Schema s;
    try {
      s = compile(DescriptorMessage.readJson(text), maxText, text.length);
    } catch (EncodeException e) {
      throw e.at("the descriptor");
    }
    if (!s.hashHex.equals(hash)) throw new EncodeException("the descriptor has the schema hash " + s.hashHex + ", not " + hash);
    return s;
  }

  static String lower(String s) {
    return s.toLowerCase(Locale.ROOT);
  }
}
