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

What `codecgen_java.cp` (godev, `model/generators`) is to write for `{ id: Str, qty: Int }`, and what the library
serves. The generator is not written yet; `src/test/java/io/accur8/encode/Orders.java` is a model with an enum, a
list, a default and aliases written by hand in this shape, and its test holds it to the Schema of the same descriptor.

    public final class Messages {
      public record Order(String id, long qty) {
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
            at = "Order.id"; var v0 = r.str();
            at = "Order.qty"; var v1 = r.integer();
            return new Order(v0, v1);
          } catch (EncodeException e) { throw e.at(at); }
        }
        // writeJson and readJson
        public static final Codec<Order> CODEC = new Codec<>("Order", SCHEMA, Order::write, Order::read,
            Order::writeJson, Order::readJson, JSON_SCHEMA, DESCRIPTOR);
      }
    }

- **One file for a model**, as the other languages have: every type of the model is nested in one class, `Messages`.
  Java lets a file have one public type at its top, and `build.py` writes one file for a model.
- **The place of an error.** `at` is the field under way, and the one `catch` puts it before the error. Before a call
  whose error says its own place (`r.record`, `r.unknown`, `Encode.jsonTwice`, `Encode.noCase`), `at` is null, and
  `EncodeException.at(null)` is the error as it is.
- **A name Java does not take** is written with `_` after it: a word of the language (`default_`, `package_`), a method
  every object has that a record's field cannot be named for (`hashCode_`, `toString_`, `getClass_`, `notify_`,
  `notifyAll_`, `wait_`, `clone_`, `finalize_`), and the generated constants' names. The name in JSON, in the
  descriptor and in an error is the model's.
- An enum whose cases have no fields is a Java `enum`. An enum with a case that has fields, and a union, are sealed
  interfaces of records.
- A nullable field is an `Optional`, a list a `List`, a Map a `Map`; what a reader answers cannot be changed.

## Working here

    nix develop .#java --command bash -c 'cd java && sbt test'
    nix develop .#java --command bash -c 'cd java && sbt test publishRelease'   # io.accur8 % encode % 0.1.0-<yyyyMMdd_HHmm>_<branch>

    nix develop .#java --command bash -c 'cd compare && sbt run'       # the Java library against the Scala library

`../compare` reads the vectors, whole and damaged at random, with both libraries, and fails when one answers other bytes
or another error than the other: a change to what one of the two answers is made to both. Two things differ that it does
not look at: Scala's `Reader.skip` calls itself for each value inside a value, so a message nested some tens of thousands
deep ends in a `StackOverflowError`, which Java's does not; and a thread interrupted while it waits for the registry gets
an `InterruptedException` in Scala and a `CancellationException` in Java.

The build is sbt's, as the Scala library's is, and the version and the publishing are one file for both,
`../scala/project/Publishing.scala`.
