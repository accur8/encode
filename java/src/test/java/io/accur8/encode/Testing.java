package io.accur8.encode;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.function.Executable;

/** What the tests share. */
final class Testing {
  private Testing() {}

  static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  static byte[] unhex(String s) {
    return HexFormat.of().parseHex(s);
  }

  static byte[] utf8(String s) {
    return s.getBytes(UTF_8);
  }

  static String text(byte[] b) {
    return new String(b, UTF_8);
  }

  static JsonReader json(String text) {
    return new JsonReader(utf8(text));
  }

  static byte[] packed(Consumer<Writer> write) {
    var w = new Writer();
    write.accept(w);
    return w.toByteArray();
  }

  static String written(Consumer<JsonWriter> write) {
    var w = new JsonWriter();
    write.accept(w);
    return text(w.toByteArray());
  }

  /** read is refused with the error want, whole. */
  static void refused(String what, String want, Executable read) {
    assertEquals(want, assertThrows(EncodeException.class, read, what).getMessage(), what);
  }

  /** read is refused with an error that has want in it. */
  static void refusedWith(String what, String want, Executable read) {
    String message = assertThrows(EncodeException.class, read, what).getMessage();
    assertTrue(message.contains(want), what + ": " + message + "; want \"" + want + "\"");
  }

  /** JSON text with no space outside a string. */
  static String compact(String text) {
    var out = new StringBuilder();
    boolean inString = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (inString) {
        out.append(c);
        if (c == '\\') out.append(text.charAt(++i));
        else if (c == '"') inString = false;
      } else if (c == '"') {
        inString = true;
        out.append(c);
      } else if (!Character.isWhitespace(c)) out.append(c);
    }
    return out.toString();
  }

  /** The vector files of a directory below the repository's root. */
  static List<Path> vectorFiles(String dir) {
    Path at = Stream.of("..", ".").map(up -> Path.of(up, dir)).filter(Files::isDirectory).findFirst().orElseThrow();
    try (var files = Files.list(at)) {
      return files.filter(f -> f.toString().endsWith(".json")).sorted().toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static byte[] bytesOf(Path file) {
    try {
      return Files.readAllBytes(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** A list of records of a value a Schema read, each as its fields. */
  static List<List<Object>> records(Object list) {
    return ((List<?>) list).stream().map(x -> ((RecordValue) x).fields()).toList();
  }

  /** A long input by a rule: each part's text so many times over (vectors/README.md). */
  static String repeated(Object parts) {
    var out = new StringBuilder();
    for (var part : records(parts)) out.append(((String) part.get(0)).repeat(Math.toIntExact((Long) part.get(1))));
    return out.toString();
  }

  /** The declared types of a group's member "deep", and of a long input. */
  static final Descriptor.Declared PART = new Descriptor.Declared("Part", new Descriptor.RecordShape(
      new Descriptor.Field("text", Type.STR), new Descriptor.Field("times", Type.INT, "1")));

  static final Type PARTS = Type.nullable(new Type.Named("Parts"));
  static final Descriptor.Declared PARTS_LIST = new Descriptor.Declared("Parts", new Descriptor.OverShape(new Type.List(new Type.Named("Part"))));

  /** read is refused with an error that ends with want. */
  static void refusedEnding(String what, String want, Executable read) {
    String message = assertThrows(EncodeException.class, read, what).getMessage();
    String end = message.substring(Math.max(0, message.length() - 200));
    assertTrue(message.endsWith(want), what + ": ..." + end + "; want \"" + want + "\"");
  }

  static String jsonText(Object json) {
    return ((Json) json).text();
  }
}
