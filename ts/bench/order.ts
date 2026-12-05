// Order is the message measured: the message of the Go benchmark (../../bench/order.go). The codec below is
// the codec a generator writes for Order, written by hand: every value goes straight between the bytes or the
// text and the message. msgpack fields are in the order of the names: customer, id, lines, note, placed,
// priority, rush, status, tags. A reader holds where the reader is in `at`, and an error is given the place
// once, where the read ends.

import { Descriptor, EncodeError, JsonReader, JsonWriter, Reader, Type, Writer, member, noCase } from "../src/index.js";

export interface Order {
  id: string;
  customer: string;
  placed: Date;
  priority: number;
  rush: boolean;
  status: Status;
  note: string | null;
  lines: Line[];
  tags: Map<string, number>;
}

export interface Line {
  sku: string;
  qty: number;
  priceCents: number;
}

/** An enum: a case's value is the case's index in the msgpack form. */
export const Status = { New: 0, Paid: 1, Shipped: 2 } as const;
export type Status = (typeof Status)[keyof typeof Status];
const statusNames = ["New", "Paid", "Shipped"];

export function sample(): Order {
  return {
    id: "ord_8f3a2c91d4", customer: "Ada Lovelace", placed: new Date(1793111400123), priority: 3, rush: true, status: Status.Paid,
    note: "leave at the side door",
    lines: Array.from({ length: 8 }, (_, i) => ({ sku: "SKU-" + String.fromCharCode(65 + i) + "-1000", qty: i + 1, priceCents: 1999 + 250 * i })),
    tags: new Map([["gift", 1], ["region", 44], ["repeat", 7]]),
  };
}

const str: Type = { kind: "Str" };
const int: Type = { kind: "Int" };

/** Order's descriptor, for the Schema's path. */
export const orderDescriptor: Descriptor = {
  root: { kind: "Named", name: "Order" },
  types: [
    {
      name: "Order",
      is: {
        kind: "Record",
        fields: [
          { name: "id", type: str }, { name: "customer", type: str }, { name: "placed", type: { kind: "Timestamp" } }, { name: "priority", type: int },
          { name: "rush", type: { kind: "Bool" } }, { name: "status", type: { kind: "Named", name: "Status" } },
          { name: "note", type: { kind: "Union", members: [str, { kind: "Null" }] } }, { name: "lines", type: { kind: "List", of: { kind: "Named", name: "Line" } } },
          { name: "tags", type: { kind: "Map", key: str, value: int } },
        ],
      },
    },
    { name: "Line", is: { kind: "Record", fields: [{ name: "sku", type: str }, { name: "qty", type: int }, { name: "priceCents", type: int }] } },
    { name: "Status", is: { kind: "Enum", cases: [{ name: "New" }, { name: "Paid" }, { name: "Shipped" }] } },
  ],
};

export function write(w: Writer, m: Order): void {
  w.arrayLen(9);
  w.str(m.customer);
  w.str(m.id);
  w.arrayLen(m.lines.length);
  for (const l of m.lines) {
    w.arrayLen(3);
    w.int(l.priceCents);
    w.int(l.qty);
    w.str(l.sku);
  }
  if (m.note === null) w.nil();
  else w.str(m.note);
  w.timestamp(m.placed);
  w.int(m.priority);
  w.bool(m.rush);
  w.int(m.status);
  w.mapLen(m.tags.size);
  for (const [k, v] of m.tags) {
    w.str(k);
    w.int(v);
  }
}

export function read(r: Reader): Order {
  let at = "Order";
  try {
    r.record(9, "Order");
    at = "Order.customer";
    const customer = r.str();
    at = "Order.id";
    const id = r.str();
    at = "Order.lines";
    const count = r.arrayLen();
    const lines: Line[] = new Array<Line>(count);
    for (let i = 0; i < count; i++) {
      at = "Order.lines";
      r.record(3, "Line");
      at = "Line.priceCents";
      const priceCents = r.int();
      at = "Line.qty";
      const qty = r.int();
      at = "Line.sku";
      lines[i] = { sku: r.str(), qty, priceCents };
    }
    at = "Order.note";
    const note = r.nil() ? null : r.str();
    at = "Order.placed";
    const placed = r.timestamp();
    at = "Order.priority";
    const priority = r.int();
    at = "Order.rush";
    const rush = r.bool();
    at = "Order.status";
    const status = r.int();
    if (status < 0 || status >= statusNames.length) throw noCase("Status", status, "a case");
    at = "Order.tags";
    const entries = r.mapLen();
    const tags = new Map<string, number>();
    for (let i = 0; i < entries; i++) {
      const k = r.str();
      tags.set(k, r.int());
    }
    return { id, customer, placed, priority, rush, status: status as Status, note, lines, tags };
  } catch (e) {
    throw e instanceof EncodeError ? e.at(at) : e;
  }
}

const idKey = member("id");
const customerKey = member("customer");
const placedKey = member("placed");
const priorityKey = member("priority");
const rushKey = member("rush");
const statusKey = member("status");
const noteKey = member("note");
const linesKey = member("lines");
const tagsKey = member("tags");
const skuKey = member("sku");
const qtyKey = member("qty");
const priceCentsKey = member("priceCents");

export function writeJson(w: JsonWriter, m: Order): void {
  w.raw("{");
  w.field(true, idKey);
  w.str(m.id);
  w.field(false, customerKey);
  w.str(m.customer);
  w.field(false, placedKey);
  w.timestamp(m.placed);
  w.field(false, priorityKey);
  w.int(m.priority);
  w.field(false, rushKey);
  w.bool(m.rush);
  w.field(false, statusKey);
  w.str(statusNames[m.status]!);
  w.field(false, noteKey);
  if (m.note === null) w.nul();
  else w.str(m.note);
  w.field(false, linesKey);
  w.raw("[");
  for (let i = 0; i < m.lines.length; i++) {
    const l = m.lines[i]!;
    w.raw(i > 0 ? ",{" : "{");
    w.field(true, skuKey);
    w.str(l.sku);
    w.field(false, qtyKey);
    w.int(l.qty);
    w.field(false, priceCentsKey);
    w.int(l.priceCents);
    w.raw("}");
  }
  w.raw("]");
  w.field(false, tagsKey);
  w.raw("[");
  let first = true;
  for (const [k, v] of m.tags) {
    w.raw(first ? "[" : ",[");
    first = false;
    w.str(k);
    w.raw(",");
    w.int(v);
    w.raw("]");
  }
  w.raw("]}");
}

const orderFields = ["id", "customer", "placed", "priority", "rush", "status", "lines", "tags"];

export function readJson(r: JsonReader): Order {
  let at: string | null = "Order";
  try {
    r.objectOpen();
    let id = "";
    let customer = "";
    let placed = new Date(0);
    let priority = 0;
    let rush = false;
    let status: Status = 0;
    let note: string | null = null;
    let lines: Line[] = [];
    let tags = new Map<string, number>();
    let seen = 0;
    for (let more = r.nextKey(true); more; more = r.nextKey(false)) {
      if (r.keyIs("id")) {
        at = "Order.id";
        seen |= 1;
        id = r.str();
      } else if (r.keyIs("customer")) {
        at = "Order.customer";
        seen |= 2;
        customer = r.str();
      } else if (r.keyIs("placed")) {
        at = "Order.placed";
        seen |= 4;
        placed = r.timestamp();
      } else if (r.keyIs("priority")) {
        at = "Order.priority";
        seen |= 8;
        priority = r.int();
      } else if (r.keyIs("rush")) {
        at = "Order.rush";
        seen |= 16;
        rush = r.bool();
      } else if (r.keyIs("status")) {
        at = "Order.status";
        seen |= 32;
        status = r.caseOf(statusNames, "Status") as Status;
      } else if (r.keyIs("note")) {
        at = "Order.note";
        note = r.nul() ? null : r.str();
      } else if (r.keyIs("lines")) {
        at = "Order.lines";
        seen |= 64;
        r.arrayOpen();
        lines = [];
        while (r.arrayMore(lines.length === 0)) lines.push(readJsonLine(r));
      } else if (r.keyIs("tags")) {
        at = "Order.tags";
        seen |= 128;
        r.mapOpen();
        tags = new Map();
        while (r.mapMore(tags.size === 0)) {
          const k = r.str();
          r.pairValue();
          tags.set(k, r.int());
          r.pairEnd();
        }
      } else {
        at = null;
        r.unknown("Order", "id, customer, placed, priority, rush, status, note, lines, tags");
      }
      at = "Order";
    }
    if (seen !== 255) {
      at = null;
      throw new EncodeError(`Order.${orderFields[31 - Math.clz32(~seen & (seen + 1))]}: the field is missing and has no default`);
    }
    return { id, customer, placed, priority, rush, status, note, lines, tags };
  } catch (e) {
    throw e instanceof EncodeError && at !== null ? e.at(at) : e;
  }
}

function readJsonLine(r: JsonReader): Line {
  r.objectOpen();
  let sku = "";
  let qty = 0;
  let priceCents = 0;
  let seen = 0;
  for (let more = r.nextKey(true); more; more = r.nextKey(false)) {
    if (r.keyIs("sku")) {
      seen |= 1;
      sku = r.str();
    } else if (r.keyIs("qty")) {
      seen |= 2;
      qty = r.int();
    } else if (r.keyIs("pricecents")) {
      seen |= 4;
      priceCents = r.int();
    } else r.unknown("Line", "sku, qty, priceCents");
  }
  if (seen !== 7) throw new EncodeError("Line: a field is missing and has no default");
  return { sku, qty, priceCents };
}
