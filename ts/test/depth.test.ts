// How deep a message may nest (../spec/README.md, sections 3, 4 and 11): what a reader counts, and the setting.

import assert from "node:assert/strict";
import { test } from "node:test";
import { Codec, DEFAULT_MAX_DEPTH, EncodeError, JsonReader, MAX_DEPTH_LIMIT, MarshalContext, Reader, compile, readDescriptorJson } from "../src/index.js";
import { read, write } from "../src/values.js";

const names = ["Ok", "Held"];
const tooDeep = (limit: number, at: number): string => `the message nests deeper than the limit of ${limit} levels at byte ${at}`;
const unhex = (s: string): Uint8Array => Uint8Array.from(s.match(/../g) ?? [], (x) => parseInt(x, 16));
const json = (text: string, limit: number, passUnknown = false): JsonReader => JsonReader.within(text, passUnknown, limit);

/** read is refused with an error that ends with want, and is want whole unless `ending`. */
function refused(what: string, want: string, read: () => unknown, ending = false): void {
  assert.throws(read, (e: unknown) => {
    assert.ok(e instanceof EncodeError && (ending ? e.message.endsWith(want) : e.message === want), `${what}: ...${String(e).slice(-200)}; want "${want}"`);
    return true;
  }, `${what}: read; want "${want}"`);
}

test("after each kind of value the count of what is open is what the wire says", () => {
  const reads: [string, (r: Reader) => unknown][] = [
    ["c0", (r) => r.nil()], ["c3", (r) => r.bool()], ["05", (r) => r.int()], ["ff", (r) => r.int()], ["cd0102", (r) => r.int()],
    ["d3ffffffffffffff00", (r) => r.int()], ["05", (r) => r.bigInt()], ["d3ffffffffffffff00", (r) => r.bigInt()], ["a178", (r) => r.str()],
    ["d90178", (r) => r.str()], ["d921" + "78".repeat(33), (r) => r.str()], ["c40109", (r) => r.bytes()], ["06", (r) => r.timestamp()], ["07", (r) => r.duration()],
    ["08", (r) => r.date()], ["09", (r) => r.time()], ["a25b5d", (r) => r.json()], ["920502", (r) => r.num()],
    ["92c40900ffffffffffffffff02", (r) => r.num()], ["930502a3555344", (r) => r.money()], ["90", (r) => r.arrayLen()], ["80", (r) => r.mapLen()],
    ["dc0000", (r) => r.record(0, "R")], ["9203c0", (r) => { r.tagged(); r.nil(); }], ["9203c0", (r) => { r.tagged64(); r.nil(); }],
    ["81a161930102c3", (r) => { r.mapLen(); r.str(); r.skip(); }], ["c4020909", (r) => r.skip()], ["82a161930102c3a16281a16301", (r) => r.skip()],
    ["91919190", (r) => r.skip()],
  ];
  for (const [wire, one] of reads) {
    // [value, [value], value], [[]]: the last value ends the array, and what opens after is at the first level.
    const r = Reader.within(unhex("93" + wire + "91" + wire + wire + "9190"), 8);
    r.arrayLen();
    assert.equal(r.depth(), 1, wire);
    one(r);
    // a read of another kind fails and is not counted
    for (const other of [() => r.str(), () => r.mapLen()]) assert.throws(other, (e: unknown) => e instanceof EncodeError, wire);
    assert.ok(!r.nil());
    r.arrayLen();
    assert.equal(r.depth(), 2, wire);
    one(r);
    one(r);
    r.arrayLen();
    assert.equal(r.depth(), 1, wire);
    r.arrayLen();
    r.done();
  }
});

test("an opening past the limit is refused at its byte and not read", () => {
  const reads: [string, string, (r: Reader) => unknown][] = [
    ["9100", "", (r) => r.arrayLen()], ["90", "", (r) => r.arrayLen()], ["dc000100", "", (r) => r.skip()], ["810000", "", (r) => r.mapLen()],
    ["920000", "", (r) => r.tagged()], ["92c0c0", "R: ", (r) => r.record(2, "R")], ["920001", "", (r) => r.num()], ["930000a3555344", "", (r) => r.money()],
  ];
  for (const [wire, place, one] of reads) {
    const after = (levels: number): Reader => {
      const r = Reader.within(unhex("91".repeat(levels) + wire), 20);
      for (let k = 0; k < levels; k++) r.arrayLen();
      return r;
    };
    one(after(19));
    const past = after(20);
    refused(wire, place + tooDeep(20, 20), () => one(past));
    assert.equal(past.i, 20, wire);
  }
});

test("an opening in JSON past the limit is refused at its byte", () => {
  const reads: [string, string, (r: JsonReader) => unknown][] = [
    ["[]", "", (r) => r.arrayOpen()], ["[ ]", "", (r) => r.mapOpen()], ["{}", "", (r) => r.objectOpen()], ['{"Ok":1}', "U: ", (r) => r.tag(names, "U")],
    ['{"case":"Ok"}', "E: ", (r) => r.caseTag(names, "E")], ['{"a":1}', "", (r) => r.skip()],
  ];
  for (const [text, place, one] of reads) {
    const after = (levels: number): JsonReader => {
      const r = json("[".repeat(levels) + " " + text, 3);
      for (let k = 0; k < levels; k++) r.arrayOpen();
      return r;
    };
    one(after(2));
    const past = after(3);
    refused(text, place + tooDeep(3, 4), () => one(past));
  }
});

test("a pair of a Map is a level, and a Json has none", () => {
  const r = json("[[1,[[[[]]]]],[2,0]] [[[]]]", 2);
  r.mapOpen();
  for (let first = true; r.mapMore(first); first = false) {
    r.int();
    r.pairValue();
    r.json();
    r.pairEnd();
  }
  refused("three arrays after", tooDeep(2, 23), () => r.skip());
  const one = json("[[1,2]]", 1);
  one.mapOpen();
  refused("a pair", tooDeep(1, 1), () => one.mapMore(true));
});

test('the way to the member "case" refuses no Json, and the object is counted once', () => {
  const r = json('{"any":[[[[]]]],"case":"Held"}', 1);
  assert.equal(r.caseTag(names, "E"), -2);
  r.objectOpen();
  assert.ok(r.nextKey(true));
  r.json();
  assert.ok(r.nextKey(false));
  r.skip();
  assert.ok(!r.nextKey(false));
  r.done();
  const none = json('{"any":[[]],"case":"Ok"}', 2);
  assert.equal(none.caseTag(names, "E"), -1);
  refused("a case with no fields", tooDeep(2, 8), () => none.skip());
});

test("what a reader passes over is counted", () => {
  const pass = (text: string): void => {
    const r = json(text, 3, true);
    r.objectOpen();
    r.nextKey(true);
    r.unknown("R", "a");
  };
  pass('{"later":[[1],[2]]}');
  refused("four levels", "R: " + tooDeep(3, 15), () => pass('{"later":[[1],[[2]]]}'));
});

// --- the setting ---

function linkCodec(added: string): Codec<unknown> {
  const descriptor = `{"types":[{"name":"Link","is":{"case":"Record","fields":[${added}{"name":"next","type":{"case":"Union","members":[{"case":"Named","name":"Link"},"Null"]},"default":null,"aliases":null}]}}],"root":{"case":"Named","name":"Link"}}`;
  const s = compile(readDescriptorJson(descriptor));
  return new Codec<unknown>({ name: "Link", schema: s.hashHex, write: (w, v) => write(s.root, w, v as never), read: (r) => read(s.root, r), writeJson: () => {}, readJson: () => null, jsonSchema: "{}", descriptor });
}

const links = (n: number): Uint8Array => {
  const b = new Uint8Array(n + 1).fill(0x91);
  b[n] = 0xc0;
  return b;
};

test("a context's setting holds for what it reads, of the codec's schema and of another", async () => {
  const first = linkCodec("");
  const later = linkCodec('{"name":"added","type":"Int","default":{"value":7},"aliases":null},');
  for (const limit of [1, 50, 1500, MAX_DEPTH_LIMIT]) {
    const m = new MarshalContext({ maxDepth: limit });
    m.own(first); // a descriptor is not held to the setting
    for (const reader of [first, later]) {
      await m.decodeFrom(reader, first.schema, links(limit));
      let error = "";
      try {
        await m.decodeFrom(reader, first.schema, links(limit + 1));
      } catch (e) {
        error = e instanceof EncodeError ? e.message : String(e);
      }
      assert.ok(error.endsWith(tooDeep(limit, limit)), `${limit} levels and one: ...${error.slice(-200)}`);
    }
  }
});

test("a message in JSON as deep as the maximum is read and written", () => {
  const s = linkCodec("").compileDescriptor();
  const text = (levels: number): string => '{"next":'.repeat(levels) + "null" + "}".repeat(levels);
  assert.ok(s.encodeJson(s.decodeJsonWithin(text(MAX_DEPTH_LIMIT), false, MAX_DEPTH_LIMIT)) === text(MAX_DEPTH_LIMIT));
  refused("one level more", tooDeep(MAX_DEPTH_LIMIT, MAX_DEPTH_LIMIT * 8), () => s.decodeJsonWithin(text(MAX_DEPTH_LIMIT + 1), false, MAX_DEPTH_LIMIT), true);
});

test("a reader with no context takes the shared context's setting", () => {
  const codec = linkCodec("");
  const before = MarshalContext.shared.currentConfig();
  try {
    MarshalContext.shared.configure({ ...before, maxDepth: 1200 });
    codec.decode(links(1200));
    refused("the codec", tooDeep(1200, 1200), () => codec.decode(links(1201)), true);
    refused("a reader", tooDeep(1200, 1200), () => new Reader(links(1201)).skip());
    refused("a JSON reader", tooDeep(1200, 1200), () => new JsonReader("[".repeat(1201)).skip());
    new MarshalContext({ maxDepth: 5 });
    codec.decode(links(1200));
  } finally {
    MarshalContext.shared.configure(before);
  }
  assert.equal(DEFAULT_MAX_DEPTH, 1000);
  refused("the default", tooDeep(1000, 1000), () => codec.decode(links(1001)), true);
});

test("a setting past the maximum or below one is refused, and the configuration stays as it was", () => {
  for (const depth of [2049, Infinity, 0, -1, 1.5, NaN]) {
    const m = new MarshalContext({ maxDepth: 9 });
    for (const set of [() => new MarshalContext({ maxDepth: depth }), () => m.configure({ maxDepth: depth })])
      assert.throws(set, (e: unknown) => e instanceof RangeError && e.message === `encode: the maxDepth ${depth} is refused: a maxDepth is from 1 to 2048`, String(depth));
    assert.equal(m.currentConfig().maxDepth, 9);
  }
});
