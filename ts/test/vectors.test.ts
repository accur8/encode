// Runs every vector of ../vectors through the Schema of the vector's descriptor (vectors/README.md).

import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { EncodeError, Json, Rec, Type, Value, compile, descriptorJson, descriptorMsgpack, descriptorOfDescriptor, descriptorSchema, readDescriptor, readDescriptorJson } from "../src/index.js";

// A vector file is a list of groups: one type, values of the type in both forms, and inputs a reader refuses.
// The file is itself read by this library, by the Schema of this descriptor.
const str: Type = { kind: "Str" };
const json: Type = { kind: "Json" };
const fileSchema = compile({
  root: { kind: "List", of: { kind: "Named", name: "Group" } },
  types: [
    {
      name: "Group",
      is: {
        kind: "Record",
        fields: [
          { name: "about", type: str }, { name: "descriptor", type: json },
          { name: "text", type: str, default: new Json('""') }, { name: "hash", type: str, default: new Json('""') },
          { name: "values", type: { kind: "List", of: { kind: "Named", name: "Held" } }, default: new Json("[]") },
          { name: "refused", type: { kind: "List", of: { kind: "Named", name: "Refused" } }, default: new Json("[]") },
          // refusedDescriptor: compiling the descriptor is refused with this error, and the group has nothing else
          { name: "refusedDescriptor", type: { kind: "Union", members: [str, { kind: "Null" }] } },
        ],
      },
    },
    { name: "Held", is: { kind: "Record", fields: [{ name: "json", type: json }, { name: "msgpack", type: str }, { name: "reads", type: { kind: "List", of: json }, default: new Json("[]") }] } },
    {
      name: "Refused",
      is: { kind: "Record", fields: [{ name: "json", type: json, default: new Json("null") }, { name: "msgpack", type: { kind: "Union", members: [str, { kind: "Null" }] } }, { name: "at", type: str },
        // text: a text for the JSON reader that is not JSON, in place of json
        { name: "text", type: { kind: "Union", members: [str, { kind: "Null" }] } }] },
    },
  ],
});

/** JSON text with no space outside a string. */
function compact(text: string): string {
  let out = "";
  let inString = false;
  for (let i = 0; i < text.length; i++) {
    const c = text[i]!;
    if (inString) {
      out += c;
      if (c === "\\") out += text[++i];
      else if (c === '"') inString = false;
    } else if (c === '"') {
      inString = true;
      out += c;
    } else if (!" \t\n\r".includes(c)) out += c;
  }
  return out;
}

const hex = (b: Uint8Array): string => Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
const unhex = (s: string): Uint8Array => Uint8Array.from(s.match(/../g) ?? [], (x) => parseInt(x, 16));

// dist/test/vectors.test.js is three folders below the repo
const vectors = join(dirname(fileURLToPath(import.meta.url)), "..", "..", "..", "vectors");
const files = readdirSync(vectors).filter((f) => f.endsWith(".json")).sort();

test("there are vector files", () => assert.ok(files.length > 0));

for (const file of files) {
  const groups = (fileSchema.decodeJson(readFileSync(join(vectors, file))) as Value[]).map((g) => (g as Rec).fields);
  for (const group of groups) {
    test(`${file}: ${group[0] as string}`, () => {
      const descriptorText = compact((group[1] as Json).text);
      const d = readDescriptorJson(descriptorText);
      const again = descriptorJson(d);
      assert.equal(again, descriptorText, "the descriptor written back");
      assert.equal(descriptorJson(readDescriptor(descriptorMsgpack(d))), again, "the descriptor through msgpack");
      const refusal = group[6] as string | null;
      if (refusal !== null) {
        assert.throws(() => compile(d), (e: unknown) => e instanceof EncodeError && e.message === refusal, `want the refusal ${refusal}`);
        return;
      }
      const s = compile(d);
      assert.equal(s.canonicalText, group[2]);
      assert.equal(s.hashHex, group[3]);
      (group[4] as Value[]).forEach((held, i) => {
        const [text, msgpack, reads] = (held as Rec).fields as [Json, string, Value[]];
        const want = compact(text.text);
        const packed = s.encode(s.decodeJson(want));
        assert.equal(hex(packed), msgpack, `value ${i}: msgpack`);
        assert.equal(s.encodeJson(s.decode(packed)), want, `value ${i}: JSON`);
        reads.forEach((other, j) => assert.equal(hex(s.encode(s.decodeJson((other as Json).text))), hex(packed), `value ${i} read ${j}`));
      });
      (group[5] as Value[]).forEach((refused, i) => {
        const [json, msgpack, at, text] = (refused as Rec).fields as [Json, string | null, string, string | null];
        assert.throws(
          () => (msgpack !== null ? s.decode(unhex(msgpack)) : s.decodeJson(text ?? json.text)),
          (e: unknown) => {
            assert.ok(e instanceof EncodeError, `refused ${i}: ${String(e)}`);
            assert.ok(e.message.startsWith(at), `refused ${i}: ${e.message}; want an error at "${at}"`);
            return true;
          },
          `refused ${i} was read; want an error at "${at}"`,
        );
      });
    });
  }
}

test("the type Descriptor describes itself, with the hash the Go library has", () => {
  assert.equal(descriptorSchema().hashHex, "96a06d54246e809b7364e7f1f2cdc4c7180e5d51eb901177e5f1ebe1c81eb4d7");
  assert.deepEqual(readDescriptorJson(descriptorJson(descriptorOfDescriptor)), descriptorOfDescriptor);
  assert.deepEqual(readDescriptor(descriptorMsgpack(descriptorOfDescriptor)), descriptorOfDescriptor);
});
