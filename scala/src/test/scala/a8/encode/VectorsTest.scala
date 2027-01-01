package a8.encode

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*

/** Runs every vector of ../vectors through the Schema of the vector's descriptor (vectors/README.md). */
class VectorsTest extends munit.FunSuite {

  // A vector file is a list of groups: one type, values of the type in both forms, and inputs a reader refuses.
  // The file is itself read by this library, by the Schema of this descriptor.
  private val fileSchema: Schema = {
    def nullable(t: Type): Type = Type.Union(Vector(t, Type.Null))
    Schema.compile(Descriptor(
      root = Type.List(Type.Named("Group")),
      types = Vector(
        Declared("Group", Shape.Record(Vector(
          Field("about", Type.Str), Field("descriptor", Type.Json), Field("text", Type.Str, Some(Json("\"\""))),
          Field("hash", Type.Str, Some(Json("\"\""))), Field("values", Type.List(Type.Named("Held")), Some(Json("[]"))),
          Field("refused", Type.List(Type.Named("Refused")), Some(Json("[]"))),
          // refusedDescriptor: compiling the descriptor is refused with this error, and the group has nothing else
          Field("refusedDescriptor", nullable(Type.Str)),
          Field("deep", Type.List(Type.Named("Deep")), Some(Json("[]")))))),
        Declared("Deep", Shape.Record(Vector(
          Field("about", Type.Str), Field("json", nullable(Type.Named("Parts"))), Field("msgpack", nullable(Type.Named("Parts"))),
          Field("reads", nullable(Type.Named("Parts"))), Field("refused", nullable(Type.Str))))),
        Declared("Part", Shape.Record(Vector(Field("text", Type.Str), Field("times", Type.Int, Some(Json("1")))))),
        // a long input by a rule: each part's text so many times over
        Declared("Parts", Shape.Over(Type.List(Type.Named("Part")))),
        Declared("Held", Shape.Record(Vector(
          Field("json", Type.Json), Field("msgpack", Type.Str), Field("reads", Type.List(Type.Json), Some(Json("[]")))))),
        Declared("Refused", Shape.Record(Vector(
          Field("json", Type.Json, Some(Json("null"))), Field("msgpack", nullable(Type.Str)), Field("at", Type.Str),
          // text: a text for the JSON reader that is not JSON, in place of json
          Field("text", nullable(Type.Str))))))))
  }

  /** JSON text with no space outside a string. */
  private def compact(text: String): Array[Byte] = {
    val out = new java.lang.StringBuilder
    var inString = false
    var i = 0
    while (i < text.length) {
      val c = text.charAt(i)
      if (inString) {
        out.append(c)
        if (c == '\\') { i += 1; out.append(text.charAt(i)) }
        else if (c == '"') inString = false
      } else if (c == '"') { inString = true; out.append(c) }
      else if (!(c == ' ' || c == '\t' || c == '\n' || c == '\r')) out.append(c)
      i += 1
    }
    out.toString.getBytes(UTF_8)
  }

  private def hex(b: Array[Byte]): String = b.map(x => f"${x & 0xff}%02x").mkString

  private def unhex(s: String): Array[Byte] = s.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray

  private def text(b: Array[Byte]): String = new String(b, UTF_8)

  private val vectors: Path = Seq("../vectors", "vectors").map(Paths.get(_)).find(Files.isDirectory(_)).getOrElse(fail("no vectors directory"))

  private val files = Files.list(vectors).iterator.asScala.filter(_.toString.endsWith(".json")).toVector.sortBy(_.toString)

  test("there are vector files") { assert(files.nonEmpty) }

  for (file <- files) {
    val groups = fileSchema.decodeJson(Files.readAllBytes(file)).asInstanceOf[Vector[Any]].map(_.asInstanceOf[Record].fields)
    for (group <- groups) {
      val about = group(0).asInstanceOf[String]
      test(s"${file.getFileName}: $about") {
        val descriptorText = compact(group(1).asInstanceOf[Json].text)
        val d = DescriptorMessage.readJson(descriptorText)
        Option(group(6)).foreach { refusal =>
          val error = intercept[EncodeException](Schema.compile(d))
          assertEquals(error.getMessage, refusal.asInstanceOf[String])
        }
        val again = DescriptorMessage.json(d)
        assertEquals(text(again), text(descriptorText), "the descriptor written back")
        assertEquals(text(DescriptorMessage.json(DescriptorMessage.read(DescriptorMessage.msgpack(d)))), text(again), "the descriptor through msgpack")
        if (group(6) == null) {
          val s = Schema.compile(d)
          assertEquals(s.canonicalText, group(2).asInstanceOf[String])
          assertEquals(s.hashHex, group(3).asInstanceOf[String])
          for ((held, i) <- group(4).asInstanceOf[Vector[Any]].map(_.asInstanceOf[Record].fields).zipWithIndex) {
            val want = compact(held(0).asInstanceOf[Json].text)
            val value = s.decodeJson(want)
            val packed = s.encode(value)
            assertEquals(hex(packed), held(1).asInstanceOf[String], s"value $i: msgpack")
            assertEquals(text(s.encodeJson(s.decode(packed))), text(want), s"value $i: JSON")
            for ((other, j) <- held(2).asInstanceOf[Vector[Any]].zipWithIndex)
              assertEquals(hex(s.encode(s.decodeJson(other.asInstanceOf[Json].text.getBytes(UTF_8)))), hex(packed), s"value $i read $j")
          }
          for ((refused, i) <- group(5).asInstanceOf[Vector[Any]].map(_.asInstanceOf[Record].fields).zipWithIndex) {
            val at = refused(2).asInstanceOf[String]
            val error =
              try {
                if (refused(1) != null) s.decode(unhex(refused(1).asInstanceOf[String]))
                else if (refused(3) != null) s.decodeJson(refused(3).asInstanceOf[String].getBytes(UTF_8))
                else s.decodeJson(refused(0).asInstanceOf[Json].text.getBytes(UTF_8))
                fail(s"refused $i was read; want an error at \"$at\"")
              } catch { case e: EncodeException => e.getMessage }
            assert(error.startsWith(at), s"refused $i: $error; want an error at \"$at\"")
          }
          // Messages that nest deep, or are wide: refused, or read from each form given and written in each.
          for (d <- group(7).asInstanceOf[Vector[Any]].map(_.asInstanceOf[Record].fields)) {
            val json = Option(d(1)).map(TranscoderTest.repeated)
            val msgpack = Option(d(2)).map(TranscoderTest.repeated)
            val reads = Option(d(3)).map(TranscoderTest.repeated)
            if (d(4) != null) {
              val error = intercept[EncodeException](json.fold(s.decode(unhex(msgpack.get)))(t => s.decodeJson(t.getBytes(UTF_8)))).getMessage
              assert(error.endsWith(d(4).asInstanceOf[String]), s"${d(0)}: ...${error.takeRight(200)}; want \"${d(4)}\"")
            } else
              for (v <- (json ++ reads).map(t => s.decodeJson(t.getBytes(UTF_8))) ++ msgpack.map(m => s.decode(unhex(m)))) {
                json.foreach(t => assert(t == text(s.encodeJson(v)), s"${d(0)}: written in JSON otherwise"))
                msgpack.foreach(m => assert(m == hex(s.encode(v)), s"${d(0)}: written in msgpack otherwise"))
              }
          }
        }
      }
    }
  }

  test("the type Descriptor describes itself, with the hash the Go library has") {
    assertEquals(DescriptorMessage.schema.hashHex, "96a06d54246e809b7364e7f1f2cdc4c7180e5d51eb901177e5f1ebe1c81eb4d7")
    val d = DescriptorMessage.ofDescriptor
    assertEquals(DescriptorMessage.readJson(DescriptorMessage.json(d)), d)
    assertEquals(DescriptorMessage.read(DescriptorMessage.msgpack(d)), d)
  }
}
