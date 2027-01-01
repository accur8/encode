// The msgpack writer and reader at the level a codec drives them: the cases of the Go library's msgpack_test.go
// and of the Scala library's MsgpackTest, held here to the same bytes and errors.

import assert from "node:assert/strict";
import { test } from "node:test";
import { EncodeError, Reader, Writer } from "../src/index.js";

function written(write: (w: Writer) => void): Uint8Array {
  const w = new Writer();
  write(w);
  return w.toBytes();
}

function refused(what: string, want: string, read: () => unknown): void {
  assert.throws(read, (e: unknown) => {
    assert.ok(e instanceof EncodeError, `${what}: ${String(e)}`);
    assert.equal(e.message, want, what);
    return true;
  }, `${what} was read; want the error "${want}"`);
}

function padded(b: Uint8Array, n: number): Uint8Array {
  const out = new Uint8Array(b.length + n);
  out.set(b);
  return out;
}

test("every Int reads back as written, at each edge between two msgpack integer forms", () => {
  for (const i of [0n, 1n, 127n, 128n, 255n, 256n, 65535n, 65536n, (1n << 32n) - 1n, 1n << 32n, 9223372036854775807n,
    -1n, -32n, -33n, -128n, -129n, -32768n, -32769n, -2147483648n, -2147483649n, -9223372036854775808n]) {
    const r = new Reader(written((w) => w.int(i)));
    assert.equal(r.bigInt(), i);
    r.done();
  }
});

test("an Int written in a longer form than needed is read; an unsigned value past the largest Int is refused", () => {
  const cases: [number[], number][] = [
    [[0xcf, 0, 0, 0, 0, 0, 0, 0, 5], 5],
    [[0xd3, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xfb], -5],
    [[0xd0, 0xfb], -5],
    [[0xd1, 0xff, 0xfb], -5],
    [[0xd2, 0xff, 0xff, 0xff, 0xfb], -5],
  ];
  for (const [b, want] of cases) {
    assert.equal(new Reader(Uint8Array.from(b)).int(), want);
    assert.equal(new Reader(Uint8Array.from(b)).bigInt(), BigInt(want));
  }
  const past = Uint8Array.of(0xcf, 0x80, 0, 0, 0, 0, 0, 0, 0);
  refused("0x8000000000000000", "the integer 9223372036854775808 at byte 0 is past the largest Int", () => new Reader(past).int());
  refused("0x8000000000000000", "the integer 9223372036854775808 at byte 0 is past the largest Int", () => new Reader(past).bigInt());
});

test("a Str and Bytes read back at each length where the msgpack form changes", () => {
  for (const n of [0, 1, 31, 32, 255, 256, 65535, 65536]) {
    const s = "x".repeat(n);
    const raw = new TextEncoder().encode(s);
    const r = new Reader(written((w) => {
      w.str(s);
      w.bytes(raw);
    }));
    assert.equal(r.str(), s);
    assert.deepEqual(r.bytes(), raw);
    r.done();
  }
});

test("an array's count reads back, and a count the message cannot back is refused", () => {
  for (const n of [0, 15, 16, 65535, 65536]) assert.equal(new Reader(padded(written((w) => w.arrayLen(n)), n)).arrayLen(), n);
  refused("an array of 2^31 - 1", "an array of 2147483647 values at byte 5, and the message has 0 bytes left", () => new Reader(Uint8Array.of(0xdd, 0x7f, 0xff, 0xff, 0xff)).arrayLen());
});

test("a map's count reads back, and a count the message cannot back is refused: an entry is two bytes at the least", () => {
  for (const n of [0, 15, 16, 65535, 65536]) assert.equal(new Reader(padded(written((w) => w.mapLen(n)), 2 * n)).mapLen(), n);
  refused("a map of 2", "a map of 2 entries at byte 1, and the message has 3 bytes left", () => new Reader(Uint8Array.of(0x82, 0, 0, 0)).mapLen());
  refused("an array", "expected a map and found an array at byte 0", () => new Reader(Uint8Array.of(0x90)).mapLen());
});

test("[index, value] answers the index and leaves the value next", () => {
  const r = new Reader(Uint8Array.of(0x92, 0x03, 0xc3));
  assert.ok(r.isArray(), "an array is next");
  assert.equal(r.tagged(), 3);
  assert.equal(r.bool(), true);
  r.done();
  assert.ok(!new Reader(Uint8Array.of(0x03)).isArray() && !new Reader(new Uint8Array(0)).isArray(), "an integer and the end of the message are not arrays");
  refused("[3]", "expected an index and a value and found an array of 1 values at byte 0", () => new Reader(Uint8Array.of(0x91, 0x03)).tagged());
  refused('["x", true]', "expected an integer and found a string at byte 1", () => new Reader(Uint8Array.of(0x92, 0xa1, 0x78, 0xc3)).tagged());
});

test("the error names what the schema has, what the wire has, and where", () => {
  const r = new Reader(written((w) => {
    w.bool(true);
    w.str("x");
  }));
  refused("a boolean", "expected an integer and found a boolean at byte 0", () => r.int());
  assert.equal(r.bool(), true);
  refused("a string", "expected bytes and found a string at byte 1", () => r.bytes());
  assert.ok(!r.nil(), "a string is not nil");
  refused("nothing", "expected a string and found the end of the message at byte 0", () => new Reader(new Uint8Array(0)).str());
});

test("a value is read past without the call stack, no deeper than the limit", () => {
  const deep = (levels: number, end: number, ...opening: number[]): Uint8Array => {
    const message = new Uint8Array(levels * opening.length + end + 1);
    for (let k = 0; k < levels * opening.length; k++) message[k] = opening[k % opening.length]!;
    message[message.length - 1] = 7;
    return message;
  };
  for (const [name, opening, end] of [
    ["arrays", [0x91], () => 1],
    ["maps, each the value of one", [0x81, 0x01], () => 1],
    ["maps, each the key of one", [0x81], (levels: number) => levels + 1],
  ] as const) {
    const r = new Reader(deep(256, end(256), ...opening));
    r.skip();
    assert.equal(r.int(), 7, name);
    r.done();
    for (const levels of [257, 1_000_000])
      refused(name, `the message nests deeper than the limit of 256 levels at byte ${256 * opening.length}`, () => new Reader(deep(levels, end(levels), ...opening)).skip());
  }
  refused("arrays cut short", "an array of 1 values at byte 200, and the message has 0 bytes left", () => new Reader(deep(200, 0, 0x91).subarray(0, 200)).skip());
});

test("each value is read past to its end, and a value cut short or of no type is refused where it is", () => {
  const unhex = (s: string): Uint8Array => Uint8Array.from(s.match(/../g) ?? [], (x) => parseInt(x, 16));
  for (const text of ["07", "ff", "c0", "c2", "c3", "cd0102", "a178", "d90178", "c40109", "90", "80", "dc0000", "de0000",
    "93019202c003", "82a161930102c3a16281a16301", "929182010203049105"]) {
    const r = new Reader(unhex(text + "07"));
    r.skip();
    assert.equal(r.int(), 7, text);
    r.done();
  }
  for (const [text, want] of [
    ["", "expected a value and found the end of the message at byte 0"],
    ["ca00000000", "expected a value and found a float at byte 0"],
    ["c1", "expected a value and found the msgpack byte 0xc1 at byte 0"],
    ["cd01", "the message ends inside an integer at byte 0"],
    ["c403aa", "the message ends inside 3 bytes at byte 2"],
    ["92a178", "expected a value and found the end of the message at byte 3"],
    ["9201a378", "the message ends inside a string of 3 bytes at byte 3"],
    ["929101c1", "expected a value and found the msgpack byte 0xc1 at byte 3"],
    ["919301", "an array of 3 values at byte 2, and the message has 1 bytes left"],
    ["918201", "a map of 2 entries at byte 2, and the message has 1 bytes left"],
    ["8191c0", "2 values are still to come at byte 2, and the message has 1 bytes left"],
  ] as const) refused(text, want, () => new Reader(unhex(text)).skip());
});
