package a8.encode

/** A Descriptor is itself a message (spec/README.md, section 8): a value of the type Descriptor, which
  * ofDescriptor describes. A Descriptor is read and written by that type's Schema, in the JSON form and in the
  * msgpack form, as any message is.
  */
object DescriptorMessage {

  /** The Descriptor of the type Descriptor. */
  val ofDescriptor: Descriptor = {
    def named(name: String): Type = Type.Named(name)
    def listOf(t: Type): Type = Type.List(t)
    def nullable(t: Type): Type = Type.Union(Vector(t, Type.Null))
    val bare = Type.words.take(Type.List(Type.Str).ordinal).map(Case(_))
    def withFields(name: String, fields: Field*): Case = Case(name, Some(fields.toVector))
    Descriptor(
      root = named("Descriptor"),
      types = Vector(
        Declared("Descriptor", Shape.Record(Vector(Field("types", listOf(named("Declared"))), Field("root", named("Type"))))),
        Declared("Declared", Shape.Record(Vector(Field("name", Type.Str), Field("is", named("Shape"))))),
        Declared("Shape", Shape.Enum(Vector(
          withFields("Record", Field("fields", listOf(named("Field")))),
          withFields("Enum", Field("cases", listOf(named("Case")))),
          withFields("Over", Field("carrier", named("Type")))))),
        Declared("Type", Shape.Enum(bare ++ Vector(
          withFields("List", Field("of", named("Type"))),
          withFields("Map", Field("key", named("Type")), Field("value", named("Type"))),
          withFields("Union", Field("members", listOf(named("Type")))),
          withFields("Named", Field("name", Type.Str))))),
        Declared("Field", Shape.Record(Vector(Field("name", Type.Str), Field("type", named("Type")), Field("default", nullable(named("Default"))), Field("aliases", nullable(listOf(Type.Str)))))),
        Declared("Default", Shape.Record(Vector(Field("value", Type.Json)))),
        Declared("Case", Shape.Record(Vector(Field("name", Type.Str), Field("fields", nullable(listOf(named("Field")))))))))
  }

  /** The Schema of the type Descriptor. */
  // Under the default and not the shared context's setting: a program that sets a low one still reads descriptors.
  lazy val schema: Schema = Schema.compile(ofDescriptor, MarshalConfig.defaultMaxSchemaText, 0)

  /** A Descriptor from the JSON form. */
  def readJson(text: Array[Byte]): Descriptor = descriptorOf(schema.decodeJson(text, false, Schema.maxDescriptorDepth))

  /** A Descriptor from the msgpack form. */
  def read(b: Array[Byte]): Descriptor = descriptorOf(schema.decode(b, Schema.maxDescriptorDepth))

  /** The Descriptor in the JSON form. */
  def json(d: Descriptor): Array[Byte] = schema.encodeJson(valueOf(d))

  /** The Descriptor in the msgpack form. */
  def msgpack(d: Descriptor): Array[Byte] = schema.encode(valueOf(d))

  // The enums Shape and Type of the type Descriptor, each case's index by the case's name. The indexes are the
  // msgpack form's: the cases in the order of their names in lower case.
  private lazy val shapeCases: Vector[String] = Vector("Record", "Enum", "Over").sortBy(_.toLowerCase(java.util.Locale.ROOT))
  private lazy val typeCases: Vector[String] = Type.words.sortBy(_.toLowerCase(java.util.Locale.ROOT))

  private def fieldsOf(v: Any): Vector[Field] =
    v.asInstanceOf[Vector[Any]].map { x =>
      val f = x.asInstanceOf[Record].fields
      Field(f(0).asInstanceOf[String], typeOf(f(1)), Option(f(2)).map(_.asInstanceOf[Record].fields(0).asInstanceOf[Json]),
        Option(f(3)).map(_.asInstanceOf[Vector[Any]].map(_.asInstanceOf[String])).getOrElse(Vector.empty))
    }

  private def typeOf(v: Any): Type = {
    val c = v.asInstanceOf[CaseValue]
    def field(i: Int): Any = c.fields.fields(i)
    typeCases(c.index) match {
      case "List" => Type.List(typeOf(field(0)))
      case "Map" => Type.Map(typeOf(field(0)), typeOf(field(1)))
      case "Union" => Type.Union(field(0).asInstanceOf[Vector[Any]].map(typeOf))
      case "Named" => Type.Named(field(0).asInstanceOf[String])
      case word => Type.fromOrdinal(Type.words.indexOf(word))
    }
  }

  /** The Descriptor a value of the type Descriptor holds. */
  private def descriptorOf(v: Any): Descriptor = {
    val rec = v.asInstanceOf[Record].fields
    val types = rec(0).asInstanceOf[Vector[Any]].map { x =>
      val t = x.asInstanceOf[Record].fields
      val shape = t(1).asInstanceOf[CaseValue]
      val held = shape.fields.fields(0)
      val is = shapeCases(shape.index) match {
        case "Record" => Shape.Record(fieldsOf(held))
        case "Enum" =>
          Shape.Enum(held.asInstanceOf[Vector[Any]].map { c =>
            val k = c.asInstanceOf[Record].fields
            Case(k(0).asInstanceOf[String], Option(k(1)).map(fieldsOf))
          })
        case _ => Shape.Over(typeOf(held))
      }
      Declared(t(0).asInstanceOf[String], is)
    }
    Descriptor(types, typeOf(rec(1)))
  }

  private def valueOfFields(fields: Vector[Field]): Vector[Any] =
    fields.map(f => Record(Vector(f.name, valueOfType(f.tpe), f.default.map(j => Record(Vector(j))).orNull, if (f.aliases.isEmpty) null else f.aliases)))

  private def valueOfType(t: Type): Any = {
    if (t == null) throw new EncodeException("a type is missing")
    val index = typeCases.indexOf(Type.word(t))
    t match {
      case Type.List(of) => CaseValue(index, Record(Vector(valueOfType(of))))
      case Type.Map(key, value) => CaseValue(index, Record(Vector(valueOfType(key), valueOfType(value))))
      case Type.Union(members) => CaseValue(index, Record(Vector(members.map(valueOfType))))
      case Type.Named(name) => CaseValue(index, Record(Vector(name)))
      case _ => CaseValue(index)
    }
  }

  /** The Descriptor as a value of the type Descriptor. */
  private def valueOf(d: Descriptor): Any = {
    val types = d.types.map { t =>
      val shape = t.is match {
        case Shape.Record(fields) => CaseValue(shapeCases.indexOf("Record"), Record(Vector(valueOfFields(fields))))
        case Shape.Enum(cases) =>
          CaseValue(shapeCases.indexOf("Enum"), Record(Vector(cases.map(k => Record(Vector(k.name, k.fields.map(valueOfFields).orNull))))))
        case Shape.Over(carrier) => CaseValue(shapeCases.indexOf("Over"), Record(Vector(valueOfType(carrier))))
      }
      Record(Vector(t.name, shape))
    }
    Record(Vector(types, valueOfType(d.root)))
  }
}
