// The msgpack form of a value (spec/README.md, section 3):
//
//   Str, Int, Bool   msgpack str, int, bool
//   Bytes            msgpack bin
//   null             msgpack nil
//   a list           msgpack array
//   a record         msgpack array of the record's fields, in the order of the fields' names in lower case
//   a Map            msgpack map
//   an enum's case   the case's index, the cases in the order of their names in lower case; a case with fields
//                    is the array [index, the case's fields as a record]
//   a union          the array [index, value], the members in the order of their names in lower case
//
// A field's name is not on the wire: the writer and the reader hold the same schema hash, which says they agree
// on the fields and their order.

import type { DefaultsRoom } from "./schema_limits.js";
import { sharedMaxDepth, tooDeep } from "./depth.js";
import { EncodeError, Json, MAX_DURATION_MILLIS, MAX_SCALE, MAX_TIMESTAMP_MILLIS, MIN_TIMESTAMP_MILLIS, Money, Num, PlainDate, PlainTime, isCurrency, isJson, timestampWritten } from "./prims.js";

const encoder = new TextEncoder();
const decoder = new TextDecoder();

const INT64_MAX = 9223372036854775807n;
const INT64_MIN = -9223372036854775808n;

/** How many bytes open a str of n bytes. */
function strOpening(n: number): number {
  return n < 32 ? 1 : n < 256 ? 2 : n < 65536 ? 3 : 5;
}

/** c in two's complement, the high byte first, in the fewest bytes. */
function twosComplement(c: bigint): Uint8Array {
  const magnitude = c < 0n ? ~c : c;
  const bits = magnitude === 0n ? 0 : magnitude.toString(2).length;
  const size = Math.floor(bits / 8) + 1;
  const hex = BigInt.asUintN(size * 8, c).toString(16).padStart(size * 2, "0");
  const out = new Uint8Array(size);
  for (let i = 0; i < size; i++) out[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  return out;
}

/** Writer writes the values of one message, in the order the message's schema has them. */
export class Writer {
  private a: Uint8Array;
  private view: DataView;
  private n = 0;
  /** @internal What the writer's defaults may still add to the message a Transcoder writes; absent for any other Writer. */
  defaultsRoom: DefaultsRoom | undefined = undefined;

  constructor(initial = 256) {
    this.a = new Uint8Array(Math.max(initial, 16));
    this.view = new DataView(this.a.buffer);
  }

  /** Nothing is written: the Writer is used again for the next message, with the room it has grown to. */
  reset(): void {
    this.n = 0;
  }

  get length(): number {
    return this.n;
  }

  /** The message, as bytes of the caller's own. */
  toBytes(): Uint8Array {
    return this.a.slice(0, this.n);
  }

  private room(more: number): void {
    if (this.a.length - this.n >= more) return;
    const grown = new Uint8Array(Math.max(this.a.length * 2, this.n + more));
    grown.set(this.a.subarray(0, this.n));
    this.a = grown;
    this.view = new DataView(grown.buffer);
  }

  nil(): void {
    this.room(1);
    this.a[this.n++] = 0xc0;
  }

  bool(v: boolean): void {
    this.room(1);
    this.a[this.n++] = v ? 0xc3 : 0xc2;
  }

  /** i in the shortest msgpack integer that holds i. A number that is not a whole number a number holds
   * exactly, and a bigint past 64 bits, are not an Int.
   */
  int(i: number | bigint): void {
    if (typeof i === "bigint") {
      if (i >= -9007199254740991n && i <= 9007199254740991n) return this.int(Number(i));
      if (i > INT64_MAX || i < INT64_MIN) throw new EncodeError(`${i} is past what an Int holds, 64 bits`);
      this.room(9);
      this.a[this.n] = 0xd3;
      this.view.setBigInt64(this.n + 1, i);
      this.n += 9;
      return;
    }
    if (!Number.isSafeInteger(i)) throw new EncodeError(`${i} is not a whole number a number holds exactly: an Int past 2^53 is written from a bigint`);
    this.room(9);
    const a = this.a;
    if (i >= -32 && i < 128) a[this.n++] = i;
    else if (i >= 0 && i < 0x100) {
      a[this.n++] = 0xcc;
      a[this.n++] = i;
    } else if (i >= 0 && i < 0x10000) {
      a[this.n++] = 0xcd;
      a[this.n++] = i >> 8;
      a[this.n++] = i;
    } else if (i >= 0 && i < 0x100000000) {
      a[this.n] = 0xce;
      this.view.setUint32(this.n + 1, i);
      this.n += 5;
    } else if (i < 0 && i >= -0x80) {
      a[this.n++] = 0xd0;
      a[this.n++] = i;
    } else if (i < 0 && i >= -0x8000) {
      a[this.n++] = 0xd1;
      a[this.n++] = i >> 8;
      a[this.n++] = i;
    } else if (i < 0 && i >= -0x80000000) {
      a[this.n] = 0xd2;
      this.view.setInt32(this.n + 1, i);
      this.n += 5;
    } else {
      // The high 32 bits by floor, which for a number below zero are the bits of two's complement.
      const high = Math.floor(i / 0x100000000);
      a[this.n] = 0xd3;
      this.view.setInt32(this.n + 1, high);
      this.view.setUint32(this.n + 5, i - high * 0x100000000);
      this.n += 9;
    }
  }

  str(s: string): void {
    // The opening holds the count of bytes, which is the count of chars unless a char is not ASCII: the opening
    // is given the room the count of chars takes, and the text moves over when the bytes take a longer one.
    const count = s.length;
    this.room(5 + count * 3);
    const a = this.a;
    const at = this.n;
    const gap = strOpening(count);
    let p = at + gap;
    let i = 0;
    for (; i < count; i++) {
      const c = s.charCodeAt(i);
      if (c >= 0x80) break;
      a[p++] = c;
    }
    let n = count;
    if (i < count) {
      // Half of a surrogate pair with no other half is written as U+FFFD.
      n = encoder.encodeInto(s, a.subarray(at + gap)).written;
      const opening = strOpening(n);
      if (opening !== gap) a.copyWithin(at + opening, at + gap, at + gap + n);
      p = at + opening + n;
    }
    const opening = p - at - n;
    if (opening === 1) a[at] = 0xa0 | n;
    else if (opening === 2) {
      a[at] = 0xd9;
      a[at + 1] = n;
    } else if (opening === 3) {
      a[at] = 0xda;
      this.view.setUint16(at + 1, n);
    } else {
      a[at] = 0xdb;
      this.view.setUint32(at + 1, n);
    }
    this.n = p;
  }

  bytes(v: Uint8Array): void {
    const n = v.length;
    this.room(5 + n);
    if (n < 0x100) {
      this.a[this.n++] = 0xc4;
      this.a[this.n++] = n;
    } else if (n < 0x10000) {
      this.a[this.n] = 0xc5;
      this.view.setUint16(this.n + 1, n);
      this.n += 3;
    } else {
      this.a[this.n] = 0xc6;
      this.view.setUint32(this.n + 1, n);
      this.n += 5;
    }
    this.a.set(v, this.n);
    this.n += n;
  }

  private opening(n: number, short: number, wide: number): void {
    this.room(5);
    if (n < 16) this.a[this.n++] = short | n;
    else if (n < 0x10000) {
      this.a[this.n] = wide;
      this.view.setUint16(this.n + 1, n);
      this.n += 3;
    } else {
      this.a[this.n] = wide + 1;
      this.view.setUint32(this.n + 1, n);
      this.n += 5;
    }
  }

  /** @internal Bytes already in the msgpack form, as they are: a transcoder's copy. */
  raw(v: Uint8Array): void {
    this.room(v.length);
    this.a.set(v, this.n);
    this.n += v.length;
  }

  /** Opens an array of n values: a list of n elements, or a record of n fields. */
  arrayLen(n: number): void {
    this.opening(n, 0x90, 0xdc);
  }

  /** Opens a map of n entries: n keys, each followed by its value. */
  mapLen(n: number): void {
    this.opening(n, 0x80, 0xde);
  }

  /** The Num as an array of two: the coefficient and the scale. The coefficient is an int when 64 bits hold the
   * coefficient, else a bin: the coefficient in two's complement, the high byte first, in the fewest bytes.
   */
  num(n: Num): void {
    this.arrayLen(2);
    this.coefficientScale(n);
  }

  /** A Num's coefficient and scale, the two values of a Num's array. */
  private coefficientScale(n: Num): void {
    if (n.coefficient <= INT64_MAX && n.coefficient >= INT64_MIN) this.int(n.coefficient);
    else this.bytes(twosComplement(n.coefficient));
    this.int(n.scale);
  }

  /** A Timestamp: one outside the years 0000 to 9999 is refused. */
  timestamp(t: Date): void {
    this.int(timestampWritten(t));
  }

  /** A Duration, in milliseconds: a part of a millisecond is dropped. */
  duration(millis: number): void {
    this.int(Math.trunc(millis));
  }

  /** The Date as an int: days since 1970-01-01. */
  date(d: PlainDate): void {
    this.int(d.days);
  }

  /** The Time as an int: milliseconds since midnight. */
  time(t: PlainTime): void {
    this.int(t.millis);
  }

  /** The Money as an array of three: the amount's coefficient and scale, as a Num writes them, then the currency,
   * a str.
   */
  money(m: Money): void {
    this.arrayLen(3);
    this.coefficientScale(m.amount);
    this.str(m.currency);
  }

  /** The JSON text. */
  json(j: Json | null): void {
    this.str(j === null || j.text === "" ? "null" : j.text);
  }
}

/** Reader reads the values of one message in the order the message's schema has them.
 *
 * The reader counts the arrays and maps that are open, by the values each has left, and refuses one that opens past the
 * limit (MarshalConfig.maxDepth): the code that calls a Reader calls itself for each level of a type that holds itself.
 */
export class Reader {
  private readonly view: DataView;
  /** @internal Where the next value starts: a transcoder reads and copies by position (transcode.ts). */
  i = 0;
  // The values not read yet of the innermost container. A value read takes one from left and does nothing else, so left
  // goes below zero when the container has ended and values after it have been read: each of those is the container's
  // around it, and open puts that right before the next container opens.
  private left = 0;
  // left of each container around the innermost, the outermost first
  private readonly outer: number[] = [];
  // the sum of outer: with left, every value the message still owes
  private held = 0;
  // how many containers are open around the reader, which it does not close (inner)
  private around = 0;
  private limit = sharedMaxDepth();

  /** A reader held to the shared context's maxDepth. */
  /** @internal b: the message. */
  constructor(readonly b: Uint8Array) {
    this.view = new DataView(b.buffer, b.byteOffset, b.byteLength);
  }

  /** @internal A reader held to a context's maxDepth. */
  static within(b: Uint8Array, limit: number): Reader {
    const r = new Reader(b);
    r.limit = limit;
    return r;
  }

  /** @internal How many containers are open: right when one has just opened, and until a value is read. */
  depth(): number {
    return this.around + this.outer.length;
  }

  /** @internal A reader of b from i on, of a value that has `depth` containers open around it: they count toward the
   * limit, and the reader does not close them.
   */
  inner(b: Uint8Array, i: number, depth: number): Reader {
    const r = Reader.within(b, this.limit);
    r.i = i;
    r.around = depth;
    return r;
  }

  /** Closes each container that has ended, and counts one of n values whose opening, at byte at, has been read. One past
   * the limit is refused, and the reader is left at its opening. One is refused too when its values, with those every
   * container around it still has to come, are more than the bytes left: a value is a byte at the least. Each count
   * alone is held to the bytes left before open, and would let lists inside lists each claim the same bytes.
   */
  private open(n: number, at: number): void {
    const outer = this.outer;
    while (this.left <= 0 && outer.length > 0) {
      const around = outer.pop()!;
      this.left += around;
      this.held -= around;
    }
    if (this.around + outer.length >= this.limit) {
      this.i = at;
      throw tooDeep(this.limit, at);
    }
    this.left--; // the container is a value of the one around it, which stays open however few that one has left
    if (n === 0) return;
    if (outer.length === 0) this.left = 0; // no container is open, and the values read before this one are owed to none
    this.held += this.left;
    const bytes = this.b.length - this.i;
    if (this.held + n > bytes) throw new EncodeError(`${this.held + n} values are still to come at byte ${this.i}, and the message has ${bytes} bytes left`);
    outer.push(this.left);
    this.left = n;
  }

  /** What the next value on the wire is, for an error to say. */
  private kindName(): string {
    if (this.i >= this.b.length) return "the end of the message";
    const c = this.b[this.i]!;
    if (c < 0x80 || c >= 0xe0 || (c >= 0xcc && c <= 0xd3)) return "an integer";
    if ((c & 0xf0) === 0x90 || c === 0xdc || c === 0xdd) return "an array";
    if ((c & 0xe0) === 0xa0 || (c >= 0xd9 && c <= 0xdb)) return "a string";
    if (c === 0xc0) return "nil";
    if (c === 0xc2 || c === 0xc3) return "a boolean";
    if (c >= 0xc4 && c <= 0xc6) return "bytes";
    if ((c & 0xf0) === 0x80 || c === 0xde || c === 0xdf) return "a map";
    if (c === 0xca || c === 0xcb) return "a float";
    return `the msgpack byte 0x${c.toString(16).padStart(2, "0")}`;
  }

  private not(wanted: string): EncodeError {
    return new EncodeError(`expected ${wanted} and found ${this.kindName()} at byte ${this.i}`);
  }

  /** A big-endian length of `size` bytes that follows the byte at i. */
  private lengthOf(size: number, wanted: string): number {
    if (this.b.length - this.i < 1 + size) throw new EncodeError(`the message ends inside ${wanted} at byte ${this.i}`);
    const at = this.i + 1;
    this.i += 1 + size;
    return size === 1 ? this.b[at]! : size === 2 ? this.view.getUint16(at) : this.view.getUint32(at);
  }

  /** Reads a nil when a nil is next, and says whether one was. */
  nil(): boolean {
    if (this.b[this.i] !== 0xc0) return false;
    this.i++;
    this.left--;
    return true;
  }

  bool(): boolean {
    const c = this.b[this.i];
    if (c !== 0xc2 && c !== 0xc3) throw this.not("a boolean");
    this.i++;
    this.left--;
    return c === 0xc3;
  }

  /** An integer written in any msgpack integer form, where a number holds the integer exactly: one past 2^53 is
   * refused here and read by bigInt.
   */
  int(): number {
    const b = this.b;
    const c = b[this.i];
    if (c === undefined) throw this.not("an integer");
    if (c < 0x80) {
      this.i++;
      this.left--;
      return c;
    }
    if (c >= 0xe0) {
      this.i++;
      this.left--;
      return c - 0x100;
    }
    if (c < 0xcc || c > 0xd3) throw this.not("an integer");
    const size = 1 << ((c - 0xcc) & 3);
    const at = this.i + 1;
    if (b.length - this.i < 1 + size) throw new EncodeError(`the message ends inside an integer at byte ${this.i}`);
    let v: number;
    if (size === 8) {
      const high = c === 0xcf ? this.view.getUint32(at) : this.view.getInt32(at);
      v = high * 0x100000000 + this.view.getUint32(at + 4);
      // 2^21 high bits and more are past what a number holds exactly, whatever the low bits are.
      if (high > 0x1fffff || high < -0x200000 || !Number.isSafeInteger(v)) {
        const exact = c === 0xcf ? this.view.getBigUint64(at) : this.view.getBigInt64(at);
        if (exact > INT64_MAX) throw new EncodeError(`the integer ${exact} at byte ${this.i} is past the largest Int`);
        throw new EncodeError(`the integer ${exact} at byte ${this.i} is past what a number holds exactly, 2^53: the Int is read as a bigint`);
      }
    } else if (c <= 0xcf) v = size === 1 ? b[at]! : size === 2 ? this.view.getUint16(at) : this.view.getUint32(at);
    else v = size === 1 ? this.view.getInt8(at) : size === 2 ? this.view.getInt16(at) : this.view.getInt32(at);
    this.i += 1 + size;
    this.left--;
    return v;
  }

  /** An integer written in any msgpack integer form. An unsigned value past the largest Int is refused. */
  bigInt(): bigint {
    const c = this.b[this.i];
    if (c !== 0xcf && c !== 0xd3) return BigInt(this.int());
    if (this.b.length - this.i < 9) throw new EncodeError(`the message ends inside an integer at byte ${this.i}`);
    const v = c === 0xcf ? this.view.getBigUint64(this.i + 1) : this.view.getBigInt64(this.i + 1);
    if (v > INT64_MAX) throw new EncodeError(`the integer ${v} at byte ${this.i} is past the largest Int`);
    this.i += 9;
    this.left--;
    return v;
  }

  str(): string {
    const b = this.b;
    const c = b[this.i];
    if (c === undefined) throw this.not("a string");
    let n: number;
    if ((c & 0xe0) === 0xa0) {
      n = c & 0x1f;
      this.i++;
    } else if (c >= 0xd9 && c <= 0xdb) n = this.lengthOf(1 << (c - 0xd9), "a string");
    else throw this.not("a string");
    const from = this.i;
    if (b.length - from < n) throw new EncodeError(`the message ends inside a string of ${n} bytes at byte ${from}`);
    this.i = from + n;
    this.left--;
    // A short string of ASCII is made from its chars in one call, which is several times faster than a
    // decoder's call.
    if (n <= 32) {
      const chars = new Array<number>(n);
      let k = 0;
      for (; k < n; k++) {
        const ch = b[from + k]!;
        if (ch >= 0x80) break;
        chars[k] = ch;
      }
      if (k === n) return String.fromCharCode.apply(null, chars);
    }
    return decoder.decode(b.subarray(from, from + n));
  }

  /** A bin. The answer is a copy: the reader's bytes can be used again. */
  bytes(): Uint8Array {
    const c = this.b[this.i];
    if (c === undefined || c < 0xc4 || c > 0xc6) throw this.not("bytes");
    const n = this.lengthOf(1 << (c - 0xc4), "bytes");
    if (this.b.length - this.i < n) throw new EncodeError(`the message ends inside ${n} bytes at byte ${this.i}`);
    const out = this.b.slice(this.i, this.i + n);
    this.i += n;
    this.left--;
    return out;
  }

  /** The opening of an array: how many values the array holds. A count greater than the bytes left is refused,
   * so a reader never allocates for a count the message cannot back.
   */
  arrayLen(): number {
    const at = this.i;
    const n = this.arrayOpening();
    this.open(n, at);
    return n;
  }

  /** arrayLen, the array not counted: open is next. */
  private arrayOpening(): number {
    const c = this.b[this.i];
    if (c === undefined) throw this.not("an array");
    let n: number;
    if ((c & 0xf0) === 0x90) {
      n = c & 0x0f;
      this.i++;
    } else if (c === 0xdc) n = this.lengthOf(2, "an array");
    else if (c === 0xdd) n = this.lengthOf(4, "an array");
    else throw this.not("an array");
    if (n > this.b.length - this.i) throw new EncodeError(`an array of ${n} values at byte ${this.i}, and the message has ${this.b.length - this.i} bytes left`);
    return n;
  }

  /** Whether an array is next. Nothing is read. */
  isArray(): boolean {
    const c = this.b[this.i];
    return c !== undefined && ((c & 0xf0) === 0x90 || c === 0xdc || c === 0xdd);
  }

  /** The opening of a map: how many entries the map holds. A count the bytes left cannot back (an entry is two
   * bytes at the least) is refused.
   */
  mapLen(): number {
    const c = this.b[this.i];
    if (c === undefined) throw this.not("a map");
    const at = this.i;
    let n: number;
    if ((c & 0xf0) === 0x80) {
      n = c & 0x0f;
      this.i++;
    } else if (c === 0xde) n = this.lengthOf(2, "a map");
    else if (c === 0xdf) n = this.lengthOf(4, "a map");
    else throw this.not("a map");
    if (n > (this.b.length - this.i) / 2) throw new EncodeError(`a map of ${n} entries at byte ${this.i}, and the message has ${this.b.length - this.i} bytes left`);
    this.open(2 * n, at);
    return n;
  }

  /** The opening of an index with a value, [index, value]: a union's member, or an enum's case that has fields.
   * The answer is the index, and the value is next.
   */
  tagged(): number {
    const at = this.i;
    const n = this.arrayLen();
    if (n !== 2) throw new EncodeError(`expected an index and a value and found an array of ${n} values at byte ${at}`);
    return this.int();
  }

  /** tagged, the index as a bigint: for a reader that says what an index past every case is. */
  tagged64(): bigint {
    const at = this.i;
    const n = this.arrayLen();
    if (n !== 2) throw new EncodeError(`expected an index and a value and found an array of ${n} values at byte ${at}`);
    return this.bigInt();
  }

  /** The opening of the record `name`, which has `fields` fields. */
  record(fields: number, name: string): void {
    let n: number;
    try {
      n = this.arrayLen();
    } catch (e) {
      throw e instanceof EncodeError ? e.at(name) : e;
    }
    if (n !== fields) throw new EncodeError(`${name}: the record on the wire has ${n} fields and ${name} has ${fields}`);
  }

  /** Reads past one value of any type the msgpack form has. The values still to be read past are a count and not
   * calls inside calls, so a value nested deep does not use the call stack. One that nests past the limit is refused, as
   * by any read.
   */
  skip(): void {
    for (let unread = 1; unread > 0; unread--) {
      const c = this.b[this.i];
      if (c === undefined) throw this.not("a value");
      if (c < 0x80 || c >= 0xe0 || c === 0xc0 || c === 0xc2 || c === 0xc3) {
        this.i++;
        this.left--;
      } else if (c >= 0xcc && c <= 0xd3) this.bigInt();
      else if ((c & 0xe0) === 0xa0 || (c >= 0xd9 && c <= 0xdb)) this.str();
      else if (c >= 0xc4 && c <= 0xc6) {
        const n = this.lengthOf(1 << (c - 0xc4), "bytes");
        if (this.b.length - this.i < n) throw new EncodeError(`the message ends inside ${n} bytes at byte ${this.i}`);
        this.i += n;
        this.left--;
      } else if ((c & 0xf0) === 0x90 || c === 0xdc || c === 0xdd) unread += this.arrayLen();
      else if ((c & 0xf0) === 0x80 || c === 0xde || c === 0xdf) unread += 2 * this.mapLen();
      else throw this.not("a value");
    }
  }

  /** An error when bytes follow the message. */
  done(): void {
    if (this.i !== this.b.length) throw new EncodeError(`${this.b.length - this.i} bytes follow the end of the message`);
  }

  num(): Num {
    const at = this.i;
    let count: number;
    try {
      count = this.arrayOpening();
    } catch {
      throw this.not("a Num: an array of the coefficient and the scale");
    }
    this.open(count, at);
    if (count !== 2) throw new EncodeError(`the array of ${count} at byte ${at} is not a Num: a Num is the coefficient and the scale`);
    return this.coefficientScale(at, "Num");
  }

  /** A Num's coefficient and scale, the two values of the array that starts at byte at. */
  private coefficientScale(at: number, what: string): Num {
    let coefficient: bigint;
    const c = this.b[this.i];
    if (c !== undefined && c >= 0xc4 && c <= 0xc6) {
      const start = this.i;
      const n = this.lengthOf(1 << (c - 0xc4), "bytes");
      const from = this.i;
      if (this.b.length - from < n) throw new EncodeError(`the message ends inside ${n} bytes at byte ${from}`);
      const b = this.b;
      // Nine bytes or more in the fewest bytes is a coefficient 64 bits do not hold: one number has one form.
      if (n < 9 || (b[from] === 0x00 && b[from + 1]! < 0x80) || (b[from] === 0xff && b[from + 1]! >= 0x80))
        throw new EncodeError(`the ${n} bytes at byte ${start} are not a ${what}'s coefficient: a coefficient an int holds is written as an int, and a longer one in the fewest bytes`);
      let hex = "";
      for (let k = from; k < from + n; k++) hex += b[k]!.toString(16).padStart(2, "0");
      coefficient = BigInt.asIntN(n * 8, BigInt("0x" + hex));
      this.i = from + n;
      this.left--;
    } else coefficient = this.bigInt();
    const scale = this.bigInt();
    if (scale > MAX_SCALE || scale < -MAX_SCALE) throw new EncodeError(`the ${what} at byte ${at}: the scale ${scale} is past the limit of ${MAX_SCALE}`);
    return new Num(coefficient, Number(scale));
  }

  timestamp(): Date {
    const at = this.i;
    const millis = this.bigInt();
    if (millis > BigInt(MAX_TIMESTAMP_MILLIS) || millis < BigInt(MIN_TIMESTAMP_MILLIS)) throw new EncodeError(`the Timestamp of ${millis} ms at byte ${at} is outside the years 0000 to 9999`);
    return new Date(Number(millis));
  }

  /** A Duration, in milliseconds. */
  duration(): number {
    const at = this.i;
    const millis = this.bigInt();
    if (millis > BigInt(MAX_DURATION_MILLIS) || millis < -BigInt(MAX_DURATION_MILLIS)) throw new EncodeError(`the Duration of ${millis} ms at byte ${at} is longer than a Duration holds`);
    return Number(millis);
  }

  /** A count of days since 1970-01-01. A count outside the years 0000 to 9999 is refused. */
  date(): PlainDate {
    const at = this.i;
    const days = this.bigInt();
    if (days < -719528n || days > 2932896n) throw new EncodeError(`the Date of ${days} days at byte ${at} is outside the years 0000 to 9999`);
    return PlainDate.ofDays(Number(days));
  }

  /** A count of milliseconds since midnight. A count that is not 0 to 86399999 is refused. */
  time(): PlainTime {
    const at = this.i;
    const millis = this.bigInt();
    if (millis < 0n || millis >= 86400000n) throw new EncodeError(`the Time of ${millis} ms at byte ${at} is not a time of day: a Time is 0 to 86399999 ms`);
    return PlainTime.ofMillis(Number(millis));
  }

  money(): Money {
    const at = this.i;
    let count: number;
    try {
      count = this.arrayOpening();
    } catch {
      throw this.not("a Money: an array of the coefficient, the scale and the currency");
    }
    this.open(count, at);
    if (count !== 3) throw new EncodeError(`the array of ${count} at byte ${at} is not a Money: a Money is the coefficient, the scale and the currency`);
    const amount = this.coefficientScale(at, "Money");
    const codeAt = this.i;
    const code = this.str();
    if (!isCurrency(code)) throw new EncodeError(`the currency "${code}" at byte ${codeAt} is not three upper-case letters, like USD`);
    return new Money(amount, code);
  }

  json(): Json {
    const at = this.i;
    const text = this.str();
    if (!isJson(text)) throw new EncodeError(`the text at byte ${at} is not JSON`);
    return new Json(text);
  }
}

/** The error of reading an index the enum or union `name` has nothing at. what: "a case", "a case without
 * fields", "a case with fields", "a member".
 */
export function noCase(name: string, index: number | bigint, what: string): EncodeError {
  return new EncodeError(`${name}: the index ${index} is not ${what} of ${name}`);
}
