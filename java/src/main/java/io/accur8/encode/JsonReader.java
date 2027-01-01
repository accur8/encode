package io.accur8.encode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;

/**
 * Reads the values of one message from JSON text, in the order the text has them. A reader of a message drives one:
 * the JsonReader knows JSON, the caller knows the message.
 *
 * <p>A name the record does not have is refused, the name and the record's fields in the error, unless passUnknown is
 * set: for a server that takes requests written for a later model than its own.
 */
public final class JsonReader {
  private final byte[] b;
  private final boolean passUnknown;
  private int i = 0;
  // the last name nextKey read: the bytes between the name's quotes, and whether a backslash is among them
  private int keyFrom = 0;
  private int keyTo = 0;
  private boolean keyEscaped = false;
  // how many arrays and objects are open, and how many may be (MarshalConfig.maxDepth)
  private int depth = 0;
  private final int limit;

  /** How many arrays and objects are open. */
  int openContainers() {
    return depth;
  }

  /** What the defaults of a schema may still come to, while the reader reads one (Compiler); null: it reads a message. */
  DefaultsRoom room;

  /** A reader held to the shared context's maxDepth, which refuses a name a record does not have. */
  public JsonReader(byte[] b) {
    this(b, false);
  }

  /** A reader held to the shared context's maxDepth. */
  public JsonReader(byte[] b, boolean passUnknown) {
    this(b, passUnknown, MarshalContext.SHARED.maxDepth());
  }

  JsonReader(byte[] b, boolean passUnknown, int limit) {
    this.b = b;
    this.passUnknown = passUnknown;
    this.limit = limit;
  }

  public boolean passUnknown() {
    return passUnknown;
  }

  /** Where the reader is. */
  public int position() {
    return i;
  }

  private void space() {
    while (i < b.length && Prims.isSpace(b[i])) i++;
  }

  private static boolean isDigit(byte c) {
    return c >= '0' && c <= '9';
  }

  /** What the next value in the text is, for an error to say. */
  private String kindName() {
    if (i >= b.length) return "the end of the text";
    char c = (char) (b[i] & 0xff);
    return switch (c) {
      case '"' -> "a string";
      case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> "a number";
      case '{' -> "an object";
      case '[' -> "an array";
      case 't', 'f' -> "a boolean";
      case 'n' -> "null";
      default -> "'" + c + "'";
    };
  }

  private EncodeException not(String wanted) {
    return new EncodeException("expected " + wanted + " and found " + kindName() + " at byte " + i);
  }

  /** Reads the literal w when w is next. */
  private boolean word(String w) {
    if (b.length - i < w.length()) return false;
    for (int k = 0; k < w.length(); k++) if (b[i + k] != w.charAt(k)) return false;
    i += w.length();
    return true;
  }

  /** Reads the one character c, after any space. */
  private void punct(char c, String wanted) {
    space();
    if (i >= b.length || b[i] != c) throw not(wanted);
    i++;
  }

  /** Reads the opening of an array or an object, after any space. One past the limit is refused and not read. */
  private void open(char c, String wanted) {
    space();
    if (i >= b.length || b[i] != c) throw not(wanted);
    if (depth >= limit) throw Reader.tooDeep(limit, i);
    i++;
    depth++;
  }

  /** Reads the close of an array or an object, after any space. */
  private void close(char c, String wanted) {
    punct(c, wanted);
    depth--;
  }

  /** Reads a null when a null is next, and says whether one was. */
  public boolean nul() {
    space();
    return word("null");
  }

  public boolean bool() {
    space();
    if (word("true")) return true;
    if (word("false")) return false;
    throw not("a boolean");
  }

  private static boolean inNumber(byte c) {
    return isDigit(c) || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E';
  }

  /** The text of the number that is next. */
  private String number() {
    space();
    int start = i;
    while (i < b.length && inNumber(b[i])) i++;
    if (i == start) throw not("a number");
    return new String(b, start, i - start, StandardCharsets.ISO_8859_1);
  }

  /** An Int: a number with no fraction that an Int holds, from the number's digits. */
  public long integer() {
    space();
    // Up to eighteen digits, which 64 bits hold whatever the digits are, are read in place.
    int k = i;
    boolean negative = k < b.length && b[k] == '-';
    if (negative) k++;
    int first = k;
    long v = 0;
    for (; k < b.length && k - first < 19 && isDigit(b[k]); k++) v = v * 10 + (b[k] - '0');
    int digits = k - first;
    if (digits >= 1 && digits <= 18 && !(digits > 1 && b[first] == '0') && !(k < b.length && inNumber(b[k]))) {
      i = k;
      return negative ? -v : v;
    }
    String text = number();
    try {
      if (Prims.isNum(text)) return Long.parseLong(text); // parseLong alone takes 007 and +5, which JSON does not
    } catch (NumberFormatException e) {
      // a fraction, an exponent, or past what 64 bits hold
    }
    throw new EncodeException("the number " + text + " at byte " + (i - text.length()) + " is not an Int");
  }

  // whether a backslash is in the string closingQuote went over last
  private boolean escaped = false;

  /** The place of the closing quote of the string whose opening quote is at i. Nothing is read; escaped is set. */
  private int closingQuote() {
    int k = i + 1;
    escaped = false;
    for (; k < b.length && b[k] != '"'; k++) {
      int c = b[k] & 0xff;
      if (c == '\\') {
        escaped = true;
        k++;
      } else if (c < 0x20) throw new EncodeException("a control character inside the string at byte " + i);
    }
    if (k >= b.length) throw new EncodeException("the text ends inside the string at byte " + i);
    return k;
  }

  /** Reads a string and answers what the string holds. */
  private String text(String wanted) {
    space();
    if (i >= b.length || b[i] != '"') throw not(wanted);
    int at = i;
    int end = closingQuote();
    i = end + 1;
    return escaped ? unescape(b, at + 1, end, at) : new String(b, at + 1, end - at - 1, StandardCharsets.UTF_8);
  }

  public String str() {
    return text("a string");
  }

  /** A string of base64. */
  public byte[] bytes() {
    space();
    int at = i;
    String encoded = text("a string of base64");
    // base64 is written whole, the padding with it: java.util.Base64 alone reads text with no padding.
    if (encoded.length() % 4 != 0) throw new EncodeException("the string at byte " + at + " is not base64: the padding is missing");
    try {
      return Base64.getDecoder().decode(encoded);
    } catch (IllegalArgumentException e) {
      throw new EncodeException("the string at byte " + at + " is not base64: " + e.getMessage());
    }
  }

  public BigDecimal num() {
    String text = number();
    try {
      return Prims.parseNum(text);
    } catch (EncodeException e) {
      throw new EncodeException(e.getMessage() + ", at byte " + (i - text.length()));
    }
  }

  public Instant timestamp() {
    space();
    int at = i;
    // Text with no backslash is read in place.
    if (i < b.length && b[i] == '"') {
      int k = i + 1;
      while (k < b.length && b[k] != '"' && b[k] != '\\') k++;
      if (k < b.length && b[k] == '"') {
        long millis = Prims.timestampMillis(b, i + 1, k);
        if (millis != Prims.NOT_A_TIMESTAMP) {
          i = k + 1;
          return inRange(millis, at + 1, k, at);
        }
      }
    }
    String written = text("a Timestamp, as text");
    byte[] bytes = written.trim().getBytes(StandardCharsets.ISO_8859_1);
    long millis = Prims.timestampMillis(bytes, 0, bytes.length);
    if (millis == Prims.NOT_A_TIMESTAMP)
      throw new EncodeException("a Timestamp is written 2026-10-26T14:30:00Z, not \"" + written + "\" at byte " + at);
    return inRange(millis, at + 1, i - 1, at);
  }

  /** The Timestamp of millis, whose text is b from {@code from} up to {@code to}: one outside the years 0000 to 9999 is refused. */
  private Instant inRange(long millis, int from, int to, int at) {
    if (millis < Prims.MIN_TIMESTAMP_MILLIS || millis > Prims.MAX_TIMESTAMP_MILLIS)
      throw new EncodeException("the Timestamp \"" + unescape(b, from, to, at) + "\" at byte " + at + " is outside the years 0000 to 9999");
    return Instant.ofEpochMilli(millis);
  }

  /** A value written as text, which parse reads. */
  private <T> T parsed(String wanted, Function<String, T> parse) {
    space();
    int at = i;
    String written = text(wanted);
    try {
      return parse.apply(written);
    } catch (EncodeException e) {
      throw new EncodeException(e.getMessage() + " at byte " + at);
    }
  }

  public Duration duration() {
    space();
    int at = i;
    if (i < b.length && b[i] == '"') return parsed("a Duration", Prims::parseDuration);
    if (i >= b.length || !inNumber(b[i])) throw not("a Duration: text like \"165.1 s\", or a number of milliseconds");
    String written = number();
    return Prims.durationOfNumber(written)
        .orElseThrow(() -> new EncodeException("the number " + written + " at byte " + at + " is not a number of milliseconds a Duration holds"));
  }

  public LocalDate date() {
    return parsed("a Date, as text", Prims::parseDate);
  }

  public LocalTime time() {
    return parsed("a Time, as text", Prims::parseTime);
  }

  public Money money() {
    return parsed("a Money, as text", Prims::parseMoney);
  }

  /** One value of any kind: the value's text, as the text has the value. */
  public Json json() {
    space();
    int start = i;
    skip(Integer.MAX_VALUE); // the inside of a Json is not the message's nesting
    return new Json(new String(b, start, i - start, StandardCharsets.UTF_8));
  }

  /**
   * Reads past one value of any kind: the value of a field the record does not have. The value is held to JSON's
   * grammar, so text that is not JSON is refused wherever in a message the text is, and to the limit on how deep the
   * message nests.
   */
  public void skip() {
    skip(limit);
  }

  private void skip(int limit) {
    space();
    if (i >= b.length) throw not("a value");
    int start = i;
    int end = Prims.jsonEnd(b, i, b.length, limit - depth);
    if (end < 0) {
      span(limit);
      throw new EncodeException("the value at byte " + start + " is not JSON");
    }
    i = end;
  }

  /**
   * Reads to the end of one value by its brackets and quotes alone: where text that is not JSON goes wrong, or nests
   * past the limit, for skip's error to say, as the Go library's reader says.
   */
  private void span(int limit) {
    int inside = 0;
    do {
      space();
      if (i >= b.length) throw not("a value");
      byte c = b[i];
      if (c == '{' || c == '[') {
        if (depth + inside >= limit) throw Reader.tooDeep(limit, i);
        inside++;
        i++;
      } else if (c == '}' || c == ']') {
        if (inside == 0) throw not("a value");
        inside--;
        i++;
      } else if (c == ',' || c == ':') {
        if (inside == 0) throw not("a value");
        i++;
      } else if (c == '"') text("a string");
      else if (c == '-' || isDigit(c)) number();
      else if (!word("true") && !word("false") && !word("null")) throw not("a value");
    } while (inside != 0);
  }

  /** The opening of an array. arrayMore is next, before each value. */
  public void arrayOpen() {
    open('[', "an array");
  }

  /**
   * Whether the array has another value, reading up to that value: the comma before it, or the array's close when
   * there is none. first: whether the value would be the array's first.
   */
  public boolean arrayMore(boolean first) {
    return more(first, ']', "a value or the end of the array");
  }

  private boolean more(boolean first, char closing, String wanted) {
    space();
    if (i < b.length && b[i] == closing) {
      i++;
      depth--;
      return false;
    }
    if (!first) {
      if (i >= b.length || b[i] != ',') throw not("a comma or " + closing);
      i++;
    }
    if (i >= b.length) throw not(wanted);
    return true;
  }

  /** The opening of a Map: a list of [key, value] pairs. mapMore is next. */
  public void mapOpen() {
    open('[', "a Map, which is a list of [key, value] pairs");
  }

  /**
   * Whether the Map has another pair, reading up to that pair's key. The key is next, then pairValue, the value and
   * pairEnd.
   */
  public boolean mapMore(boolean first) {
    if (!more(first, ']', "a [key, value] pair or the end of the Map")) return false;
    open('[', "a [key, value] pair");
    return true;
  }

  /** Reads from a pair's key up to the pair's value. */
  public void pairValue() {
    punct(',', "a comma and the pair's value");
  }

  /** The close of a pair. */
  public void pairEnd() {
    close(']', "the end of the pair: a key and a value");
  }

  /** The opening of an object. nextKey is next, before each value. */
  public void objectOpen() {
    open('{', "an object");
  }

  /** The next member's name and the colon; null at the object's close. */
  private String memberName(boolean first) {
    if (!more(first, '}', "a name or the end of the object")) return null;
    String out = text("a name");
    punct(':', "a colon");
    return out;
  }

  /**
   * Reads the name of a record's next field, and says whether there is one: false at the object's close. keyIs says
   * which field the name is. first: as arrayMore's.
   */
  public boolean nextKey(boolean first) {
    if (!more(first, '}', "a name or the end of the object")) return false;
    space();
    if (i >= b.length || b[i] != '"') throw not("a name");
    int end = closingQuote();
    keyFrom = i + 1;
    keyTo = end;
    keyEscaped = escaped;
    i = end + 1;
    punct(':', "a colon");
    return true;
  }

  /**
   * Whether the name nextKey read is the field {@code name}, without regard to case. name: the field's name in lower
   * case, as JsonReader.name makes one.
   */
  public boolean keyIs(byte[] name) {
    if (keyEscaped) return Arrays.equals(name(keyText()), name);
    if (keyTo - keyFrom != name.length) return false;
    for (int k = 0; k < name.length; k++) {
      byte c = b[keyFrom + k];
      if ((c >= 'A' && c <= 'Z' ? c + 32 : c) != name[k]) return false;
    }
    return true;
  }

  /** The name nextKey read, as the text has the name. */
  public String keyText() {
    return keyEscaped ? unescape(b, keyFrom, keyTo, keyFrom - 1) : new String(b, keyFrom, keyTo - keyFrom, StandardCharsets.UTF_8);
  }

  /**
   * The name of a record's next field, in lower case: a field's name is matched without regard to case. The answer is
   * null at the object's close. first: as arrayMore's.
   */
  String key(boolean first) {
    return nextKey(first) ? lower(keyText()) : null;
  }

  /** An error when anything but space follows the message. */
  public void done() {
    space();
    if (i != b.length) throw new EncodeException((b.length - i) + " bytes follow the end of the message, from byte " + i);
  }

  /** The place in names of the name that is next. what: "a case" or "a member". */
  private int index(List<String> names, String name, String what) {
    space();
    if (i >= b.length || b[i] != '"') throw not(what + " by name").at(name);
    String written;
    try {
      written = text("a name");
    } catch (EncodeException e) {
      throw e.at(name);
    }
    return nameIndex(written, names, name, what);
  }

  /**
   * What a reader of a record does with the name nextKey last read when the record has no field of that name: the name
   * and its value are read past when the reader passes unknown names over, and refused otherwise. fields: the record's
   * fields, for the error to list.
   */
  public void unknown(String record, String fields) {
    if (!passUnknown)
      throw new EncodeException(record + ": the text has the member \"" + keyText() + "\", and " + record
          + " has no field of that name: the fields of " + record + " are " + fields);
    try {
      skip();
    } catch (EncodeException e) {
      throw e.at(record);
    }
  }

  /**
   * The case of the enum {@code name}, whose cases have no fields: the case's name without regard to case. names: the
   * cases in the order of their indexes.
   */
  public int caseOf(List<String> names, String name) {
    return index(names, name, "a case");
  }

  /**
   * Which member of the union {@code name} is next, up to the value: {"name": . The value is next, and tagEnd after the
   * value. names: the members in the order of their indexes.
   */
  public int tag(List<String> names, String name) {
    String member;
    try {
      open('{', "an object with one name, a member of " + name);
      member = memberName(true);
    } catch (EncodeException e) {
      throw e.at(name);
    }
    if (member == null) throw new EncodeException(name + ": expected an object with one name, a member of " + name + ", and found an empty object");
    return nameIndex(member, names, name, "a member");
  }

  /** The close of what tag opened. */
  public void tagEnd() {
    close('}', "the end of the object: one name and its value");
  }

  /**
   * Which case of the enum {@code name}, an enum with a case that has fields, is next:
   *
   * <pre>
   *   the name alone              the answer is the case's index, and the case is read.
   *   {"case": name, ...fields}   the member "case" is found wherever the object has it, and the reader is left at
   *                               the object's opening: the answer is -1 - the index. The case's fields are read
   *                               from there as a record, which passes over "case"; skip reads past a case with none.
   * </pre>
   *
   * names: the cases in the order of their indexes.
   */
  public int caseTag(List<String> names, String name) {
    space();
    if (i >= b.length || b[i] != '{') return index(names, name, "a case");
    if (depth >= limit) throw Reader.tooDeep(limit, i).at(name);
    int open = i;
    i++;
    depth++;
    boolean found;
    try {
      found = caseMember();
    } catch (EncodeException e) {
      throw e.at(name);
    }
    if (!found)
      throw new EncodeException(name + ": the object at byte " + open + " has no member \"case\", which names a case of " + name
          + " (" + String.join(", ", names) + ")");
    int at = index(names, name, "a case");
    i = open;
    depth--;
    return -1 - at;
  }

  /** Reads an object's members up to the value of the one named "case", and says whether there is one. */
  private boolean caseMember() {
    for (String member = memberName(true); member != null; member = memberName(false)) {
      if (member.equalsIgnoreCase("case")) return true;
      // With no limit: what is passed over is read again as what it is, and may be a Json, whose inside has none.
      skip(Integer.MAX_VALUE);
    }
    return false;
  }

  // --- names and escapes ---

  /** A field's name as keyIs takes one: in lower case, in UTF-8. */
  public static byte[] name(String field) {
    return lower(field).getBytes(StandardCharsets.UTF_8);
  }

  /** s with A to Z in lower case. */
  static String lower(String s) {
    int k = 0;
    while (k < s.length() && !(s.charAt(k) >= 'A' && s.charAt(k) <= 'Z')) k++;
    if (k == s.length()) return s;
    var out = new StringBuilder(s.length());
    for (k = 0; k < s.length(); k++) {
      char c = s.charAt(k);
      out.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
    }
    return out.toString();
  }

  private static int nameIndex(String written, List<String> names, String name, String what) {
    for (int k = 0; k < names.size(); k++) if (names.get(k).equalsIgnoreCase(written)) return k;
    throw new EncodeException(name + ": \"" + written + "\" is not " + what + " of " + name + " (" + String.join(", ", names) + ")");
  }

  /** The number four hex digits at from write, or -1. */
  static int hex4(byte[] b, int from, int to) {
    if (from + 4 > to) return -1;
    int n = 0;
    for (int k = from; k < from + 4; k++) {
      byte c = b[k];
      int digit;
      if (c >= '0' && c <= '9') digit = c - '0';
      else if (c >= 'a' && c <= 'f') digit = c - 'a' + 10;
      else if (c >= 'A' && c <= 'F') digit = c - 'A' + 10;
      else return -1;
      n = (n << 4) | digit;
    }
    return n;
  }

  /**
   * The bytes of a string between its quotes, each backslash sequence replaced by what the sequence stands for. at:
   * where the string is, for an error to say.
   */
  private static String unescape(byte[] b, int from, int to, int at) {
    var out = new StringBuilder(to - from);
    int run = from;
    int k = from;
    while (k < to) {
      if (b[k] != '\\') {
        k++;
        continue;
      }
      out.append(new String(b, run, k - run, StandardCharsets.UTF_8));
      k++;
      if (k < to) {
        switch (b[k]) {
          case '"', '\\', '/' -> out.append((char) b[k]);
          case 'n' -> out.append('\n');
          case 'r' -> out.append('\r');
          case 't' -> out.append('\t');
          case 'b' -> out.append('\b');
          case 'f' -> out.append('\f');
          case 'u' -> {
            int unit = hex4(b, k + 1, to);
            if (unit < 0) throw new EncodeException("a \\u that four hex digits do not follow, in the string at byte " + at);
            k += 4;
            char c = (char) unit;
            if (!Character.isSurrogate(c)) out.append(c);
            else {
              // the second half of a pair follows as its own \\u
              int low = k + 2 < to && b[k + 1] == '\\' && b[k + 2] == 'u' ? hex4(b, k + 3, to) : -1;
              if (Character.isHighSurrogate(c) && low >= 0 && Character.isLowSurrogate((char) low)) {
                out.append(c).append((char) low);
                k += 6;
              } else out.append('\ufffd');
            }
          }
          default -> throw new EncodeException("\\" + (char) b[k] + " is not an escape, in the string at byte " + at);
        }
        k++;
      }
      run = k;
    }
    if (run < to) out.append(new String(b, run, to - run, StandardCharsets.UTF_8));
    return out.toString();
  }
}
