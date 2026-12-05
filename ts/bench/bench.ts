// One message, written and read by each codec (../../bench/README.md has what each is, and the results).
//
//   npm run bench

import { fromBinary, toBinary } from "@bufbuild/protobuf";
import { decode, encode } from "@msgpack/msgpack";
import { JsonReader, JsonWriter, Reader, Writer, compile } from "../src/index.js";
import { orderDescriptor, read, readJson, sample, write, writeJson } from "./order.js";
import { OrderSchema } from "./orderpb/order_pb.js";
import { protoOrder } from "./protobuf.js";

const order = sample();
const schema = compile(orderDescriptor);
const writer = new Writer(1024);
const jsonWriter = new JsonWriter();

write(writer, order);
const packed = writer.toBytes();
writeJson(jsonWriter, order);
const text = jsonWriter.toString();
const value = schema.decode(packed);

// The message as a program with no codec holds one: an object JSON.stringify and @msgpack/msgpack take whole.
const plain = { ...order, tags: Object.fromEntries(order.tags) };
const plainText = JSON.stringify(plain);
const plainPacked = encode(plain);
const proto = protoOrder(order);
const protoBytes = toBinary(OrderSchema, proto);

let sink = 0;

const cases: [string, () => void][] = [
  ["write encode-msgpack", () => { writer.reset(); write(writer, order); sink += writer.length; }],
  ["write encode-json", () => { jsonWriter.reset(); writeJson(jsonWriter, order); sink += jsonWriter.toString().length; }],
  ["write schema-msgpack", () => { sink += schema.encode(value).length; }],
  ["write schema-json", () => { sink += schema.encodeJson(value).length; }],
  ["write protobuf-es", () => { sink += toBinary(OrderSchema, proto).length; }],
  ["write msgpack-library", () => { sink += encode(plain).length; }],
  ["write JSON.stringify", () => { sink += JSON.stringify(plain).length; }],
  ["read encode-msgpack", () => { sink += read(new Reader(packed)).lines.length; }],
  ["read encode-json", () => { sink += readJson(new JsonReader(text)).lines.length; }],
  ["read schema-msgpack", () => { sink += schema.decode(packed) === null ? 0 : 1; }],
  ["read schema-json", () => { sink += schema.decodeJson(text) === null ? 0 : 1; }],
  ["read protobuf-es", () => { sink += fromBinary(OrderSchema, protoBytes).lines.length; }],
  ["read msgpack-library", () => { sink += (decode(plainPacked) as typeof plain).lines.length; }],
  ["read JSON.parse", () => { sink += (JSON.parse(plainText) as typeof plain).lines.length; }],
];

/** The nanoseconds one call of f takes: the least of several runs, each of a second after a warm up. */
function measure(f: () => void): number {
  for (let i = 0; i < 200000; i++) f();
  let best = Infinity;
  for (let run = 0; run < 5; run++) {
    let calls = 0;
    const start = process.hrtime.bigint();
    let elapsed = 0n;
    while (elapsed < 1000000000n) {
      for (let i = 0; i < 20000; i++) f();
      calls += 20000;
      elapsed = process.hrtime.bigint() - start;
    }
    best = Math.min(best, Number(elapsed) / calls);
  }
  return best;
}

console.log(`msgpack ${packed.length} bytes, JSON ${text.length} chars, protobuf ${protoBytes.length} bytes; node ${process.version}`);
for (const [name, f] of cases) console.log(`${name.padEnd(24)} ${measure(f).toFixed(0).padStart(6)} ns`);
if (sink === 0) throw new Error("nothing ran");
