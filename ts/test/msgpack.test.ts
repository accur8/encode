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
