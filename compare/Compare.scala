import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.*
import scala.jdk.CollectionConverters.*
import a8.encode as S
import io.accur8.encode as J

/** Holds the Java library to the Scala library: each reads the same inputs, the vectors and the vectors damaged at random
  * (always the same damage: the seed is fixed), and must answer the same bytes or the same error, word for word.
  * README.md of ../java says how to run it.
  */
object Compare {
  def run(f: => Array[Byte]): String =
    try "ok " + new String(f, UTF_8) catch {
      case e: S.EncodeException => "refused " + e.getMessage
      case e: J.EncodeException => "refused " + e.getMessage
      case e: Throwable => "BUG " + e
    }
  def main(args: Array[String]): Unit = {
    val rnd = new java.util.Random(7)
    var n = 0; var okBoth = 0; var bad = 0
    def same(what: String, s: String, j: String): Unit = {
      n += 1; if (s.startsWith("ok")) okBoth += 1
      if (s != j) { bad += 1; if (bad <= 15) println(s"DIFF $what\n  scala $s\n  java  $j") }
      else if (s.startsWith("BUG")) { bad += 1; if (bad <= 15) println(s"BUG in both: $what $s") }
    }
    val bits = "{}[]\",:0123456789-+.eE\\u tnfrblse case Null\t\u0001".getBytes(UTF_8)
    def mutate(b: Array[Byte], json: Boolean): Array[Byte] = {
      var out = b
      for (_ <- 0 to rnd.nextInt(3)) if (out.nonEmpty) {
        val at = rnd.nextInt(out.length)
        def any = if (json && rnd.nextInt(8) > 0) bits(rnd.nextInt(bits.length)) else rnd.nextInt(256).toByte
        out = rnd.nextInt(4) match {
          case 0 => out.take(at)
          case 1 => out.updated(at, any)
          case 2 => (out.take(at) :+ any) ++ out.drop(at)
          case _ => out.take(at) ++ out.drop(at + 1)
        }
      }
      out
    }
    val root = Paths.get("../vectors")
    val rounds = args.headOption.fold(3000)(_.toInt)
    def groups(dir: Path) = Files.list(dir).iterator.asScala.filter(_.toString.endsWith(".json")).toVector.sorted.flatMap(f => ujson.read(Files.readString(f)).arr)
    val descs = groups(root).map(_("descriptor")) ++ groups(root.resolve("resolve")).flatMap(g => Seq(g("writer"), g("reader")))
    // descriptors, whole and damaged
    for (d <- descs.map(d => ujson.write(d).getBytes(UTF_8)); k <- 0 until rounds) {
      val m = if (k == 0) d else mutate(d, true)
      same("descriptor " + new String(m, UTF_8),
        run { val s = S.Schema.compile(S.DescriptorMessage.readJson(m)); (s.canonicalText + s.hashHex).getBytes(UTF_8) },
        run { val s = J.Schema.compile(J.DescriptorMessage.readJson(m)); (s.canonicalText + s.hashHex).getBytes(UTF_8) })
    }
    def pair(d: ujson.Value) = { val b = ujson.write(d).getBytes(UTF_8); (S.Schema.compile(S.DescriptorMessage.readJson(b)), J.Schema.compile(J.DescriptorMessage.readJson(b))) }
    def hexed(b: Array[Byte]) = b.map(x => f"${x & 0xff}%02x").mkString.getBytes
    def unhex(text: String) = text.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray
    def repeated(parts: ujson.Value) = parts.arr.map(p => p("text").str * p.obj.get("times").fold(1)(_.num.toInt)).mkString
    def both(s: S.Schema, j: J.Schema, text: Array[Byte]): Unit = for (k <- 0 until rounds; pass <- Seq(false, true)) {
      val m = if (k == 0) text else mutate(text, true)
      same("json " + new String(m, UTF_8), run(hexed(s.encode(s.decodeJson(m, pass)))), run(hexed(j.encode(j.decodeJson(m, pass)))))
    }
    def packed(s: S.Schema, j: J.Schema, b: Array[Byte]): Unit = for (k <- 0 until rounds) {
      val m = if (k == 0) b else mutate(b, false)
      same("msgpack " + new String(hexed(m)), run(s.encodeJson(s.decode(m))), run(j.encodeJson(j.decode(m))))
    }
    for (g <- groups(root) if !g.obj.get("refusedDescriptor").exists(!_.isNull)) {
      val (s, j) = pair(g("descriptor"))
      for (v <- g.obj.get("values").toSeq.flatMap(_.arr)) {
        val text = ujson.write(v("json")).getBytes(UTF_8)
        both(s, j, text)
        packed(s, j, unhex(v("msgpack").str))
      }
      // The messages that nest deep, whole: damage is for the short ones.
      for (d <- g.obj.get("deep").toSeq.flatMap(_.arr); form <- Seq("json", "reads", "msgpack"); parts <- d.obj.get(form)) {
        val text = repeated(parts)
        if (form == "msgpack") same("deep msgpack " + d("about").str, run(s.encodeJson(s.decode(unhex(text)))), run(j.encodeJson(j.decode(unhex(text)))))
        else same("deep json " + d("about").str, run(hexed(s.encode(s.decodeJson(text.getBytes(UTF_8))))), run(hexed(j.encode(j.decodeJson(text.getBytes(UTF_8))))))
      }
    }
    for (g <- groups(root.resolve("resolve"))) {
      val (ws, wj) = pair(g("writer")); val (rs, rj) = pair(g("reader"))
      same("pair", run { S.Transcoder(ws, rs); Array.empty[Byte] }, run { new J.Transcoder(wj, rj); Array.empty[Byte] })
      same("pair back", run { S.Transcoder(rs, ws); Array.empty[Byte] }, run { new J.Transcoder(rj, wj); Array.empty[Byte] })
      if (g.obj.get("refused").forall(_.str.isEmpty)) {
        val (ts, tj) = (S.Transcoder(ws, rs), new J.Transcoder(wj, rj))
        for (d <- g.obj.get("deep").toSeq.flatMap(_.arr); m = unhex(repeated(d("msgpack"))))
          same("deep transcode " + d("about").str, run(hexed(ts.transcode(m))), run(hexed(tj.transcode(m))))
        for (v <- g.obj.get("messages").toSeq.flatMap(_.arr) ++ g.obj.get("refusedMessages").toSeq.flatMap(_.arr); w <- v.obj.get("writer") if !w.isNull) {
          val b = ws.encode(ws.decodeJson(ujson.write(w).getBytes(UTF_8)))
          for (k <- 0 until rounds) {
            val m = if (k == 0) b else mutate(b, false)
            same("transcode " + new String(hexed(m)), run(hexed(ts.transcode(m))), run(hexed(tj.transcode(m))))
          }
        }
      }
    }
    // The descriptors and the pairs that are large by a rule (vectors/README.md): the same schema, or the same refusal.
    def numbered(parts: ujson.Value) = parts.arr.map { p =>
      p.obj.get("times").fold(p("text").str)(t => (0 until t.num.toInt).map(i => p("text").str.replace("{i+1}", s"${i + 1}").replace("{i}", s"$i")).mkString)
    }.mkString.getBytes(UTF_8)
    for (g <- groups(root.resolve("limits")); part <- Seq("descriptor", "writer", "reader"); parts <- g.obj.get(part)) {
      val d = numbered(parts)
      same(s"limits ${g("about").str}: $part",
        run { val s = S.Schema.compile(S.DescriptorMessage.readJson(d)); (s.canonicalText + s.hashHex).getBytes(UTF_8) },
        run { val s = J.Schema.compile(J.DescriptorMessage.readJson(d)); (s.canonicalText + s.hashHex).getBytes(UTF_8) })
    }
    for (g <- groups(root.resolve("limits")); parts <- g.obj.get("writer")) {
      val (w, r) = (numbered(parts), numbered(g("reader")))
      def scala = S.Transcoder(S.Schema.compile(S.DescriptorMessage.readJson(w)), S.Schema.compile(S.DescriptorMessage.readJson(r)))
      def java = new J.Transcoder(J.Schema.compile(J.DescriptorMessage.readJson(w)), J.Schema.compile(J.DescriptorMessage.readJson(r)))
      same(s"limits ${g("about").str}", run { scala; Array.empty[Byte] }, run { java; Array.empty[Byte] })
      for (m <- g.obj.get("messages").toSeq.flatMap(_.arr); b = unhex(new String(numbered(m("msgpack")), UTF_8)))
        same(s"limits message ${m("about").str}", run(hexed(scala.transcode(b))), run(hexed(java.transcode(b))))
    }
    println(s"$n compared, $okBoth read, $bad differ")
    if (bad > 0) sys.exit(1)
  }
}
