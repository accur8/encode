# The Java library of Accur8 Encode

The readers and writers of a checkpoint model's types in msgpack and in JSON, and Schema, for a program in Java 25
or later and for any other language of the JVM. The library has no dependency: no Scala library, and nothing beyond
the JDK. The spec is `../spec/README.md`, and the tests run every file of `../vectors`.

    libraryDependencies += "io.accur8" % "encode" % "<version>"      // one %: no Scala version in the name

## Beside the Scala library

The Scala library (`../scala`, the package `a8.encode`, the artifact `encode_3`) is the model of this one, and the
two do the same with the same words in their errors. The package here is `io.accur8.encode`, so a program can hold
both libraries: two of one package would be two classes of one name.

What Java makes different:

| Scala | Java | Why |
|---|---|---|
| `w.int(i)`, `r.int()` | `w.integer(i)`, `r.integer()` | `int` is a word of the language |
| `Encode.at("Order.id")(r.str())` | one `catch (EncodeException e) { throw e.at("Order.id"); }` | Scala's is inlined. A lambda at each field is an object at each field, so generated code keeps the place in a local (below) |
| `enum Type`, `enum Shape`, `enum Decoded` | sealed interfaces of records, for a `switch` with patterns | |
| `Record` (a value with no generated code) | `RecordValue` | `Record` is `java.lang.Record` |
| `Vector[T]` | an unmodifiable `List<T>` | |
| `Option[T]` | `Optional<T>` | |
| `Resolver` answers `Either[String, A]` | `Resolver`'s operations throw | |

Whether one of the two is to become a thin layer over the other, so there is one JVM implementation to keep, is not
decided, for encode as for mesh's clients (FEATURE-20261230-mesh-plain-java-client).

`EncodeException` is unchecked, so a codec's functions are method references. `Codec` and `MarshalConfig` are classes
and not records: generated code in other repositories calls `Codec`'s constructor, and a member added later is one more
constructor beside it.

## A generated message

What `codecgen_java.cp` (godev, `model/generators`) writes for `{ id: Str, qty: Int = 7 }`, the JSON codec and the
comments left out:

    public final class Messages {
      private Messages() {}

      public record Order(String id, long qty) {
        public static final String SCHEMA = "...", JSON_SCHEMA = "...", DESCRIPTOR = "...";
        public static final Codec<Order> CODEC = new Codec<>("Order", SCHEMA, Messages.Order::write, Messages.Order::read,
            Messages.Order::writeJson, Messages.Order::readJson, JSON_SCHEMA, DESCRIPTOR);

        private static final byte[] KEY$0 = JsonWriter.member("id"), NAME$0 = JsonReader.name("id");
        private static final byte[] KEY$1 = JsonWriter.member("qty"), NAME$1 = JsonReader.name("qty");

        public static void write(Writer w, Order m) {
          String at = null;
          try {
            w.arrayLen(2);
            at = "Order.id"; w.str(m.id);
            at = "Order.qty"; w.integer(m.qty);
          } catch (EncodeException e) { throw e.at(at); }
        }

        public static Order read(Reader r) {
          String at = null;
          try {
            r.record(2, "Order");
            at = "Order.id"; String v0 = r.str();
            at = "Order.qty"; long v1 = r.nil() ? 7L : r.integer();
            return new Order(v0, v1);
          } catch (EncodeException e) { throw e.at(at); }
        }
        // writeJson and readJson
      }

      public static final class Endpoints {
        private Endpoints() {}

        public static final Endpoint<Messages.Order, Messages.Done> Place =
            new Endpoint<>("orders.v1.Place", Messages.Order.CODEC, Messages.Done.CODEC);
      }
    }

godev's `pkg/wire/wiretest/java/Messages.java` is generated from a model with a field of every shape, and
`langs_test.py` beside it holds that Java to the Go codecs of the same model. `src/test/java/io/accur8/encode/Orders.java`
here is a model written by hand before the generator was, close to this shape and not the same; its test holds it to the
Schema of the same descriptor.

- **One file for a model**, as the other languages have: every type of the model is nested in one class, `Messages`.
  Java lets a file have one public type at its top, and `build.py` writes one file for a model.
- **The place of an error.** `at` is the field under way, and the one `catch` puts it before the error. Before a call
  whose error says its own place (`r.record`, `r.unknown`, `Encode.jsonTwice`, `Encode.noCase`), `at` is null, and
  `EncodeException.at(null)` is the error as it is.
- **What stands before a dot.** There Java takes a name for a local or a field in scope, and only then for a type. So a
  type of the model is written from `Messages` down (`Messages.Order.CODEC`, `Messages.Outcome.Failed.write(w, c)`),
  `Messages` has no field, and the endpoints are constants of a class of their own, `Messages.Endpoints`. It is also
  what lets a union's member have its type's name: `Target.Inner` holds a `Messages.Inner`.
- **A name Java does not take** is written with `_` after it. For a field: a word of the language (`default_`), a method
  every object has that a record's field cannot be named for (`hashCode_`, `toString_`), a generated constant (`CODEC_`),
  and a library name that stands before a dot (`Optional_`). For a type, a case or a member: a word of the language and
  each class the generated code names (`List_`, `Reader_`, `Endpoints_`); a case named as its enum is has one `_` more
  than the enum. A name that ends in `_` already gets another, so two names stay two: `default` is `default_`, and
  `default_` is `default__`. The name in JSON, in the descriptor and in an error is the model's.
- **A private name has a `$`**, which no name of a model has: `KEY$0`, `read$3`.
- An enum whose cases have no fields is a Java `enum`. An enum with a case that has fields, and a union, are sealed
  interfaces of records: `new Outcome.Failed(reason, code)`, `new Target.Str(value)`. The codec of a case is private to
  the case's record.
- A nullable field is an `Optional`, a list a `List`, a Map a `Map`. A field that is or holds a list or a Map is written
  and read by private methods of its own (`write$3`, `read$3`), so a record's own methods stay far below the 64 KB of
  code Java lets a method be.
- **What a reader answers**: a list or a Map cannot be changed; it is wrapped and not copied, and a Map keeps the order of
  the message. Room is made for at most 1,024 elements before one is read. A `byte[]` is the message's own array, which
  whoever holds the message can change.
- **`equals` and `hashCode`** of a record that holds a `byte[]`, in an `Optional`, a list or a Map too, go by its bytes.
  Every other record has Java's own.
- **Java's limits.** A record of more than 254 places of values, a `long` two and any other one, is refused when the
  code is generated. So are two types, two cases of an enum or two members of a union whose names differ only in case, and
  a type named `endpoints`: their classes would be one file on a Mac. A text past what one constant holds, such as a long descriptor, is several constants joined by
  `concat`, which `javac` does not fold into one again.

## Working here

    nix develop .#java --command bash -c 'cd java && sbt test'
    nix develop .#java --command bash -c 'cd java && sbt test publishRelease'   # io.accur8 % encode % 0.1.0-<yyyyMMdd_HHmm>_<branch>

    nix develop .#java --command bash -c 'cd compare && sbt run'       # the Java library against the Scala library

`../compare` reads the vectors, whole and damaged at random, with both libraries, and fails when one answers other bytes
or another error than the other: a change to what one of the two answers is made to both. One thing differs that it does
not look at: a thread interrupted while it waits for the registry gets an `InterruptedException` in Scala and a
`CancellationException` in Java.

The build is sbt's, as the Scala library's is, and the version and the publishing are one file for both,
`../scala/project/Publishing.scala`.
