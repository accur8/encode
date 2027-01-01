package a8.encode

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import scala.collection.mutable

/** A Descriptor says all of a type (spec/README.md, section 8): what the canonical text says, and the three
  * things the JSON form needs that the canonical text does not hold: a field's name as the model writes the
  * name, the name of each member of a union, and the value of each default.
  *
  * A Descriptor is data. Schema.compile makes the Schema that reads and writes values of the type.
  *
  * types: the records, the enums and the types over a carrier, each declared once. root: the type the Descriptor
  * describes.
  */
final case class Descriptor(types: Vector[Declared], root: Type)

/** One type of a Descriptor's types, named where the type is used. */
final case class Declared(name: String, is: Shape)

/** What a Declared is. Over: a type of the model's own over a carrier, as an opaque type or a named union is. */
enum Shape {
  case Record(fields: Vector[Field])
  case Enum(cases: Vector[Case])
  case Over(carrier: Type)
}

/** A type where a type is used. */
enum Type {
  case Str, Int, Num, Bool, Bytes, Timestamp, Duration, Json, Date, Time, Money, Null
  case List(of: Type)
  case Map(key: Type, value: Type)
  case Union(members: Vector[Type])
  case Named(name: String)
}

object Type {

  /** A type's name in a descriptor, in the order of Type's cases. The first eleven in lower case are the type's
    * canonical text.
    */
  val words: Vector[String] = Vector("Str", "Int", "Num", "Bool", "Bytes", "Timestamp", "Duration", "Json", "Date", "Time", "Money", "Null", "List", "Map", "Union", "Named")

  def word(t: Type): String = words(t.ordinal)
}

/** A field of a record or of an enum's case. default: the default's value in the JSON form of the field's type;
  * None for a field that has none. aliases: the names the field had before a rename (spec/README.md, section 12),
  * which are not in the canonical text.
  */
final case class Field(name: String, tpe: Type, default: Option[Json] = None, aliases: Vector[String] = Vector.empty)

/** A case of an enum. fields: None for a case that has no fields. */
final case class Case(name: String, fields: Option[Vector[Field]] = None)

/** One type of a compiled Schema. */
private[encode] final class Node(val kind: Int, var name: String) {
  var prim: Type = null // Prim
  var elem: Node = null // List: the element. Map: the value. Nullable: the type.
  var key: Node = null // Map

  // Record. fields are in the order the model declares them, which is the order a JSON writer writes; wire
  // holds the fields' indexes in the order of the msgpack form.
  var fields: Array[NodeField] = Array.empty
  var wire: Array[Int] = Array.empty
  var byLower: Map[String, Int] = Map.empty
  var fieldList: String = ""

  // Enum. cases are in the order of the msgpack form's indexes; a case's record is null for a case with no
  // fields.
  var caseNames: Vector[String] = Vector.empty
  var caseRecords: Vector[Node] = Vector.empty
  var anyFields: Boolean = false

  // Union. members are the members that are not null, in the order of the msgpack form's indexes.
  var members: Vector[Node] = Vector.empty
  var memberNames: Vector[String] = Vector.empty
  var nullable: Boolean = false

  def copyNamed(newName: String): Node = {
    val n = new Node(kind, newName)
    n.prim = prim; n.elem = elem; n.key = key
    n.members = members; n.memberNames = memberNames; n.nullable = nullable
    n
  }
}

private[encode] object Node {
  inline val Prim = 0
  inline val List = 1
  inline val Map = 2
  inline val Record = 3
  inline val Enum = 4
  inline val Union = 5
  inline val Nullable = 6 // T?: one type, or null
}

private[encode] final class NodeField(val name: String, val lower: String, val tpe: Node) {
  val member: Array[Byte] = JsonWriter.member(name)
  /** The field's aliases in lower case. */
  var aliases: Vector[String] = Vector.empty
  var hasDefault: Boolean = false
  var default: Any = null
  /** What the default takes of the room for the schema's defaults. */
  var defaultSize: Long = 0
  /** How many levels deep the default nests, each record in it filled. */
  var defaultDepth: Int = 0
}

/** What defaults may come to, all told, and what is left of that. */
private[encode] final class DefaultsRoom(val limit: Long, refusal: Long => String) {
  private var left = limit
  /** How deep the default being read nests, each record in it filled. */
  var deepest = 0

  def used: Long = limit - left
  def passed: Boolean = left < 0
  def error: EncodeException = new EncodeException(refusal(limit))

  def take(size: Long): Unit = {
    left -= size
    if (left < 0) throw error
  }

  /** take, of what nests to the level given in the default being read. */
  def take(size: Long, level: Int): Unit = {
    take(size)
    deepest = math.max(deepest, level)
    if (tooDeep) throw tooDeepError
  }

  def tooDeep: Boolean = deepest > Schema.maxDescriptorDepth
  def tooDeepError: EncodeException = new EncodeException(s"the default nests deeper than the limit of ${Schema.maxDescriptorDepth} levels, each record in it filled")
}

/** Schema reads and writes the values of one type with no generated code: the type's Descriptor, compiled.
  *
  * canonicalText: the type's canonical text (spec/README.md, section 2). hash: the type's schema hash, the
  * SHA-256 of the canonical text. size: the bytes the schema is made from, its canonical text and its descriptor in
  * JSON; what it takes to hold is in proportion.
  */
final class Schema private[encode] (private[encode] val root: Node, val canonicalText: String, private[encode] val size: Long) {

  val hash: Array[Byte] = MessageDigest.getInstance("SHA-256").digest(canonicalText.getBytes(StandardCharsets.UTF_8))

  /** The schema hash as 64 hex digits. */
  val hashHex: String = hash.map(b => f"${b & 0xff}%02x").mkString

  /** One value from JSON text. passUnknown: a name a record does not have is read past, where otherwise the
    * name is refused.
    */
  def decodeJson(text: Array[Byte], passUnknown: Boolean = false): Any =
    decodeJson(text, passUnknown, MarshalContext.shared.maxDepth)

  private[encode] def decodeJson(text: Array[Byte], passUnknown: Boolean, limit: Int): Any = {
    val r = new JsonReader(text, passUnknown, limit)
    val v = Values.readJson(root, r)
    r.done()
    v
  }

  /** The value in the JSON form. */
  def encodeJson(v: Any): Array[Byte] = {
    val w = new JsonWriter
    Values.writeJson(root, w, v)
    w.toByteArray
  }

  /** One value from the msgpack form. */
  def decode(b: Array[Byte]): Any = decode(b, MarshalContext.shared.maxDepth)

  private[encode] def decode(b: Array[Byte], limit: Int): Any = {
    val r = new Reader(b, limit)
    val v = Values.read(root, r)
    r.done()
    v
  }

  /** The value in the msgpack form. */
  def encode(v: Any): Array[Byte] = {
    val w = new Writer
    Values.write(root, w, v)
    w.toByteArray
  }
}

object Schema {

  /** How many types may be open at once, a type being open while the types inside it are compiled or written: the
    * compiler, the writer of the text and a transcoder's planner call themselves for each. The same in every library
    * (spec/README.md, section 8).
    */
  private[encode] val maxOpenTypes = 64

  /** How many bytes long a declared type's name may be: the name is in the name of each list, Map and T? of the type, and
    * of each of an enum's cases.
    */
  private[encode] val maxTypeName = 256

  private val nameRule = "a name is a letter or _, then letters, digits and _"
  private val typeNameRule = "a type's name is a letter or _, then letters, digits and _ . $ -"
  // What a type's name may hold besides: checkpoint names a record of a program module.Record where two modules have the
  // record, and record$9 where the model gives it no name.
  private val typeNameMarks = ".$-"

  /** Whether a field or a case may have the name, or a type with typeNameMarks: what the checkpoint language takes
    * for one. The canonical text writes a name as it is, so one that held the text's own punctuation would give two schemas one text, and one
    * hash (spec/README.md, section 2).
    */
  private def isName(s: String, marks: String): Boolean = {
    var i = 0
    while (i < s.length) {
      val c = s.charAt(i)
      if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '_' || i > 0 && (c >= '0' && c <= '9' || marks.indexOf(c.toInt) >= 0))) return false
      i += 1
    }
    i > 0
  }

  /** How many levels deep a descriptor may nest as a message, in either form, and a default with each record in it filled,
    * whatever the context's maxDepth: a caller of a server sends a descriptor, and it is read on a thread's stack. Only
    * a type written inside another nests a descriptor, as a list of lists does, and not one that is named: a descriptor
    * with every type named is some 15 levels.
    */
  private[encode] val maxDescriptorDepth = 100

  private[encode] def tooManyOpen(): EncodeException = new EncodeException(s"the types nest deeper than the limit of $maxOpenTypes")

  /** How many bytes s is in UTF-8. */
  private[encode] def utf8Length(s: String): Int = {
    var n = 0
    var i = 0
    while (i < s.length) {
      val c = s.charAt(i)
      // a character past 16 bits is two chars here and four bytes
      n += (if (c < 0x80) 1 else if (c < 0x800 || Character.isSurrogate(c)) 2 else 3)
      i += 1
    }
    n
  }

  /** Checks a Descriptor and makes the Schema of the Descriptor's root. The schema is held to the maxSchemaText of
    * MarshalContext.shared.
    */
  def compile(d: Descriptor): Schema = compile(d, MarshalContext.shared.maxSchemaText, 0)

  /** descriptorBytes: the length of the descriptor in JSON, 0 when it was not read from there. */
  private[encode] def compile(d: Descriptor, maxText: Int, descriptorBytes: Int): Schema = new Compiler(d, maxText).schema(descriptorBytes)

  /** Reads a descriptor in the JSON form and compiles it, and refuses one whose schema hash is not `hash` (64 hex
    * digits): a descriptor is trusted for the hash it says it has only when it has that hash. As the Go library's
    * CompileDescriptorJSON.
    */
  def compileDescriptorJson(text: Array[Byte], hash: String): Schema =
    compileDescriptorJson(text, hash, MarshalContext.shared.maxSchemaText)

  private[encode] def compileDescriptorJson(text: Array[Byte], hash: String, maxText: Int): Schema = {
    val s =
      try compile(DescriptorMessage.readJson(text), maxText, text.length)
      catch { case e: EncodeException => throw e.at("the descriptor") }
    if (s.hashHex != hash) throw new EncodeException(s"the descriptor has the schema hash ${s.hashHex}, not $hash")
    s
  }

  /** Writes the canonical text of a type. A type is written out at each place it is used, so the text can double with each
    * type of a descriptor: nothing is written past the limit, and the first byte that would be ends the writing.
    */
  private[encode] final class TextWriter(limit: Int) {
    private val b = new java.lang.StringBuilder
    private var bytes = 0
    // the records and enums being written, outermost first, and how many types are open, those with no name too
    private val named = mutable.ArrayBuffer.empty[Node]
    private var open = 0

    def text: String = b.toString

    /** The bytes written. */
    def length: Int = bytes

    private def put(s: String): Unit = {
      val n = utf8Length(s)
      if (n > limit - bytes) throw new EncodeException(s"the canonical text is longer than the limit of $limit bytes")
      b.append(s)
      bytes += n
    }

    // Loops and not closures here and in fields, as both call themselves for each type open.
    def write(n: Node): Unit = {
      if (open == maxOpenTypes) throw tooManyOpen()
      open += 1
      n.kind match {
        case Node.Prim => put(Type.word(n.prim).toLowerCase(java.util.Locale.ROOT))
        case Node.List =>
          put("[")
          write(n.elem)
          put("]")
        case Node.Map =>
          put("map[")
          write(n.key)
          put(",")
          write(n.elem)
          put("]")
        case Node.Nullable =>
          write(n.elem)
          put("|null")
        case Node.Union =>
          var i = 0
          while (i < n.members.length) {
            if (i > 0) put("|")
            val m = n.members(i)
            // A type over Str is a member by the type's own name.
            if (m.kind != Node.Prim || !n.memberNames(i).equalsIgnoreCase(Type.word(m.prim))) {
              put(n.memberNames(i).toLowerCase(java.util.Locale.ROOT))
              put("=")
            }
            write(m)
            i += 1
          }
          if (n.nullable) put("|null")
        case _ =>
          val out = outward(named, n)
          if (out >= 0) put("^" + out)
          else {
            named += n
            if (n.kind == Node.Record) {
              put("record{")
              fields(n)
            } else {
              put("enum{")
              var i = 0
              while (i < n.caseNames.length) {
                if (i > 0) put(",")
                put(n.caseNames(i).toLowerCase(java.util.Locale.ROOT))
                if (n.caseRecords(i) != null) {
                  put("(")
                  // A case's fields are not a record of their own in the text: ^n counts the enum.
                  fields(n.caseRecords(i))
                  put(")")
                }
                i += 1
              }
            }
            put("}")
            named.dropRightInPlace(1)
          }
      }
      open -= 1
    }

    private def fields(n: Node): Unit = {
      var at = 0
      while (at < n.wire.length) {
        val f = n.fields(n.wire(at))
        if (at > 0) put(",")
        put(f.lower)
        if (f.hasDefault) put("?")
        put(":")
        write(f.tpe)
        at += 1
      }
    }
  }

  /** How many of the open records and enums, outermost first, are inside n, which is the n of ^n; -1 when n is not open. */
  private[encode] def outward(open: mutable.ArrayBuffer[Node], n: Node): Int = {
    var i = open.length - 1
    while (i >= 0 && (open(i) ne n)) i -= 1
    if (i < 0) -1 else open.length - 1 - i
  }

  private final class Compiler(d: Descriptor, maxText: Int) {
    private val declared = mutable.Map.empty[String, Declared]
    private val nodes = mutable.Map.empty[String, Node]
    // the types over a carrier being resolved, to refuse one that is over itself
    private val resolving = mutable.Set.empty[String]
    private val defaults = mutable.ArrayBuffer.empty[(NodeField, Json, String)]
    // how many types are being compiled, each inside the one before
    private var open = 0

    def schema(descriptorBytes: Int): Schema = {
      for (t <- d.types) {
        if (t.name.isEmpty) throw new EncodeException("the descriptor declares a type with no name")
        val bytes = utf8Length(t.name)
        if (bytes > maxTypeName) throw new EncodeException(s"the descriptor declares a type with a name of $bytes bytes, and the limit is $maxTypeName")
        if (!isName(t.name, typeNameMarks)) throw new EncodeException("the descriptor declares a type named \"" + t.name + "\", which is not a name: " + typeNameRule)
        val lower = t.name.toLowerCase(java.util.Locale.ROOT)
        declared.get(lower).foreach(other => throw new EncodeException(s"the descriptor declares ${other.name} and ${t.name}, which are one name"))
        if (Type.words.exists(_.equalsIgnoreCase(t.name))) throw new EncodeException(s"the descriptor declares ${t.name}, which is a type's own word")
        declared(lower) = t
      }
      val root = compile(d.root)
      // A default is read by the field's own type, which is whole only now.
      // A default's size is the length of its text, one for each field of each record in it, and the size of each default
      // that fills a field of those records: a default that fills another is held once and written each time, so the
      // sizes can double from one default to the next.
      val room = new DefaultsRoom(maxText, limit => s"the schema's defaults are longer than the limit of $limit, each record in them filled")
      for ((field, text, path) <- defaults) {
        val before = room.used
        room.deepest = 0
        try {
          val b = text.text.getBytes(StandardCharsets.UTF_8)
          room.take(b.length)
          val r = new JsonReader(b, false, maxDescriptorDepth)
          r.room = room
          field.default = Values.readJson(field.tpe, r)
          r.done()
        } catch { case e: EncodeException => throw (if (room.passed) room.error.at(path) else if (room.tooDeep) room.tooDeepError.at(path) else e.at(s"$path: the default ${text.text}")) }
        field.defaultSize = room.used - before
        field.defaultDepth = room.deepest
      }
      val w = new TextWriter(maxText)
      try w.write(root)
      catch { case e: EncodeException => throw e.at(root.name) }
      new Schema(root, w.text, w.length.toLong + descriptorBytes)
    }

    private def prim(t: Type): Node = { val n = new Node(Node.Prim, Type.word(t)); n.prim = t; n }

    /** The node of a type where the type is used. */
    private def compile(t: Type): Node = {
      if (open == maxOpenTypes) throw tooManyOpen()
      open += 1
      val n = compileType(t)
      open -= 1
      n
    }

    private def compileType(t: Type): Node = t match {
      case Type.Null => throw new EncodeException("Null is a type only as a member of a union")
      case Type.List(of) =>
        if (of == null) throw new EncodeException("a List with no type of element")
        val elem = compile(of)
        val n = new Node(Node.List, "[" + elem.name + "]")
        n.elem = elem
        n
      case Type.Map(k, v) =>
        if (k == null || v == null) throw new EncodeException("a Map with no type of key or of value")
        val key = compile(k)
        if (key.kind != Node.Prim || (key.prim != Type.Str && key.prim != Type.Int)) throw new EncodeException(s"a Map's key is Str or Int, not ${key.name}")
        val value = compile(v)
        val n = new Node(Node.Map, "Map[" + key.name + ", " + value.name + "]")
        n.key = key
        n.elem = value
        n
      case Type.Union(members) => compileUnion(members)
      case Type.Named(name) => named(name)
      case null => throw new EncodeException("a type is missing")
      case scalar => prim(scalar)
    }

    private def compileUnion(declaredMembers: Vector[Type]): Node = {
      val members = mutable.ArrayBuffer.empty[(String, Node)]
      var nullable = false
      var unnamed = ""
      val seen = mutable.Map.empty[String, String]
      val it = declaredMembers.iterator
      while (it.hasNext) {
        val m = it.next()
        if (m == Type.Null) {
          if (nullable) throw new EncodeException("a union with Null twice")
          nullable = true
        } else {
          val name = m match {
            case Type.Union(_) => throw new EncodeException("a union is a member of a union only through a declared type")
            // No name: good as the one type of T?, and refused below among other members.
            case Type.List(_) | Type.Map(_, _) => ""
            case Type.Named(n) => declared.get(n.toLowerCase(java.util.Locale.ROOT)).map(_.name).getOrElse(n)
            case null => throw new EncodeException("a type is missing")
            case scalar => Type.word(scalar)
          }
          val n = compile(m)
          if (n.kind == Node.Union || n.kind == Node.Nullable) throw new EncodeException(s"the member $name of a union is itself a union")
          if (name.isEmpty) unnamed = n.name
          val lower = name.toLowerCase(java.util.Locale.ROOT)
          seen.get(lower).foreach(other => throw new EncodeException(s"a union with the members $other and $name, which are one name"))
          seen(lower) = name
          members += ((name, n))
        }
      }
      if (members.isEmpty) throw new EncodeException("a union with no member that is not Null")
      if (members.length == 1 && !nullable) throw new EncodeException(s"a union of the one member ${members(0)._1}")
      if (members.length == 1) {
        val n = new Node(Node.Nullable, members(0)._2.name + "?")
        n.elem = members(0)._2
        return n
      }
      if (unnamed.nonEmpty) throw new EncodeException(s"$unnamed is a member of a union only through a declared type, which gives the member a name")
      val sorted = members.toVector.sortBy(_._1.toLowerCase(java.util.Locale.ROOT))
      val u = new Node(Node.Union, sorted.map(_._1).mkString(" | "))
      u.nullable = nullable
      u.members = sorted.map(_._2)
      u.memberNames = sorted.map(_._1)
      u
    }

    private def named(name: String): Node = {
      val lower = name.toLowerCase(java.util.Locale.ROOT)
      val known = nodes.getOrElse(lower, null)
      if (known != null) return known
      val decl = declared.getOrElse(lower, throw new EncodeException(s"the descriptor names the type $name and does not declare it"))
      decl.is match {
        case Shape.Over(carrier) =>
          if (resolving(lower)) throw new EncodeException(s"the type ${decl.name} is over itself")
          resolving += lower
          var n =
            try compile(carrier)
            catch { case e: EncodeException => throw e.at(decl.name) }
            finally resolving -= lower
          // A union the model names is called by the name.
          if (n.kind == Node.Union || n.kind == Node.Nullable) n = n.copyNamed(decl.name)
          nodes(lower) = n
          n
        case Shape.Record(fields) =>
          val n = new Node(Node.Record, decl.name)
          nodes(lower) = n
          this.fields(n, fields)
          n
        case Shape.Enum(cases) =>
          val n = new Node(Node.Enum, decl.name)
          nodes(lower) = n
          if (cases.isEmpty) throw new EncodeException(s"${decl.name}: an enum with no case")
          val seen = mutable.Set.empty[String]
          // A loop, as the one in fields is: compile calls itself for each type open, and closures would take several times
          // the thread's stack.
          val built = mutable.ArrayBuffer.empty[(String, Node)]
          val it = cases.iterator
          while (it.hasNext) {
            val k = it.next()
            if (k.name.isEmpty || !seen.add(k.name.toLowerCase(java.util.Locale.ROOT))) throw new EncodeException(decl.name + ": the case \"" + k.name + "\" is declared twice, or has no name")
            if (!isName(k.name, "")) throw new EncodeException(decl.name + ": the case \"" + k.name + "\" is not a name: " + nameRule)
            var record: Node = null
            if (k.fields.isDefined) {
              if (k.fields.get.isEmpty) throw new EncodeException(s"${decl.name}.${k.name}: a case that has fields has one field at the least")
              record = new Node(Node.Record, decl.name + "." + k.name)
              this.fields(record, k.fields.get)
              n.anyFields = true
            }
            built += ((k.name, record))
          }
          val sorted = built.toVector.sortBy(_._1.toLowerCase(java.util.Locale.ROOT))
          n.caseNames = sorted.map(_._1)
          n.caseRecords = sorted.map(_._2)
          n
      }
    }

    private def fields(n: Node, fields: Vector[Field]): Unit = {
      val byLower = mutable.Map.empty[String, Int]
      n.fields = new Array[NodeField](fields.length)
      var i = 0
      while (i < fields.length) {
        val f = fields(i)
        val lower = f.name.toLowerCase(java.util.Locale.ROOT)
        if (f.name.isEmpty || byLower.contains(lower)) throw new EncodeException(n.name + ": the field \"" + f.name + "\" is declared twice, or has no name")
        if (!isName(f.name, "")) throw new EncodeException(n.name + ": the field \"" + f.name + "\" is not a name: " + nameRule)
        if (lower == "case") throw new EncodeException(s"${n.name}: case is not a field's name")
        val tpe = try compile(f.tpe) catch { case e: EncodeException => throw e.at(n.name + "." + f.name) }
        byLower(lower) = i
        val nf = new NodeField(f.name, lower, tpe)
        n.fields(i) = nf
        f.default.foreach { text =>
          nf.hasDefault = true
          defaults += ((nf, text, n.name + "." + f.name))
        }
        i += 1
      }
      // Every name is in byLower before the aliases, so an alias that is a later field's name is refused too.
      for ((f, i) <- fields.zipWithIndex; a <- f.aliases) {
        val lower = a.toLowerCase(java.util.Locale.ROOT)
        if (lower == "case") throw new EncodeException(s"${n.name}: case is not a field's alias")
        if (a.isEmpty || byLower.contains(lower))
          throw new EncodeException(n.name + ": the field " + f.name + "'s alias \"" + a + "\" is already a name of a field of " + n.name + ", or is empty")
        byLower(lower) = i
        n.fields(i).aliases :+= lower
      }
      n.byLower = byLower.toMap
      n.wire = fields.indices.sortBy(i => n.fields(i).lower).toArray
      n.fieldList = fields.map(_.name).mkString(", ")
    }

  }
}
