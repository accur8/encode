// The JSON form of a value (spec/README.md, section 4), which a codec writes and reads beside the msgpack form.
// JSON is the form a person reads and a caller that is not generated from the model writes:
//
//   Str, Int, Bool   a string, a number, true or false
//   Bytes            a string, base64
//   null             null
//   a list           an array
//   a record         an object, a field under the field's name. A reader matches a name without regard to case
//                    and gives a field the object does not have the field's default. A writer writes every
//                    field, one that holds its default and one that is null too.
//   a Map            a list of [key, value] pairs, each key as its own type writes
//   an enum's case   the case's name, or {"case": name, ...the case's fields} for a case with fields
//   a union          {"the member's type": value}

import type { DefaultsRoom } from "./schema_limits.js";
import { sharedMaxDepth, tooDeep } from "./depth.js";
import { EncodeError, Json, MAX_TIMESTAMP_MILLIS, MIN_TIMESTAMP_MILLIS, Money, Num, PlainDate, PlainTime, at, base64, durationOfNumber, durationText, jsonEnd, parseDuration, timestampMillis, timestampText, unbase64 } from "./prims.js";

const INT64_MAX = 9223372036854775807n;
const INT64_MIN = -9223372036854775808n;

/** s as a JSON string. */
export function jsonString(s: string): string {
  // Most strings have no char a JSON string writes with a backslash: a quote, a backslash, a control character.
  let i = 0;
  for (; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c < 0x20 || c === 34 || c === 92) break;
  }
  if (i === s.length) return '"' + s + '"';
  let out = '"';
  let start = 0;
  for (; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c >= 0x20 && c !== 34 && c !== 92) continue;
    out += s.slice(start, i);
    if (c === 34) out += '\\"';
    else if (c === 92) out += "\\\\";
    else if (c === 10) out += "\\n";
    else if (c === 13) out += "\\r";
    else if (c === 9) out += "\\t";
    else out += "\\u00" + c.toString(16).padStart(2, "0");
    start = i + 1;
  }
  return out + s.slice(start) + '"';
}

/** A name as JSON, and the colon: what JsonWriter.field takes. */
export function member(name: string): string {
  return jsonString(name) + ":";
}

/** JsonWriter writes the values of one message as JSON text. */
export class JsonWriter {
  private out = "";

  /** Nothing is written: the JsonWriter is used again for the next message. */
  reset(): void {
    this.out = "";
  }

  /** The message. */
  toString(): string {
    return this.out;
  }

  /** Text of JSON's own: a bracket, a comma. */
  raw(text: string): void {
    this.out += text;
  }

  nul(): void {
    this.out += "null";
  }

  bool(v: boolean): void {
    this.out += v ? "true" : "false";
  }

  /** A number that is not a whole number a number holds exactly, and a bigint past 64 bits, are not an Int. */
  int(i: number | bigint): void {
    if (typeof i === "bigint" ? i > INT64_MAX || i < INT64_MIN : !Number.isSafeInteger(i)) throw new EncodeError(`${i} is not an Int: an Int is a whole number 64 bits hold, and one past 2^53 is written from a bigint`);
    this.out += i;
  }

  str(s: string): void {
    this.out += jsonString(s);
  }

  bytes(v: Uint8Array): void {
    this.out += '"' + base64(v) + '"';
  }

  num(n: Num): void {
    this.out += n.toString();
  }

  timestamp(t: Date): void {
    this.out += '"' + timestampText(t) + '"';
  }

  /** A Duration, in milliseconds. */
  duration(millis: number): void {
    this.out += '"' + durationText(millis) + '"';
  }

  /** The Date as text: "2026-10-26". */
  date(d: PlainDate): void {
    this.out += '"' + d.toString() + '"';
  }

  /** The Time as text: "14:30:00.000". */
  time(t: PlainTime): void {
    this.out += '"' + t.toString() + '"';
  }

  /** The Money as text: the amount as a Num is written, a space, the currency: "12.50 USD". */
  money(m: Money): void {
    this.out += '"' + m.toString() + '"';
  }

  /** The value in place. */
  json(j: Json | null): void {
    this.out += j === null || j.text === "" ? "null" : j.text;
  }

  /** A record's next field: a comma when the field is not the first, then the field's name as JSON and the
   * colon, which `member` holds already written.
   */
  field(first: boolean, member: string): void {
    this.out += first ? member : "," + member;
  }

  /** Opens an enum's case that has fields: {"case":"name" . The case's fields are next, each written by field
   * as a field that is not the first, then raw("}").
   */
  caseOpen(name: string): void {
    this.out += '{"case":' + jsonString(name);
  }

  /** Opens a union's member: {"name": . The value is next, then raw("}"). */
  tag(name: string): void {
    this.out += "{" + jsonString(name) + ":";
  }
}

function hex4(s: string, from: number): number {
  const written = s.slice(from, from + 4);
  return /^[0-9a-fA-F]{4}$/.test(written) ? parseInt(written, 16) : -1;
}

/** The chars of a string between its quotes, each backslash sequence replaced by what the sequence stands for.
 * at: where the string is, for an error to say.
 */
function unescape(s: string, from: number, to: number, at: number): string {
  let out = "";
  let run = from;
  let k = from;
  while (k < to) {
    if (s.charCodeAt(k) !== 92) {
      k++;
      continue;
    }
    out += s.slice(run, k);
    k++;
    if (k < to) {
      const e = s[k]!;
      if (e === '"' || e === "\\" || e === "/") out += e;
      else if (e === "n") out += "\n";
      else if (e === "r") out += "\r";
      else if (e === "t") out += "\t";
      else if (e === "b") out += "\b";
      else if (e === "f") out += "\f";
      else if (e === "u") {
        const unit = k + 5 <= to ? hex4(s, k + 1) : -1;
        if (unit < 0) throw new EncodeError(`a \\u that four hex digits do not follow, in the string at byte ${at}`);
        k += 4;
        if (unit >= 0xd800 && unit <= 0xdfff) {
          // the second half of a pair follows as its own \u
          const low = k + 7 <= to && s[k + 1] === "\\" && s[k + 2] === "u" ? hex4(s, k + 3) : -1;
          if (unit <= 0xdbff && low >= 0xdc00 && low <= 0xdfff) {
            out += String.fromCharCode(unit, low);
            k += 6;
          } else out += "�";
        } else out += String.fromCharCode(unit);
      } else throw new EncodeError(`\\${e} is not an escape, in the string at byte ${at}`);
      k++;
    }
    run = k;
  }
  return run < to ? out + s.slice(run, to) : out;
}

function nameIndex(written: string, names: readonly string[], name: string, what: string): number {
  const lower = written.toLowerCase();
  for (let k = 0; k < names.length; k++) if (names[k]!.toLowerCase() === lower) return k;
  throw new EncodeError(`${name}: "${written}" is not ${what} of ${name} (${names.join(", ")})`);
}

/** JsonReader reads the values of one message from JSON text, in the order the text has them. A reader of a
 * message drives one: the JsonReader knows JSON, the caller knows the message. Where an error says a byte, the
 * place is the count of chars of the text.
 *
 * A name the record does not have is refused, the name and the record's fields in the error, unless
 * passUnknown is set: for a server that takes requests written for a later model than its own.
 */
export class JsonReader {
  private i = 0;
  // the last name nextKey read: the chars between the name's quotes, and whether a backslash is among them
  private keyFrom = 0;
  private keyTo = 0;
  private keyEscaped = false;
  // how many arrays and objects are open, and how many may be (MarshalConfig.maxDepth)
  private depth = 0;
  private limit = sharedMaxDepth();

  /** @internal How many arrays and objects are open. */
  get openContainers(): number {
    return this.depth;
  }

  /** @internal What the defaults of a schema may still come to, while the reader reads one of them (compile); absent for
   * the reader of a message.
   */
  room: DefaultsRoom | undefined = undefined;

  /** A reader held to the shared context's maxDepth. */
  constructor(private readonly s: string, readonly passUnknown = false) {}

  /** @internal A reader held to a limit of its own. */
  static within(s: string, passUnknown: boolean, limit: number): JsonReader {
    const r = new JsonReader(s, passUnknown);
    r.limit = limit;
    return r;
  }

  private space(): void {
    const s = this.s;
    for (;;) {
      const c = s.charCodeAt(this.i);
      if (c !== 32 && c !== 10 && c !== 13 && c !== 9) return;
      this.i++;
    }
  }

  /** What the next value in the text is, for an error to say. */
  private kindName(): string {
    const c = this.s[this.i];
    if (c === undefined) return "the end of the text";
    if (c === '"') return "a string";
    if (c === "-" || (c >= "0" && c <= "9")) return "a number";
    if (c === "{") return "an object";
    if (c === "[") return "an array";
    if (c === "t" || c === "f") return "a boolean";
    if (c === "n") return "null";
    return `'${c}'`;
  }

  private not(wanted: string): EncodeError {
    return new EncodeError(`expected ${wanted} and found ${this.kindName()} at byte ${this.i}`);
  }

  /** Reads the literal w when w is next. */
  private word(w: string): boolean {
    if (!this.s.startsWith(w, this.i)) return false;
    this.i += w.length;
    return true;
  }

  /** Reads the one character c, after any space. */
  private punct(c: number, wanted: string): void {
    this.space();
    if (this.s.charCodeAt(this.i) !== c) throw this.not(wanted);
    this.i++;
  }

  /** Reads the opening of an array or an object, after any space. One past the limit is refused and not read. */
  private open(c: number, wanted: string): void {
    this.space();
    if (this.s.charCodeAt(this.i) !== c) throw this.not(wanted);
    if (this.depth >= this.limit) throw tooDeep(this.limit, this.i);
    this.i++;
    this.depth++;
  }

  /** Reads the close of an array or an object, after any space. */
  private close(c: number, wanted: string): void {
    this.punct(c, wanted);
    this.depth--;
  }

  /** Reads a null when a null is next, and says whether one was. */
  nul(): boolean {
    this.space();
    return this.word("null");
  }

  bool(): boolean {
    this.space();
    if (this.word("true")) return true;
    if (this.word("false")) return false;
    throw this.not("a boolean");
  }

  /** The text of the number that is next. */
  private number(): string {
    this.space();
    const s = this.s;
    const start = this.i;
    for (;;) {
      const c = s.charCodeAt(this.i);
      if (!((c >= 48 && c <= 57) || c === 45 || c === 43 || c === 46 || c === 101 || c === 69)) break;
      this.i++;
    }
    if (this.i === start) throw this.not("a number");
    return s.slice(start, this.i);
  }

  /** An Int, where a number holds the Int exactly: one past 2^53 is refused here and read by bigInt. */
  int(): number {
    this.space();
    // Up to fifteen digits, which a number holds exactly whatever the digits are, are read in place.
    const s = this.s;
    const at = this.i;
    let k = at;
    const negative = s.charCodeAt(k) === 45;
    if (negative) k++;
    const first = k;
    let v = 0;
    for (; k - first < 16; k++) {
      const d = s.charCodeAt(k) - 48;
      if (!(d >= 0 && d <= 9)) break;
      v = v * 10 + d;
    }
    const digits = k - first;
    const next = s.charCodeAt(k);
    if (digits >= 1 && digits <= 15 && !(digits > 1 && s.charCodeAt(first) === 48) && !(next === 46 || next === 101 || next === 69 || next === 43 || next === 45)) {
      this.i = k;
      // -0 is the Int 0: a number has a zero below zero, and an Int has one zero.
      return negative && v !== 0 ? -v : v;
    }
    const exact = this.bigInt();
    if (exact > 9007199254740991n || exact < -9007199254740991n) throw new EncodeError(`the number ${exact} at byte ${at} is past what a number holds exactly, 2^53: the Int is read as a bigint`);
    return Number(exact);
  }

  /** An Int: a number with no fraction that 64 bits hold, from the number's digits. */
  bigInt(): bigint {
    const text = this.number();
    if (/^-?(0|[1-9][0-9]*)$/.test(text)) {
      const v = BigInt(text);
      if (v <= INT64_MAX && v >= INT64_MIN) return v;
    }
    throw new EncodeError(`the number ${text} at byte ${this.i - text.length} is not an Int`);
  }

  /** Reads a string and answers what the string holds. */
  private text(wanted: string): string {
    this.space();
    const s = this.s;
    if (s.charCodeAt(this.i) !== 34) throw this.not(wanted);
    const at = this.i;
    const start = at + 1;
    let escaped = false;
    for (let k = start; k < s.length; k++) {
      const c = s.charCodeAt(k);
      if (c === 34) {
        this.i = k + 1;
        return escaped ? unescape(s, start, k, at) : s.slice(start, k);
      }
      if (c === 92) {
        escaped = true;
        k++;
      } else if (c < 0x20) throw new EncodeError(`a control character inside the string at byte ${at}`);
    }
    throw new EncodeError(`the text ends inside the string at byte ${at}`);
  }

  str(): string {
    return this.text("a string");
  }

  /** A string of base64. */
  bytes(): Uint8Array {
    this.space();
    const at = this.i;
    const out = unbase64(this.text("a string of base64"));
    if (out === undefined) throw new EncodeError(`the string at byte ${at} is not base64`);
    return out;
  }

  num(): Num {
    const text = this.number();
    try {
      return Num.parse(text);
    } catch (e) {
      throw e instanceof EncodeError ? new EncodeError(`${e.message}, at byte ${this.i - text.length}`) : e;
    }
  }

  timestamp(): Date {
    this.space();
    const s = this.s;
    const at = this.i;
    // Text with no backslash is read in place.
    if (s.charCodeAt(at) === 34) {
      const close = s.indexOf('"', at + 1);
      if (close > 0) {
        const millis = timestampMillis(s, at + 1, close);
        if (!Number.isNaN(millis)) {
          this.i = close + 1;
          return timestampInRange(millis, s.slice(at + 1, close), at);
        }
      }
    }
    const written = this.text("a Timestamp, as text");
    const trimmed = written.trim();
    const millis = timestampMillis(trimmed, 0, trimmed.length);
    if (Number.isNaN(millis)) throw new EncodeError(`a Timestamp is written 2026-10-26T14:30:00Z, not "${written}" at byte ${at}`);
    return timestampInRange(millis, written, at);
  }

  /** A Duration, in milliseconds. */
  duration(): number {
    this.space();
    const at = this.i;
    if (this.s.charCodeAt(at) === 34) {
      const written = this.text("a Duration");
      try {
        return parseDuration(written);
      } catch (e) {
        throw e instanceof EncodeError ? new EncodeError(`${e.message} at byte ${at}`) : e;
      }
    }
    let written: string;
    try {
      written = this.number();
    } catch {
      throw this.not('a Duration: text like "165.1 s", or a number of milliseconds');
    }
    const millis = durationOfNumber(written);
    if (millis === undefined) throw new EncodeError(`the number ${written} at byte ${at} is not a number of milliseconds a Duration holds`);
    return millis;
  }

  date(): PlainDate {
    return this.parsed("a Date, as text", PlainDate.parse);
  }

  time(): PlainTime {
    return this.parsed("a Time, as text", PlainTime.parse);
  }

  money(): Money {
    return this.parsed("a Money, as text", Money.parse);
  }

  /** A string read by parse, an error of parse's given the place. */
  private parsed<T>(wanted: string, parse: (text: string) => T): T {
    this.space();
    const at = this.i;
    const written = this.text(wanted);
    try {
      return parse(written);
    } catch (e) {
      throw e instanceof EncodeError ? new EncodeError(`${e.message} at byte ${at}`) : e;
    }
  }

  /** One value of any kind: the value's text, as the text has the value. */
  json(): Json {
    this.space();
    const start = this.i;
    this.skipWithin(Infinity); // the inside of a Json is not the message's nesting
    return new Json(this.s.slice(start, this.i));
  }

  /** Reads past one value of any kind: the value of a field the record does not have. The value is held to
   * JSON's grammar, so text that is not JSON is refused wherever in a message the text is, and to the limit on how deep
   * the message nests.
   */
  skip(): void {
    this.skipWithin(this.limit);
  }

  private skipWithin(limit: number): void {
    this.space();
    if (this.i >= this.s.length) throw this.not("a value");
    const start = this.i;
    const end = jsonEnd(this.s, this.i, limit - this.depth);
    if (end < 0) {
      this.span(limit);
      throw new EncodeError(`the value at byte ${start} is not JSON`);
    }
    this.i = end;
  }

  /** Reads to the end of one value by its brackets and quotes alone: where text that is not JSON goes wrong, or
   * nests past the limit, for skip's error to say, as the Go library's reader says.
   */
  private span(limit: number): void {
    let inside = 0;
    for (;;) {
      this.space();
      const c = this.s[this.i];
      if (c === undefined) throw this.not("a value");
      if (c === "{" || c === "[") {
        if (this.depth + inside >= limit) throw tooDeep(limit, this.i);
        inside++;
        this.i++;
      } else if (c === "}" || c === "]") {
        if (inside === 0) throw this.not("a value");
        inside--;
        this.i++;
      } else if (c === "," || c === ":") {
        if (inside === 0) throw this.not("a value");
        this.i++;
      } else if (c === '"') this.text("a string");
      else if (c === "-" || (c >= "0" && c <= "9")) this.number();
      else if (!this.word("true") && !this.word("false") && !this.word("null")) throw this.not("a value");
      if (inside === 0) return;
    }
  }

  /** The opening of an array. arrayMore is next, before each value. */
  arrayOpen(): void {
    this.open(91, "an array");
  }

  /** Whether the array has another value, reading up to that value: the comma before it, or the array's close
   * when there is none. first: whether the value would be the array's first.
   */
  arrayMore(first: boolean): boolean {
    return this.more(first, 93, "a value or the end of the array");
  }

  private more(first: boolean, closing: number, wanted: string): boolean {
    this.space();
    const c = this.s.charCodeAt(this.i);
    if (c === closing) {
      this.i++;
      this.depth--;
      return false;
    }
    if (!first) {
      if (c !== 44) throw this.not("a comma or " + String.fromCharCode(closing));
      this.i++;
    }
    if (this.i >= this.s.length) throw this.not(wanted);
    return true;
  }

  /** The opening of a Map: a list of [key, value] pairs. mapMore is next. */
  mapOpen(): void {
    this.open(91, "a Map, which is a list of [key, value] pairs");
  }

  /** Whether the Map has another pair, reading up to that pair's key. The key is next, then pairValue, the value
   * and pairEnd.
   */
  mapMore(first: boolean): boolean {
    if (!this.more(first, 93, "a [key, value] pair or the end of the Map")) return false;
    this.open(91, "a [key, value] pair");
    return true;
  }

  /** Reads from a pair's key up to the pair's value. */
  pairValue(): void {
    this.punct(44, "a comma and the pair's value");
  }

  /** The close of a pair. */
  pairEnd(): void {
    this.close(93, "the end of the pair: a key and a value");
  }

  /** The opening of an object. nextKey is next, before each value. */
  objectOpen(): void {
    this.open(123, "an object");
  }

  /** The next member's name and the colon; undefined at the object's close. */
  private name(first: boolean): string | undefined {
    if (!this.more(first, 125, "a name or the end of the object")) return undefined;
    const out = this.text("a name");
    this.punct(58, "a colon");
    return out;
  }

  /** Reads the name of a record's next field, and says whether there is one: false at the object's close. keyIs
   * says which field the name is. first: as arrayMore's.
   */
  nextKey(first: boolean): boolean {
    if (!this.more(first, 125, "a name or the end of the object")) return false;
    this.space();
    const s = this.s;
    const at = this.i;
    if (s.charCodeAt(at) !== 34) throw this.not("a name");
    let escaped = false;
    let k = at + 1;
    for (; k < s.length; k++) {
      const c = s.charCodeAt(k);
      if (c === 34) break;
      if (c === 92) {
        escaped = true;
        k++;
      } else if (c < 0x20) throw new EncodeError(`a control character inside the string at byte ${at}`);
    }
    if (k >= s.length) throw new EncodeError(`the text ends inside the string at byte ${at}`);
    this.keyFrom = at + 1;
    this.keyTo = k;
    this.keyEscaped = escaped;
    this.i = k + 1;
    this.punct(58, "a colon");
    return true;
  }

  /** Whether the name nextKey read is the field `name`, without regard to case. name: the field's name in lower
   * case.
   */
  keyIs(name: string): boolean {
    if (this.keyEscaped) return this.keyText().toLowerCase() === name;
    const from = this.keyFrom;
    const n = name.length;
    if (this.keyTo - from !== n) return false;
    const s = this.s;
    for (let k = 0; k < n; k++) {
      let c = s.charCodeAt(from + k);
      if (c >= 65 && c <= 90) c += 32;
      if (c !== name.charCodeAt(k)) return false;
    }
    return true;
  }

  /** The name nextKey read, as the text has the name. */
  keyText(): string {
    return this.keyEscaped ? unescape(this.s, this.keyFrom, this.keyTo, this.keyFrom - 1) : this.s.slice(this.keyFrom, this.keyTo);
  }

  /** The name of a record's next field, in lower case: a field's name is matched without regard to case. The
   * answer is undefined at the object's close. first: as arrayMore's.
   */
  key(first: boolean): string | undefined {
    return this.nextKey(first) ? this.keyText().toLowerCase() : undefined;
  }

  /** An error when anything but space follows the message. */
  done(): void {
    this.space();
    if (this.i !== this.s.length) throw new EncodeError(`${this.s.length - this.i} bytes follow the end of the message, from byte ${this.i}`);
  }

  /** The place in names of the name that is next. what: "a case" or "a member". */
  private index(names: readonly string[], name: string, what: string): number {
    this.space();
    if (this.s.charCodeAt(this.i) !== 34) throw this.not(what + " by name").at(name);
    let written: string;
    try {
      written = this.text("a name");
    } catch (e) {
      throw e instanceof EncodeError ? e.at(name) : e;
    }
    return nameIndex(written, names, name, what);
  }

  /** What a reader of a record does with the name nextKey last read when the record has no field of that name:
   * the name and its value are read past when the reader passes unknown names over, and refused otherwise.
   * fields: the record's fields, for the error to list.
   */
  unknown(record: string, fields: string): void {
    if (!this.passUnknown) throw new EncodeError(`${record}: the text has the member "${this.keyText()}", and ${record} has no field of that name: the fields of ${record} are ${fields}`);
    try {
      this.skip();
    } catch (e) {
      throw e instanceof EncodeError ? e.at(record) : e;
    }
  }

  /** The case of the enum `name`, whose cases have no fields: the case's name without regard to case. names: the
   * cases in the order of their indexes.
   */
  caseOf(names: readonly string[], name: string): number {
    return this.index(names, name, "a case");
  }

  /** Which member of the union `name` is next, up to the value: {"name": . The value is next, and tagEnd after
   * the value. names: the members in the order of their indexes.
   */
  tag(names: readonly string[], name: string): number {
    let member: string | undefined;
    try {
      this.open(123, "an object with one name, a member of " + name);
      member = this.name(true);
    } catch (e) {
      throw e instanceof EncodeError ? e.at(name) : e;
    }
    if (member === undefined) throw new EncodeError(`${name}: expected an object with one name, a member of ${name}, and found an empty object`);
    return nameIndex(member, names, name, "a member");
  }

  /** The close of what tag opened. */
  tagEnd(): void {
    this.close(125, "the end of the object: one name and its value");
  }

  /** Which case of the enum `name`, an enum with a case that has fields, is next:
   *
   *   the name alone              the answer is the case's index, and the case is read.
   *   {"case": name, ...fields}   the member "case" is found wherever the object has it, and the reader is left
   *                               at the object's opening: the answer is -1 - the index. The case's fields are
   *                               read from there as a record, which passes over "case"; skip reads past a case
   *                               with none.
   *
   * names: the cases in the order of their indexes.
   */
  caseTag(names: readonly string[], name: string): number {
    this.space();
    if (this.s.charCodeAt(this.i) !== 123) return this.index(names, name, "a case");
    if (this.depth >= this.limit) throw tooDeep(this.limit, this.i).at(name);
    const open = this.i;
    this.i++;
    this.depth++;
    for (let first = true; ; first = false) {
      const member = at(name, () => this.name(first));
      if (member === undefined) throw new EncodeError(`${name}: the object at byte ${open} has no member "case", which names a case of ${name} (${names.join(", ")})`);
      if (member.toLowerCase() === "case") {
        const found = this.index(names, name, "a case");
        this.i = open;
        this.depth--;
        return -1 - found;
      }
      // With no limit: what is passed over is read again as what it is, and may be a Json, whose inside has none.
      at(name, () => this.skipWithin(Infinity));
    }
  }
}

/** The Timestamp of millis, read from the text written at byte at: one outside the years 0000 to 9999 is refused. */
function timestampInRange(millis: number, written: string, at: number): Date {
  if (millis < MIN_TIMESTAMP_MILLIS || millis > MAX_TIMESTAMP_MILLIS) throw new EncodeError(`the Timestamp "${written}" at byte ${at} is outside the years 0000 to 9999`);
  return new Date(millis);
}
