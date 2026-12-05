// The benchmark's codec written by hand and the Schema write the same bytes in both forms, and every reader
// reads the sample back.

import assert from "node:assert/strict";
import { test } from "node:test";
import { EncodeError, JsonReader, JsonWriter, Reader, Writer, compile } from "../src/index.js";
import { orderDescriptor, read, readJson, sample, write, writeJson } from "../bench/order.js";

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
