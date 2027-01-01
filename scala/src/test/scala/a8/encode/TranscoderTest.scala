package a8.encode

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*

/** Runs every vector of ../vectors/resolve (vectors/README.md): the writer's message written by the writer's Schema,
  * transcoded, read by the reader's Schema and written as JSON by the reader's; a pair or a message the vector
  * refuses, refused with the vector's words.
  */
class TranscoderTest extends munit.FunSuite {

  private val fileSchema: Schema = Schema.compile(Descriptor(
    root = Type.List(Type.Named("Group")),
    types = Vector(
      Declared("Group", Shape.Record(Vector(
        Field("about", Type.Str), Field("writer", Type.Json), Field("reader", Type.Json),
        Field("refused", Type.Str, Some(Json("\"\""))),
        Field("messages", Type.List(Type.Named("Message")), Some(Json("[]"))),
        Field("refusedMessages", Type.List(Type.Named("RefusedMessage")), Some(Json("[]"))),
        Field("deep", Type.List(Type.Named("Deep")), Some(Json("[]")))))),
      Declared("Deep", Shape.Record(Vector(
        Field("about", Type.Str), Field("msgpack", Type.Named("Parts")), Field("reader", Type.Union(Vector(Type.Named("Parts"), Type.Null))),
        Field("refused", Type.Union(Vector(Type.Str, Type.Null)))))),
      Declared("Part", Shape.Record(Vector(Field("text", Type.Str), Field("times", Type.Int, Some(Json("1")))))),
      // a long input by a rule: each part's text so many times over
      Declared("Parts", Shape.Over(Type.List(Type.Named("Part")))),
      Declared("Message", Shape.Record(Vector(
        Field("writer", Type.Json, Some(Json("null"))), Field("writerMsgpack", Type.Str, Some(Json("\"\""))), Field("reader", Type.Json)))),
      Declared("RefusedMessage", Shape.Record(Vector(Field("writer", Type.Json), Field("at", Type.Str)))))))

  private def compact(text: String): String = {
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
    out.toString
  }

  private def unhex(s: String): Array[Byte] = s.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray

  private def schemaOf(j: Json): Schema = Schema.compile(DescriptorMessage.readJson(j.text.getBytes(UTF_8)))

  private val dir: Path = Seq("../vectors/resolve", "vectors/resolve").map(Paths.get(_)).find(Files.isDirectory(_)).getOrElse(fail("no vectors/resolve"))
  private val files = Files.list(dir).iterator.asScala.filter(_.toString.endsWith(".json")).toVector.sortBy(_.toString)

  test("there are transcoding vector files") { assert(files.nonEmpty) }

  for (file <- files) {
    val groups = fileSchema.decodeJson(Files.readAllBytes(file)).asInstanceOf[Vector[Any]].map(_.asInstanceOf[Record].fields)
    for (g <- groups) {
      test(s"${file.getFileName}: ${g(0)}") {
        val writer = schemaOf(g(1).asInstanceOf[Json])
        val reader = schemaOf(g(2).asInstanceOf[Json])
        val refused = g(3).asInstanceOf[String]
        if (refused.nonEmpty) {
          val e = intercept[EncodeException](Transcoder(writer, reader))
          assertEquals(e.getMessage, refused)
        } else {
          val t = Transcoder(writer, reader)
          for ((m, i) <- g(4).asInstanceOf[Vector[Any]].map(_.asInstanceOf[Record].fields).zipWithIndex) {
            val msgpack = m(1).asInstanceOf[String]
            val packed = if (msgpack.nonEmpty) unhex(msgpack) else writer.encode(writer.decodeJson(m(0).asInstanceOf[Json].text.getBytes(UTF_8)))
            val out = t.transcode(packed)
            assertEquals(new String(reader.encodeJson(reader.decode(out)), UTF_8), compact(m(2).asInstanceOf[Json].text), s"message $i")
          }
          for ((m, i) <- g(5).asInstanceOf[Vector[Any]].map(_.asInstanceOf[Record].fields).zipWithIndex) {
            val packed = writer.encode(writer.decodeJson(m(0).asInstanceOf[Json].text.getBytes(UTF_8)))
            val e = intercept[EncodeException](t.transcode(packed))
            assert(e.getMessage.startsWith(m(1).asInstanceOf[String]), s"refused message $i: ${e.getMessage}; want an error at ${m(1)}")
          }
          for (d <- g(6).asInstanceOf[Vector[Any]].map(_.asInstanceOf[Record].fields)) {
            val packed = unhex(TranscoderTest.repeated(d(1)))
            if (d(3) != null) {
              val error = intercept[EncodeException](t.transcode(packed)).getMessage
              assert(error.endsWith(d(3).asInstanceOf[String]), s"${d(0)}: ...${error.takeRight(200)}; want \"${d(3)}\"")
            } else {
              val out = t.transcode(packed)
              assert(java.util.Arrays.equals(out, unhex(TranscoderTest.repeated(d(2)))), s"${d(0)}: rewritten otherwise")
              reader.decode(out)
            }
          }
          // Every message cut short is refused, never read past its end.
          for (m <- g(4).asInstanceOf[Vector[Any]].map(_.asInstanceOf[Record].fields) if m(1).asInstanceOf[String].isEmpty) {
            val packed = writer.encode(writer.decodeJson(m(0).asInstanceOf[Json].text.getBytes(UTF_8)))
            for (n <- 0 until packed.length) intercept[EncodeException](t.transcode(packed.take(n)))
          }
        }
      }
    }
  }

  test("two schemas of one hash: the message is answered as it is") {
    val s = Schema.compile(DescriptorMessage.ofDescriptor)
    val msg = Array[Byte](1, 2, 3)
    assert(Transcoder(s, s).transcode(msg) eq msg)
  }
}

object TranscoderTest {

  /** A long input by a rule: each part's text so many times over (vectors/README.md). */
  def repeated(parts: Any): String =
    parts.asInstanceOf[Vector[Any]].map(_.asInstanceOf[Record].fields).map(p => p(0).asInstanceOf[String] * p(1).asInstanceOf[Long].toInt).mkString
}
