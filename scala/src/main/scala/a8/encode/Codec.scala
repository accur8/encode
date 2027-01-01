package a8.encode

import java.nio.charset.StandardCharsets

/** How one message goes on the wire: what generated code states for each record of a model, as the Go library's
  * encode.Codec. write and read are the msgpack form, writeJson and readJson the JSON form.
  *
  * name: the message's name in the model, for an error to say; the name is not on the wire. schema: the schema
  * hash in hex (spec/README.md, section 2). jsonSchema: the message as a JSON Schema: `required` is the fields a
  * writer must give, and a property's `default` is what the field is when the message leaves the field out.
  * descriptor: the message's descriptor in the JSON form (spec/README.md, section 8), what a reader that holds
  * another schema of the message needs to transcode it (section 10); empty in a codec generated before
  * descriptors were.
  */
final case class Codec[T](
    name: String,
    schema: String,
    write: (Writer, T) => Unit,
    read: Reader => T,
    writeJson: (JsonWriter, T) => Unit,
    readJson: JsonReader => T,
    jsonSchema: String,
    descriptor: String = "") {

  /** The Schema of the codec's descriptor. Refuses a codec with no descriptor, and a descriptor that does not
    * compile or does not have the codec's schema hash.
    */
  def compileDescriptor(): Schema = compileDescriptor(MarshalContext.shared.maxSchemaText)

  private[encode] def compileDescriptor(maxText: Int): Schema = {
    if (descriptor.isEmpty) throw new EncodeException(s"$name: the codec has no descriptor")
    Schema.compileDescriptorJson(descriptor.getBytes(StandardCharsets.UTF_8), schema, maxText)
  }

  /** The descriptor as the bytes an RPC header's requestDescriptor or responseDescriptor carries. */
  def descriptorBytes: Array[Byte] = descriptor.getBytes(StandardCharsets.UTF_8)

  /** m in msgpack. A message that holds an enum or a union with no case set cannot be written. */
  def encode(m: T): Array[Byte] = { val w = new Writer; write(w, m); w.toByteArray }

  /** The one message b holds, with nothing after the message. */
  def decode(b: Array[Byte]): T = decode(b, MarshalContext.shared.maxDepth)

  private[encode] def decode(b: Array[Byte], limit: Int): T = {
    val r = new Reader(b, limit)
    val m = read(r)
    Encode.at(name)(r.done())
    m
  }

  /** m in JSON, in UTF-8. */
  def encodeJson(m: T): Array[Byte] = { val w = new JsonWriter; writeJson(w, m); w.toByteArray }

  /** The one message the JSON text b holds. passUnknown: whether a name the message does not have is passed over
    * or refused.
    */
  def decodeJson(b: Array[Byte], passUnknown: Boolean = false): T = {
    val r = new JsonReader(b, passUnknown)
    val m = readJson(r)
    Encode.at(name)(r.done())
    m
  }

  def decodeJson(text: String): T = decodeJson(text.getBytes(StandardCharsets.UTF_8))

  /** The schema hash as the 32 bytes an RPC header carries. */
  def schemaBytes: Array[Byte] = {
    if (!schema.matches("[0-9a-f]{64}")) throw new IllegalStateException(s"the schema hash of $name is not 64 hex digits: \"$schema\"")
    schema.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray
  }
}

/** An endpoint a model declares: the endpoint's name on the wire (service.v1.Method), its request and its
  * response. Generated code states one for each `instance name: Endpoint[Request, Response] {}`.
  */
final case class Endpoint[Req, Resp](name: String, request: Codec[Req], response: Codec[Resp])
