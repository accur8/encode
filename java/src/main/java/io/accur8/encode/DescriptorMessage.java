package io.accur8.encode;

import io.accur8.encode.Descriptor.Case;
import io.accur8.encode.Descriptor.Declared;
import io.accur8.encode.Descriptor.EnumShape;
import io.accur8.encode.Descriptor.Field;
import io.accur8.encode.Descriptor.OverShape;
import io.accur8.encode.Descriptor.RecordShape;
import io.accur8.encode.Descriptor.Shape;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * A Descriptor is itself a message (spec/README.md, section 8): a value of the type Descriptor, which OF_DESCRIPTOR
 * describes. A Descriptor is read and written by that type's Schema, in the JSON form and in the msgpack form, as any
 * message is.
 */
public final class DescriptorMessage {
  private DescriptorMessage() {}

  private static Type named(String name) {
    return new Type.Named(name);
  }

  private static Type listOf(Type t) {
    return new Type.List(t);
  }

  /** The Descriptor of the type Descriptor. */
  public static final Descriptor OF_DESCRIPTOR = new Descriptor(
      List.of(
          new Declared("Descriptor", new RecordShape(new Field("types", listOf(named("Declared"))), new Field("root", named("Type")))),
          new Declared("Declared", new RecordShape(new Field("name", Type.STR), new Field("is", named("Shape")))),
          new Declared("Shape", new EnumShape(
              new Case("Record", new Field("fields", listOf(named("Field")))),
              new Case("Enum", new Field("cases", listOf(named("Case")))),
              new Case("Over", new Field("carrier", named("Type"))))),
          new Declared("Type", new EnumShape(Stream.concat(
              Arrays.stream(Type.Scalar.values()).map(s -> new Case(s.word())),
              Stream.of(
                  new Case("List", new Field("of", named("Type"))),
                  new Case("Map", new Field("key", named("Type")), new Field("value", named("Type"))),
                  new Case("Union", new Field("members", listOf(named("Type")))),
                  new Case("Named", new Field("name", Type.STR)))).toList())),
          new Declared("Field", new RecordShape(new Field("name", Type.STR), new Field("type", named("Type")),
              new Field("default", Type.nullable(named("Default"))), new Field("aliases", Type.nullable(listOf(Type.STR))))),
          new Declared("Default", new RecordShape(new Field("value", Type.JSON))),
          new Declared("Case", new RecordShape(new Field("name", Type.STR), new Field("fields", Type.nullable(listOf(named("Field"))))))),
      named("Descriptor"));

  /** The Schema of the type Descriptor. */
  // Under the default and not the shared context's setting: a program that sets a low one still reads descriptors.
  public static final Schema SCHEMA = Schema.compile(OF_DESCRIPTOR, MarshalConfig.DEFAULT_MAX_SCHEMA_TEXT, 0);

  // The enums Shape and Type of the type Descriptor, each case's name at the case's index in the msgpack form.
  private static final List<String> SHAPE_CASES = sorted(List.of("Record", "Enum", "Over"));
  private static final List<String> TYPE_CASES = sorted(Type.words());

  private static List<String> sorted(List<String> names) {
    return names.stream().sorted(String.CASE_INSENSITIVE_ORDER).toList();
  }

  /** A Descriptor from the JSON form. */
  public static Descriptor readJson(byte[] text) {
    return descriptorOf(SCHEMA.decodeJson(text, false, Schema.MAX_DESCRIPTOR_DEPTH));
  }

  /** A Descriptor from the msgpack form. */
  public static Descriptor read(byte[] b) {
    return descriptorOf(SCHEMA.decode(b, Schema.MAX_DESCRIPTOR_DEPTH));
  }

  /** The Descriptor in the JSON form. */
  public static byte[] json(Descriptor d) {
    return SCHEMA.encodeJson(valueOf(d));
  }

  /** The Descriptor in the msgpack form. */
  public static byte[] msgpack(Descriptor d) {
    return SCHEMA.encode(valueOf(d));
  }

  // --- from a value of the type Descriptor ---

  private static List<Object> fields(Object record) {
    return ((RecordValue) record).fields();
  }

  private static <T> List<T> mapped(Object list, Function<Object, T> f) {
    return ((List<?>) list).stream().<T>map(f::apply).toList();
  }

  private static Descriptor descriptorOf(Object v) {
    var d = fields(v);
    return new Descriptor(mapped(d.get(0), x -> {
      var t = fields(x);
      return new Declared((String) t.get(0), shapeOf((CaseValue) t.get(1)));
    }), typeOf(d.get(1)));
  }

  private static Shape shapeOf(CaseValue shape) {
    Object held = shape.fields().fields().get(0);
    return switch (SHAPE_CASES.get(shape.index())) {
      case "Record" -> new RecordShape(fieldsOf(held));
      case "Enum" -> new EnumShape(mapped(held, x -> {
        var k = fields(x);
        return new Case((String) k.get(0), Optional.ofNullable(k.get(1)).map(DescriptorMessage::fieldsOf));
      }));
      default -> new OverShape(typeOf(held));
    };
  }

  private static List<Field> fieldsOf(Object v) {
    return mapped(v, x -> {
      var f = fields(x);
      return new Field((String) f.get(0), typeOf(f.get(1)), Optional.ofNullable(f.get(2)).map(d -> (Json) fields(d).get(0)),
          f.get(3) == null ? List.of() : mapped(f.get(3), a -> (String) a));
    });
  }

  private static Type typeOf(Object v) {
    var c = (CaseValue) v;
    String word = TYPE_CASES.get(c.index());
    if (c.fields() == null) return Arrays.stream(Type.Scalar.values()).filter(s -> s.word().equals(word)).findFirst().orElseThrow();
    var f = c.fields().fields();
    return switch (word) {
      case "List" -> new Type.List(typeOf(f.get(0)));
      case "Map" -> new Type.Map(typeOf(f.get(0)), typeOf(f.get(1)));
      case "Union" -> new Type.Union(mapped(f.get(0), DescriptorMessage::typeOf));
      default -> new Type.Named((String) f.get(0));
    };
  }

  // --- to a value of the type Descriptor ---

  private static Object valueOf(Descriptor d) {
    return new RecordValue(values(d.types(), t -> new RecordValue(t.name(), valueOf(t.is()))), valueOf(d.root()));
  }

  private static <T> List<Object> values(List<T> list, Function<T, Object> f) {
    return Collections.unmodifiableList(list.stream().map(f).toList());
  }

  private static CaseValue shape(String name, Object held) {
    return new CaseValue(SHAPE_CASES.indexOf(name), new RecordValue(held));
  }

  private static Object valueOf(Shape s) {
    return switch (s) {
      case RecordShape(var fields) -> shape("Record", valueOf(fields));
      case EnumShape(var cases) -> shape("Enum", values(cases, k -> new RecordValue(k.name(), k.fields().map(DescriptorMessage::valueOf).orElse(null))));
      case OverShape(var carrier) -> shape("Over", valueOf(carrier));
    };
  }

  private static List<Object> valueOf(List<Field> fields) {
    return values(fields, f -> new RecordValue(f.name(), valueOf(f.type()),
        f.defaultValue().map(j -> new RecordValue((Object) j)).orElse(null), f.aliases().isEmpty() ? null : f.aliases()));
  }

  private static Object valueOf(Type t) {
    if (t == null) throw new EncodeException("a type is missing");
    RecordValue fields = switch (t) {
      case Type.Scalar s -> null;
      case Type.List(Type of) -> new RecordValue(valueOf(of));
      case Type.Map(Type key, Type value) -> new RecordValue(valueOf(key), valueOf(value));
      case Type.Union(var members) -> new RecordValue((Object) values(members, DescriptorMessage::valueOf));
      case Type.Named(String name) -> new RecordValue(name);
    };
    return new CaseValue(TYPE_CASES.indexOf(t.word()), fields);
  }
}
