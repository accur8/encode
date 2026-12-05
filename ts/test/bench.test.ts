// The benchmark's codec written by hand and the Schema write the same bytes in both forms, and every reader
// reads the sample back.

import assert from "node:assert/strict";
import { test } from "node:test";
import { EncodeError, JsonReader, JsonWriter, Reader, Writer, compile } from "../src/index.js";
import { fromBinary, toBinary } from "@bufbuild/protobuf";
import { orderDescriptor, read, readJson, sample, write, writeJson } from "../bench/order.js";
import { OrderSchema } from "../bench/orderpb/order_pb.js";
import { protoOrder } from "../bench/protobuf.js";

test("the benchmark's codec and the Schema write one message", () => {
  const order = sample();
  const schema = compile(orderDescriptor);
  const w = new Writer();
  write(w, order);
  const packed = w.toBytes();
  const jw = new JsonWriter();
  writeJson(jw, order);
  const text = jw.toString();
  const value = schema.decodeJson(text);
  assert.deepEqual(schema.encode(value), packed);
  assert.equal(schema.encodeJson(value), text);
  assert.deepEqual(read(new Reader(packed)), order);
  assert.deepEqual(readJson(new JsonReader(text)), order);
  assert.deepEqual([packed.length, text.length], [216, 591]);
});

test("protobuf-es's message is the benchmark's message, and reads back as written", () => {
  const order = sample();
  const proto = protoOrder(order);
  const back = fromBinary(OrderSchema, toBinary(OrderSchema, proto));
  assert.deepEqual(
    { id: back.id, customer: back.customer, placed: Number(back.placedMillis), priority: Number(back.priority), rush: back.rush, status: back.status, note: back.note, lines: back.lines.map((l) => [l.sku, Number(l.qty), Number(l.priceCents)]), tags: Object.entries(back.tags).map(([k, v]) => [k, Number(v)]) },
    { id: order.id, customer: order.customer, placed: order.placed.getTime(), priority: order.priority, rush: order.rush, status: order.status, note: order.note, lines: order.lines.map((l) => [l.sku, l.qty, l.priceCents]), tags: Array.from(order.tags) },
  );
});

test("the benchmark's codec says where a message is refused", () => {
  const w = new JsonWriter();
  writeJson(w, sample());
  const text = w.toString();
  const refused = (changed: string): string => {
    try {
      readJson(new JsonReader(changed));
    } catch (e) {
      if (e instanceof EncodeError) return e.message;
    }
    return "read";
  };
  assert.ok(refused(text.replace('"priority":3', '"priority":"3"')).startsWith("Order.priority: "));
  assert.ok(refused(text.replace('"rush":true,', "")).startsWith("Order.rush: the field is missing"));
  assert.ok(refused(text.replace('"rush":true', '"rush":true,"extra":1')).startsWith('Order: the text has the member "extra"'));
  assert.ok(refused(text.replace('"id":"ord_8f3a2c91d4",', "")).startsWith("Order.id: the field is missing"));
});
