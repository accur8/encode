// What a descriptor may cost (../spec/README.md, sections 8, 10 and 11): the vectors of ../vectors/limits, and the setting.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { Codec, DEFAULT_MAX_SCHEMA_TEXT, Descriptor, EncodeError, Json, MAX_SCHEMA_TEXT_LIMIT, MarshalContext, Schema, Transcoder, Type, compile, descriptorJson, readDescriptorJson } from "../src/index.js";
import { TextWriter, compileWithin } from "../src/descriptor.js";
import { MAX_OPEN_TYPES } from "../src/schema_limits.js";

/** f is refused with an error that is want, or that ends with want. */
function refused(what: string, want: string, f: () => unknown, ending = false): void {
  assert.throws(f, (e: unknown) => {
    assert.ok(e instanceof EncodeError && (ending ? e.message.endsWith(want) : e.message === want), `${what}: ...${String(e).slice(-300)}; want "${want}"`);
    return true;
  }, `${what}: want "${want}"`);
}

const textRefusal = (name: string, limit: number): string => `${name}: the canonical text is longer than the limit of ${limit} bytes`;
const named = (name: string): Type => ({ kind: "Named", name });

/** n records, each of two fields of the one before: a text that doubles with each. */
function doubling(n: number): Descriptor {
  const d: Descriptor = { root: named(`T${n - 1}`), types: [{ name: "T0", is: { kind: "Record", fields: [{ name: "a", type: { kind: "Int" } }] } }] };
  for (let i = 1; i < n; i++) d.types.push({ name: `T${i}`, is: { kind: "Record", fields: [{ name: "a", type: named(`T${i - 1}`) }, { name: "b", type: named(`T${i - 1}`) }] } });
  return d;
}

test("a text is refused at the byte past the limit, while it is written", () => {
  const whole = compileWithin(doubling(6), DEFAULT_MAX_SCHEMA_TEXT, 0);
  const size = whole.canonicalText.length;
  assert.equal(compileWithin(doubling(6), size, 0).hashHex, whole.hashHex);
  refused("a byte past", textRefusal("T5", size - 1), () => compileWithin(doubling(6), size - 1, 0));
  // 15 types are a text of 426 KB.
  const large = compileWithin(doubling(15), MAX_SCHEMA_TEXT_LIMIT, 0);
  for (const [s, limit] of [...Array.from({ length: size - 1 }, (_, i) => [whole, i + 1] as const), [large, 2048] as const]) {
    const w = new TextWriter(limit);
    assert.throws(() => w.write(s.root));
    assert.ok(w.length <= limit && w.text.length === w.length, `the limit ${limit}: ${w.length} bytes are held`);
  }
  refused("15 types", textRefusal("T14", 2048), () => compileWithin(doubling(15), 2048, 0));
});

// 15 types at the most, whose text is 426 KB: a library that lost the limit fails, and takes no more than that.
test("a text past the limit is refused at the default", () => {
  for (const n of [13, 15]) refused(`${n} types`, textRefusal(`T${n - 1}`, 65536), () => compile(doubling(n)));
});

// --- the vectors ---

interface Part {
  text: string;
  times?: number;
}

/** A long text by a rule: {i} in a part is the number of the repetition, from 0, and {i+1} the next. */
function numbered(parts: Part[]): string {
  const out: string[] = [];
  for (const p of parts) {
    if (p.times === undefined) out.push(p.text);
    else for (let i = 0; i < p.times; i++) out.push(p.text.replaceAll("{i+1}", String(i + 1)).replaceAll("{i}", String(i)));
  }
  return out.join("");
}

// dist/test/schema_limits.test.js is three folders below the repo
const dir = join(dirname(fileURLToPath(import.meta.url)), "..", "..", "..", "vectors", "limits");
const groups = (file: string): unknown => JSON.parse(new TextDecoder().decode(readFileSync(join(dir, file))));
const compiled = (parts: Part[]): Schema => compile(readDescriptorJson(numbered(parts)));
const unhex = (s: string): Uint8Array => Uint8Array.from(s.match(/../g) ?? [], (x) => parseInt(x, 16));

for (const g of groups("descriptors.json") as { about: string; descriptor: Part[]; hash?: string; refused?: string }[]) {
  test(`descriptors.json: ${g.about}`, () => {
    if (g.refused !== undefined) refused(g.about, g.refused, () => compiled(g.descriptor), true);
    else assert.equal(compiled(g.descriptor).hashHex, g.hash);
  });
}

for (const g of groups("pairs.json") as { about: string; writer: Part[]; reader: Part[]; refused?: string; messages?: { about: string; msgpack: Part[]; refused?: string }[] }[]) {
  test(`pairs.json: ${g.about}`, () => {
    const writer = compiled(g.writer);
    const reader = compiled(g.reader);
    if (g.refused !== undefined) return refused(g.about, g.refused, () => new Transcoder(writer, reader), true);
    const t = new Transcoder(writer, reader);
    for (const m of g.messages ?? []) {
      const message = unhex(numbered(m.msgpack));
      if (m.refused !== undefined) refused(m.about, m.refused, () => t.transcode(message), true);
      else reader.decode(t.transcode(message));
    }
  });
}

test("64 enums, each in a field of a case of the one before, are compiled and planned", () => {
  const chain = (from: number, added: boolean): Schema => {
    const d: Descriptor = { root: named(`E${from}`), types: [{ name: "End", is: { kind: "Record", fields: added ? [{ name: "b", type: { kind: "List", of: { kind: "Int" } }, default: new Json("[1]") }] : [] } }] };
    for (let i = 0; i < MAX_OPEN_TYPES; i++) d.types.push({ name: `E${i}`, is: { kind: "Enum", cases: [{ name: "Only", fields: [{ name: "a", type: named(i < MAX_OPEN_TYPES - 1 ? `E${i + 1}` : "End") }] }] } });
    return compile(d);
  };
  new Transcoder(chain(3, false), chain(3, true));
  refused("65 types", "the types nest deeper than the limit of 64", () => chain(0, false), true);
});

// --- the setting, and the caches ---

test("a context's setting holds for the schemas it compiles, and the shared one's for the others", async () => {
  const s = compile(doubling(6));
  const size = s.canonicalText.length;
  const descriptor = descriptorJson(doubling(6));
  const codec = new Codec<unknown>({ name: "C", schema: s.hashHex, write: () => {}, read: () => null, writeJson: () => {}, readJson: () => null, jsonSchema: "{}", descriptor });
  for (const limit of [size, MAX_SCHEMA_TEXT_LIMIT]) {
    new MarshalContext({ maxSchemaText: limit }).own(codec);
    assert.ok((await new MarshalContext({ maxSchemaText: limit }).schema(s.hashHex, descriptor)) !== undefined);
  }
  for (const limit of [1, size - 1]) {
    const m = new MarshalContext({ maxSchemaText: limit });
    const want = "the descriptor: " + textRefusal("T5", limit);
    refused("own", "C: " + want, () => m.own(codec));
    assert.equal(await m.schema(s.hashHex, descriptor).then(() => "", (e: unknown) => (e as Error).message), want);
  }
  const before = MarshalContext.shared.currentConfig();
  try {
    MarshalContext.shared.configure({ ...before, maxSchemaText: size - 1 });
    refused("compiled with no context", textRefusal("T5", size - 1), () => compile(doubling(6)));
    refused("a codec", "the descriptor: " + textRefusal("T5", size - 1), () => codec.compileDescriptor());
  } finally {
    MarshalContext.shared.configure(before);
  }
  compile(doubling(6));
});

test("a setting past the maximum or below one is refused, and the configuration stays as it was", () => {
  for (const size of [1024 * 1024 + 1, Infinity, 0, -1, 1.5, NaN]) {
    const m = new MarshalContext({ maxSchemaText: 9 });
    for (const set of [() => new MarshalContext({ maxSchemaText: size }), () => m.configure({ maxSchemaText: size })])
      assert.throws(set, (e: unknown) => e instanceof RangeError && e.message === `encode: the maxSchemaText ${size} is refused: a maxSchemaText is from 1 to 1048576`, String(size));
    assert.equal(m.currentConfig().maxSchemaText, 9);
  }
  assert.equal(DEFAULT_MAX_SCHEMA_TEXT, 65536);
});

test("the schemas and the transcoders kept for callers are held to 8 MB", async () => {
  const m = new MarshalContext();
  const own = compile({ root: named("R"), types: [{ name: "R", is: { kind: "Record", fields: [] } }] });
  for (let i = 0; i < 100; i++) {
    const d: Descriptor = { root: named("R"), types: [{ name: "R", is: { kind: "Record", fields: [{ name: `f${i}`, type: { kind: "Int" }, aliases: ["x".repeat(100_000)] }] } }] };
    const hash = compile(d).hashHex;
    for (let k = 0; k < 2; k++) m.transcoder((await m.schema(hash, descriptorJson(d)))!, own);
  }
  assert.deepEqual(m.kept(), [83, 83]);
});
