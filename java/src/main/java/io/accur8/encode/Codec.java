package io.accur8.encode;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * How one message goes on the wire: what generated code states for each record of a model, as the Go library's
 * encode.Codec. write and read are the msgpack form, writeJson and readJson the JSON form.
 *
 * <p>A class and not a record: generated code in other repositories calls the constructor, and a member added later is
 * one more constructor beside it.
 */
public final class Codec<T> {
  private final String name;
  private final String schema;
  private final BiConsumer<Writer, T> write;
  private final Function<Reader, T> read;
  private final BiConsumer<JsonWriter, T> writeJson;
  private final Function<JsonReader, T> readJson;
  private final String jsonSchema;
  private final String descriptor;

  /**
   * @param name the message's name in the model, for an error to say; the name is not on the wire
   * @param schema the schema hash in hex (spec/README.md, section 2)
   * @param jsonSchema the message as a JSON Schema: {@code required} is the fields a writer must give, and a property's
   *     {@code default} is what the field is when the message leaves the field out
   * @param descriptor the message's descriptor in the JSON form (spec/README.md, section 8), what a reader that holds
   *     another schema of the message needs to transcode it (section 10); empty for a codec with none
   */
  public Codec(String name, String schema, BiConsumer<Writer, T> write, Function<Reader, T> read, BiConsumer<JsonWriter, T> writeJson,
      Function<JsonReader, T> readJson, String jsonSchema, String descriptor) {
    this.name = Objects.requireNonNull(name);
    this.schema = Objects.requireNonNull(schema);
    this.write = Objects.requireNonNull(write);
    this.read = Objects.requireNonNull(read);
    this.writeJson = Objects.requireNonNull(writeJson);
    this.readJson = Objects.requireNonNull(readJson);
    this.jsonSchema = Objects.requireNonNull(jsonSchema);
    this.descriptor = Objects.requireNonNull(descriptor);
  }

  public String name() {
    return name;
  }

  public String schema() {
    return schema;
  }

  public String jsonSchema() {
    return jsonSchema;
  }

  public String descriptor() {
    return descriptor;
  }

  @Override
  public String toString() {
    return "Codec(" + name + ", " + schema + ")";
  }

  /**
   * The Schema of the codec's descriptor. Refuses a codec with no descriptor, and a descriptor that does not compile or
   * does not have the codec's schema hash.
   */
  public Schema compileDescriptor() {
    return compileDescriptor(MarshalContext.SHARED.maxSchemaText());
  }

  Schema compileDescriptor(int maxText) {
    if (descriptor.isEmpty()) throw new EncodeException(name + ": the codec has no descriptor");
    return Schema.compileDescriptorJson(descriptorBytes(), schema, maxText);
  }

  /** The descriptor as the bytes an RPC header's requestDescriptor or responseDescriptor carries. */
  public byte[] descriptorBytes() {
    return descriptor.getBytes(StandardCharsets.UTF_8);
  }

  /** Writes m in msgpack to a writer that is under way. */
  public void write(Writer w, T m) {
    write.accept(w, m);
  }

  /** Reads one message in msgpack from a reader that is under way. */
  public T read(Reader r) {
    return read.apply(r);
  }

  /** Writes m in JSON to a writer that is under way. */
  public void writeJson(JsonWriter w, T m) {
    writeJson.accept(w, m);
  }

  /** Reads one message in JSON from a reader that is under way. */
  public T readJson(JsonReader r) {
    return readJson.apply(r);
  }

  /** m in msgpack. A message that holds an enum or a union with no case set cannot be written. */
  public byte[] encode(T m) {
    var w = new Writer();
    write.accept(w, m);
    return w.toByteArray();
  }

  /** The one message b holds, with nothing after the message. */
  public T decode(byte[] b) {
    return decode(b, MarshalContext.SHARED.maxDepth());
  }

  T decode(byte[] b, int limit) {
    var r = new Reader(b, limit);
    T m = read.apply(r);
    try {
      r.done();
    } catch (EncodeException e) {
      throw e.at(name);
    }
    return m;
  }

  /** m in JSON, in UTF-8. */
  public byte[] encodeJson(T m) {
    var w = new JsonWriter();
    writeJson.accept(w, m);
    return w.toByteArray();
  }

  /** The one message the JSON text b holds. A name the message does not have is refused. */
  public T decodeJson(byte[] b) {
    return decodeJson(b, false);
  }

  /** The one message the JSON text b holds. passUnknown: a name the message does not have is passed over. */
  public T decodeJson(byte[] b, boolean passUnknown) {
    var r = new JsonReader(b, passUnknown);
    T m = readJson.apply(r);
    try {
      r.done();
    } catch (EncodeException e) {
      throw e.at(name);
    }
    return m;
  }

  public T decodeJson(String text) {
    return decodeJson(text.getBytes(StandardCharsets.UTF_8));
  }

  /** The schema hash as the 32 bytes an RPC header carries. */
  public byte[] schemaBytes() {
    if (!schema.matches("[0-9a-f]{64}"))
      throw new IllegalStateException("the schema hash of " + name + " is not 64 hex digits: \"" + schema + "\"");
    return HexFormat.of().parseHex(schema);
  }
}
