package io.accur8.encode;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * All of a type (spec/README.md, section 8): what the canonical text says, and the three things the JSON form needs
 * that the canonical text does not hold: a field's name as the model writes the name, the name of each member of a
 * union, and the value of each default.
 *
 * <p>A Descriptor is data. Schema.compile makes the Schema that reads and writes values of the type.
 *
 * @param types the records, the enums and the types over a carrier, each declared once
 * @param root the type the Descriptor describes
 */
public record Descriptor(List<Declared> types, Type root) {

  /** One type of a Descriptor's types, named where the type is used. */
  public record Declared(String name, Shape is) {}

  /** What a Declared is. */
  public sealed interface Shape {}

  public record RecordShape(List<Field> fields) implements Shape {
    public RecordShape(Field... fields) {
      this(List.of(fields));
    }
  }

  public record EnumShape(List<Case> cases) implements Shape {
    public EnumShape(Case... cases) {
      this(List.of(cases));
    }
  }

  /** A type of the model's own over a carrier, as an opaque type or a named union is. */
  public record OverShape(Type carrier) implements Shape {}

  /**
   * A field of a record or of an enum's case.
   *
   * @param defaultValue the default's value in the JSON form of the field's type; empty for a field that has none
   * @param aliases the names the field had before a rename (spec/README.md, section 12), which are not in the canonical
   *     text
   */
  public record Field(String name, Type type, Optional<Json> defaultValue, List<String> aliases) {
    public Field(String name, Type type) {
      this(name, type, Optional.empty(), List.of());
    }

    /** A field whose default is a text in JSON. */
    public Field(String name, Type type, String defaultJson) {
      this(name, type, Optional.of(new Json(defaultJson)), List.of());
    }
  }

  /** A case of an enum. fields: empty for a case that has no fields. */
  public record Case(String name, Optional<List<Field>> fields) {
    public Case(String name, Field... fields) {
      this(name, fields.length == 0 ? Optional.empty() : Optional.of(Arrays.asList(fields)));
    }
  }
}
