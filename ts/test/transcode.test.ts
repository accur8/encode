// Runs every vector of ../vectors/resolve (vectors/README.md): the writer's message written by the writer's Schema,
// transcoded, read by the reader's Schema and written as JSON by the reader's; a pair or a message the vector
// refuses, refused with the vector's words.

import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { EncodeError, Schema, Transcoder, compile, descriptorOfDescriptor, readDescriptorJson } from "../src/index.js";

interface Group {
  about: string;
  writer: unknown;
  reader: unknown;
  refused?: string;
  messages?: { writer?: unknown; writerMsgpack?: string; reader: unknown }[];
  refusedMessages?: { writer: unknown; at: string }[];
  deep?: { about: string; msgpack: Part[]; reader?: Part[]; refused?: string }[];
}

interface Part {
  text: string;
  times?: number;
}

/** A long input by a rule (vectors/README.md). */
const repeated = (parts: Part[]): string => parts.map((p) => p.text.repeat(p.times ?? 1)).join("");

// dist/test/transcode.test.js is three folders below the repo
const dir = join(dirname(fileURLToPath(import.meta.url)), "..", "..", "..", "vectors", "resolve");
const files = readdirSync(dir).filter((f) => f.endsWith(".json")).sort();

const schemaOf = (d: unknown): Schema => compile(readDescriptorJson(JSON.stringify(d)));
const unhex = (s: string) => new Uint8Array((s.match(/../g) ?? []).map((x) => parseInt(x, 16)));

test("there are transcoding vector files", () => {
  assert.ok(files.length > 0);
});

for (const file of files) {
  const groups = JSON.parse(new TextDecoder().decode(readFileSync(join(dir, file)))) as Group[];
  for (const g of groups) {
    test(`${file}: ${g.about}`, () => {
      const writer = schemaOf(g.writer);
      const reader = schemaOf(g.reader);
      if (g.refused) {
        assert.throws(() => new Transcoder(writer, reader), (e: unknown) => e instanceof EncodeError && e.message === g.refused);
        return;
      }
      const t = new Transcoder(writer, reader);
      (g.messages ?? []).forEach((m, i) => {
        const packed = m.writerMsgpack ? unhex(m.writerMsgpack) : writer.encode(writer.decodeJson(JSON.stringify(m.writer)));
        assert.equal(reader.encodeJson(reader.decode(t.transcode(packed))), JSON.stringify(m.reader), `message ${i}`);
        if (!m.writerMsgpack) {
          // Every message cut short is refused, never read past its end.
          for (let n = 0; n < packed.length; n++) assert.throws(() => t.transcode(packed.subarray(0, n)), (e: unknown) => e instanceof EncodeError, `message ${i} cut to ${n} bytes`);
        }
      });
      (g.refusedMessages ?? []).forEach((m, i) => {
        const packed = writer.encode(writer.decodeJson(JSON.stringify(m.writer)));
        assert.throws(() => t.transcode(packed), (e: unknown) => e instanceof EncodeError && e.message.startsWith(m.at), `refused message ${i}`);
      });
      for (const d of g.deep ?? []) {
        const packed = unhex(repeated(d.msgpack));
        if (d.refused !== undefined) {
          const want = d.refused;
          assert.throws(() => t.transcode(packed), (e: unknown) => e instanceof EncodeError && e.message.endsWith(want), `${d.about}; want "${want}"`);
          continue;
        }
        const out = t.transcode(packed);
        assert.ok(Array.from(out, (x) => x.toString(16).padStart(2, "0")).join("") === repeated(d.reader!), `${d.about}: rewritten otherwise`);
        reader.decode(out);
      }
    });
  }
}

test("two schemas of one hash: the message is answered as it is", () => {
  const s = compile(descriptorOfDescriptor);
  const msg = new Uint8Array([1, 2, 3]);
  assert.equal(new Transcoder(s, s).transcode(msg), msg);
});
