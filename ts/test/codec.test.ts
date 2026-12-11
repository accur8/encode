// A Codec carries its message's descriptor, which compiles only for the codec's own schema hash: what a caller sends
// when a server that holds another schema of the message answers descriptorsWanted (spec section 10).

import assert from "node:assert/strict";
import { test } from "node:test";
import { Codec, EncodeError, descriptorJson, descriptorOfDescriptor, descriptorSchema } from "../src/index.js";

const descriptorText = descriptorJson(descriptorOfDescriptor);
const hash = descriptorSchema().hashHex;

function codec(schema: string, descriptor?: string): Codec<null> {
  return new Codec<null>({ name: "Descriptor", schema, write: () => {}, read: () => null, writeJson: () => {}, readJson: () => null, jsonSchema: "{}", descriptor });
}

test("a codec's descriptor compiles to the codec's schema hash", () => {
  const c = codec(hash, descriptorText);
  assert.equal(c.compileDescriptor().hashHex, hash);
  assert.equal(new TextDecoder().decode(c.descriptorBytes()), descriptorText);
});

test("a descriptor with another schema hash is refused", () => {
  const other = "00".repeat(32);
  assert.throws(() => codec(other, descriptorText).compileDescriptor(), (e: Error) => e instanceof EncodeError && e.message === `the descriptor has the schema hash ${hash}, not ${other}`);
});

test("a codec with no descriptor is refused, and a codec made without one has none", () => {
  assert.throws(() => codec(hash).compileDescriptor(), (e: Error) => e instanceof EncodeError && e.message === "Descriptor: the codec has no descriptor");
  assert.equal(codec(hash).descriptor, "");
});

test("a descriptor that does not read is refused, and says so", () => {
  assert.throws(() => codec(hash, '{"types":[]}').compileDescriptor(), (e: Error) => e instanceof EncodeError && e.message.startsWith("the descriptor: "));
});
