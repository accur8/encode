package io.accur8.encode;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Base64;

/**
 * Writes the values of one message as JSON text, in UTF-8. The JSON form of a value (spec/README.md, section 4) is the
 * form a person reads and a caller that is not generated from the model writes:
 *
 * <pre>
 *   Str, Int, Bool   a string, a number, true or false
 *   Bytes            a string, base64
 *   null             null
 *   a list           an array
 *   a record         an object, a field under the field's name. A reader matches a name without regard to case and
 *                    gives a field the object does not have the field's default. A writer writes every field, one
 *                    that holds its default and one that is null too.
 *   a Map            a list of [key, value] pairs, each key as its own type writes
 *   an enum's case   the case's name, or {"case": name, ...the case's fields} for a case with fields
 *   a union          {"the member's type": value}
 * </pre>
 */
public final class JsonWriter {
  private static final String HEX_DIGITS = "0123456789abcdef";
  final Buf buf;

  public JsonWriter() {
    this(new Buf());
  }

  public JsonWriter(Buf buf) {
    this.buf = buf;
  }

  public Buf buf() {
    return buf;
  }

  public byte[] toByteArray() {
    return buf.toByteArray();
  }

  /** A name as JSON, and the colon: what field takes. */
  public static byte[] member(String name) {
    var w = new JsonWriter();
    w.str(name);
    w.raw(':');
    return w.toByteArray();
  }

  /** One character of JSON's own: a bracket, a comma. */
  public void raw(char c) {
    buf.put(c);
  }

  public void nul() {
    buf.putAscii("null");
  }

  public void bool(boolean v) {
    buf.putAscii(v ? "true" : "false");
  }

  public void integer(long i) {
    buf.putDecimal(i);
  }

  /** s as a JSON string. */
  public void str(String s) {
    buf.put('"');
    int n = s.length();
    char[] cs = buf.chars(s);
    int start = 0;
    for (int i = 0; i < n; i++) {
      char c = cs[i];
      if (c < 0x20 || c == '"' || c == '\\') {
        buf.putUtf8(cs, start, i);
        switch (c) {
          case '"', '\\' -> buf.put('\\', c);
          case '\n' -> buf.put('\\', 'n');
          case '\r' -> buf.put('\\', 'r');
          case '\t' -> buf.put('\\', 't');
          default -> {
            buf.putAscii("\\u00");
            buf.put(HEX_DIGITS.charAt(c >> 4), HEX_DIGITS.charAt(c & 0xf));
          }
        }
        start = i + 1;
      }
    }
    buf.putUtf8(cs, start, n);
    buf.put('"');
  }

  public void bytes(byte[] v) {
    buf.put('"');
    buf.put(Base64.getEncoder().encode(v));
    buf.put('"');
  }

  public void num(BigDecimal n) {
    buf.putAscii(Prims.numText(n));
  }

  /** The Timestamp as text. A Timestamp outside the years 0000 to 9999 is refused. */
  public void timestamp(Instant t) {
    buf.put('"');
    Prims.putTimestamp(buf, t);
    buf.put('"');
  }

  public void duration(Duration d) {
    str(Prims.durationText(d));
  }

  /** The Date as text: "2026-10-26". A Date outside the years 0000 to 9999 is refused. */
  public void date(LocalDate d) {
    str(Prims.dateText(d));
  }

  /** The Time as text: "14:30:00.000". */
  public void time(LocalTime t) {
    str(Prims.timeText(t));
  }

  /** The Money as text: the amount as a Num is written, a space, the currency: "12.50 USD". */
  public void money(Money m) {
    str(m.toString());
  }

  /** The value in place. */
  public void json(Json j) {
    if (j == null || j.text().isEmpty()) nul();
    else buf.putUtf8(j.text());
  }

  /**
   * A record's next field: a comma when the field is not the first, then the field's name as JSON and the colon, which
   * {@code member} holds already written.
   */
  public void field(boolean first, byte[] member) {
    if (!first) buf.put(',');
    buf.put(member);
  }

  /**
   * Opens an enum's case that has fields: {"case":"name" . The case's fields as a record are next (written whole, as
   * {...}), then caseEnd.
   */
  public void caseFields(String name) {
    buf.putAscii("{\"case\":");
    str(name);
  }

  /**
   * Closes what caseFields opened. at: the length of the text when the fields' record was begun. The record's opening
   * { becomes the comma after the case's name, so the fields are members of the one object; a case that has fields
   * writes one, so the record is never {}.
   */
  public void caseEnd(int at) {
    buf.set(at, ',');
  }

  /** Opens a union's member: {"name": . The value is next, then raw('}'). */
  public void tag(String name) {
    buf.put('{');
    str(name);
    buf.put(':');
  }
}
