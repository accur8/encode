// The marshal context (spec section 11): a schema registered on first use, once; a writer's schema resolved, and
// kept; a hash nothing resolves refused naming the hash, or passed undecoded; a descriptor of another hash not
// trusted.

import assert from "node:assert/strict";
import { test } from "node:test";
import { Codec, EncodeError, MarshalContext, Resolver, Schema, UnknownSchemaError, compile, readDescriptorJson } from "../src/index.js";
import type { Node } from "../src/descriptor.js";
import { read, write } from "../src/values.js";

// Two schemas of one message, Order, from vectors/resolve/fields.json.
const writerDescriptor = `{"types":[{"name":"Order","is":{"case":"Record","fields":[{"name":"id","type":"Str","default":null},{"name":"note","type":{"case":"Union","members":["Str","Null"]},"default":null},{"name":"qty","type":"Int","default":null},{"name":"legacy","type":"Str","default":null}]}}],"root":{"case":"Named","name":"Order"}}`;
const readerDescriptor = `{"types":[{"name":"Order","is":{"case":"Record","fields":[{"name":"id","type":"Str","default":null},{"name":"note","type":{"case":"Union","members":["Str","Null"]},"default":null},{"name":"qty","type":"Int","default":null},{"name":"priority","type":"Int","default":{"value":3}},{"name":"tags","type":{"case":"Union","members":[{"case":"List","of":"Str"},"Null"]},"default":null}]}}],"root":{"case":"Named","name":"Order"}}`;

/** A Codec of a value by a descriptor, as generated code is a Codec of a class. */
function valueCodec(descriptor: string): Codec<unknown> {
  const s = compile(readDescriptorJson(descriptor));
  const root = (s as unknown as { root: Node }).root;
  return new Codec<unknown>({ name: "Order", schema: s.hashHex, write: (w, v) => write(root, w, v as never), read: (r) => read(root, r), writeJson: () => {}, readJson: () => null, jsonSchema: "{}", descriptor });
}

const writer = valueCodec(writerDescriptor);
const reader = valueCodec(readerDescriptor);
const writerSchema: Schema = writer.compileDescriptor();
const order = writerSchema.encode(writerSchema.decodeJson(`{"id":"A1","note":null,"qty":2,"legacy":"x"}`));

/** A Resolver over a map, which counts its calls and can be made to fail or to hold. */
class FakeRegistry implements Resolver {
  kept = new Map<string, string | Uint8Array>();
  resolves = 0;
  registers = 0;
  constructor(public failure?: string, private hold?: Promise<void>) {}
  async resolve(hashes: string[]) {
    this.resolves++;
    if (this.failure !== undefined) throw new Error(this.failure);
    const out = new Map<string, string | Uint8Array>();
    for (const h of hashes) {
      const d = this.kept.get(h);
      if (d !== undefined) out.set(h, d);
    }
    return out;
  }
  async register(descriptors: Uint8Array[]) {
    if (this.hold !== undefined) await this.hold;
    this.registers++;
    if (this.failure !== undefined) throw new Error(this.failure);
    for (const d of descriptors) this.kept.set(compile(readDescriptorJson(d)).hashHex, d);
  }
  seenFailure?: string;
  told: string[][] = [];
  async seen(hashes: string[]) {
    if (this.seenFailure !== undefined) throw new Error(this.seenFailure);
    this.told.push([...hashes].sort());
  }
}

async function refusal(body: () => Promise<unknown>): Promise<unknown> {
  try {
    await body();
  } catch (e) {
    return e;
  }
  throw new Error("not refused");
}

async function waitFor(ok: () => boolean): Promise<void> {
  const deadline = Date.now() + 5000;
  while (!ok()) {
    if (Date.now() > deadline) throw new Error("timed out");
    await new Promise((resolve) => setTimeout(resolve, 1));
  }
}

test("a writer registers its schema once; a reader of another schema resolves the writer's, once", async () => {
  const registry = new FakeRegistry();
  const writing = new MarshalContext({ resolver: registry, waitForRegister: true });
  for (let i = 0; i < 3; i++) await writing.writing(writer);
  assert.equal(registry.registers, 1);
  assert.ok(registry.kept.has(writer.schema));

  const reading = new MarshalContext({ resolver: registry });
  for (let i = 0; i < 2; i++) assert.equal((await reading.schema(writer.schema))?.hashHex, writer.schema);
  assert.equal(registry.resolves, 1);
});

test("a message under the codec's own hash is read as it is, and the registry is not asked", async () => {
  const registry = new FakeRegistry();
  const read = await new MarshalContext({ resolver: registry }).decodeFrom(writer, writer.schema, order);
  assert.ok("message" in read);
  assert.equal(writerSchema.encodeJson(read.message as never), `{"id":"A1","note":null,"qty":2,"legacy":"x"}`);
  assert.equal(registry.resolves, 0);
});

test("a hash nothing resolves is refused naming the hash, or passed undecoded by setting", async () => {
  const registry = new FakeRegistry();
  const e = await refusal(() => new MarshalContext({ resolver: registry }).decodeFrom(reader, writer.schema, order));
  assert.ok(e instanceof UnknownSchemaError && e.hash === writer.schema && e.message.includes(writer.schema), String(e));

  const passed = await new MarshalContext({ resolver: registry, unknown: "pass" }).decodeFrom(reader, writer.schema, order);
  assert.ok("undecoded" in passed && passed.undecoded.hash === writer.schema && passed.undecoded.bytes === order);

  registry.failure = "the registry is down";
  const down = await refusal(() => new MarshalContext({ resolver: registry }).decodeFrom(reader, writer.schema, order));
  assert.ok(down instanceof UnknownSchemaError && down.message.includes("the registry is down"), String(down));
});

test("a message under another schema is read by the writer's resolved schema, transcoded; the schema is resolved once", async () => {
  const registry = new FakeRegistry();
  registry.kept.set(writer.schema, writerDescriptor);
  const m = new MarshalContext({ resolver: registry });
  const readerSchema = reader.compileDescriptor();
  for (let i = 0; i < 2; i++) {
    const read = await m.decodeFrom(reader, writer.schema, order);
    assert.ok("message" in read);
    assert.equal(readerSchema.encodeJson(read.message as never), `{"id":"A1","note":null,"qty":2,"priority":3,"tags":null}`);
  }
  assert.equal(registry.resolves, 1);
});

test("a descriptor of another hash is not trusted, from a caller or from a registry", async () => {
  assert.ok((await refusal(() => new MarshalContext().schema(writer.schema, readerDescriptor))) instanceof EncodeError);
  const lying = new FakeRegistry();
  lying.kept.set(writer.schema, readerDescriptor);
  assert.equal(await new MarshalContext({ resolver: lying }).schema(writer.schema), undefined);
  const e = await refusal(() => new MarshalContext({ resolver: lying }).decodeFrom(reader, writer.schema, order));
  assert.ok(e instanceof UnknownSchemaError && e.message.includes("the schema registry's answer"), String(e));
});

test("a descriptor the caller sent is used before the registry is asked, and kept", async () => {
  const registry = new FakeRegistry();
  const m = new MarshalContext({ resolver: registry });
  assert.ok((await m.schema(writer.schema, writerDescriptor)) !== undefined);
  assert.ok((await m.schema(writer.schema)) !== undefined);
  assert.equal(registry.resolves, 0);
});

test("in the background a write does not wait, and a failed registration is tried again after retryAfterMillis, not before; waiting, a write fails with the registry", async () => {
  let release!: () => void;
  const held = new FakeRegistry(undefined, new Promise<void>((resolve) => (release = resolve)));
  await new MarshalContext({ resolver: held }).writing(writer);
  assert.equal(held.registers, 0);
  release();
  await waitFor(() => held.registers === 1);

  const failing = new FakeRegistry("refused");
  const m = new MarshalContext({ resolver: failing, retryAfterMillis: 300 });
  await m.writing(writer);
  await waitFor(() => failing.registers === 1);
  await new Promise((resolve) => setTimeout(resolve, 5));
  for (let i = 0; i < 5; i++) await m.writing(writer);
  assert.equal(failing.registers, 1, "writes soon after the failure do not ask the registry again");
  await new Promise((resolve) => setTimeout(resolve, 600));
  await m.writing(writer);
  await waitFor(() => failing.registers === 2);

  const e = await refusal(() => new MarshalContext({ resolver: failing, waitForRegister: true }).writing(writer));
  assert.ok(e instanceof EncodeError && e.message.includes("refused"), String(e));
});

test("a resolver that does not answer within the timeout is a failure", async () => {
  const slow: Resolver = { resolve: () => new Promise(() => {}), register: async () => {}, seen: async () => {} };
  const e = await refusal(() => new MarshalContext({ resolver: slow, timeoutMillis: 50 }).decodeFrom(reader, writer.schema, order));
  assert.ok(e instanceof UnknownSchemaError && e.message.includes("did not answer within 50 ms"), String(e));
});

test("what a program writes and reads is told with seen: the first at once, then at most once per seenEveryMillis; a failed report's hashes go with the next", async () => {
  const registry = new FakeRegistry();
  const m = new MarshalContext({ resolver: registry, seenEveryMillis: 300 });
  await m.writing(writer);
  await waitFor(() => registry.told.length === 1);
  assert.deepEqual(registry.told[0], [writer.schema]);
  // within seenEveryMillis nothing is told; the next note after it tells every hash noted since, once each: the
  // writer's hash noted only by reading, twice, and one noted by hand
  registry.kept.set(writer.schema, writerDescriptor);
  for (let i = 0; i < 2; i++) await m.decodeFrom(reader, writer.schema, order);
  m.seen("cc");
  assert.equal(registry.told.length, 1);
  await new Promise((resolve) => setTimeout(resolve, 600));
  m.seen();
  await waitFor(() => registry.told.length === 2);
  assert.deepEqual(registry.told[1], [writer.schema, "cc"].sort());

  const failing = new FakeRegistry();
  failing.seenFailure = "down";
  const f = new MarshalContext({ resolver: failing, seenEveryMillis: 300 });
  f.seen("aa");
  await new Promise((resolve) => setTimeout(resolve, 600));
  failing.seenFailure = undefined;
  f.seen("bb");
  await waitFor(() => failing.told.length === 1);
  assert.deepEqual(failing.told[0], ["aa", "bb"]);
});
