// A value of a Schema's type, held with no generated code:
//
//   Str        string
//   Int        bigint: every Int, exactly
//   Num        Num
//   Bool       boolean
//   Bytes      Uint8Array
//   Timestamp  Date
//   Duration   Millis, a count of milliseconds
//   Json       Json
//   Date       PlainDate
//   Time       PlainTime
//   Money      Money
//   null       null
//   a list     Value[]
//   a Map      Entries, in the order read
//   a record   Rec
//   an enum    CaseValue
//   a union    MemberValue
//
// A Schema's readers answer these, and a Schema's writers take these and refuse anything else. This is the path
// of a test vector and of a tool; a generated codec reads a message straight into the message's own type.

import { Kind, Node } from "./descriptor.js";
import { JsonReader, JsonWriter } from "./json.js";
import { Reader, Writer, noCase } from "./msgpack.js";
import { EncodeError, Json, Money, Num, PlainDate, PlainTime, at, placed } from "./prims.js";

export type Value = string | bigint | Num | boolean | Uint8Array | Date | Millis | Json | PlainDate | PlainTime | Money | null | Value[] | Entries | Rec | CaseValue | MemberValue;

/** A Duration: a count of milliseconds. */
export class Millis {
  constructor(readonly millis: number) {}
}

/** A Map: the keys and values, in the order read. */
export class Entries {
  constructor(readonly entries: { key: Value; value: Value }[]) {}
}

/** A record's fields, in the order the model declares them. */
export class Rec {
  constructor(readonly fields: Value[]) {}
}

/** An enum's case: the case's index in the msgpack form, and the case's fields when the case has fields. */
export class CaseValue {
  constructor(readonly index: number, readonly fields?: Rec) {}
}

/** A union's member: the member's index in the msgpack form, and the value. */
export class MemberValue {
  constructor(readonly index: number, readonly value: Value) {}
}

function notA(n: Node, v: unknown): EncodeError {
  const held = v === null ? "null" : typeof v === "object" ? (v as object).constructor.name : typeof v;
  return new EncodeError(`${n.name}: the value is a ${held}, which is not how a ${n.name} is held`);
}

// --- JSON ---

// The functions below call themselves for each level of a value. So each says the place of an error in a catch of its
// own and not with `at`, whose two calls would stand on the call stack at every level, and each kind that holds values
// has a function apart, so that the frame of the one that chooses is small.

export function readJson(n: Node, r: JsonReader): Value {
  while (n.kind === Kind.Nullable) {
    if (r.nul()) return null;
    n = n.elem!;
  }
  switch (n.kind) {
    case Kind.Prim:
      return readJsonPrim(n, r);
    case Kind.List:
      return readJsonList(n, r);
    case Kind.Map:
      return readJsonMap(n, r);
    case Kind.Record:
      return readJsonRecord(n, r, false);
    case Kind.Enum:
      return readJsonEnum(n, r);
    default:
      return readJsonUnion(n, r);
  }
}

function readJsonPrim(n: Node, r: JsonReader): Value {
  switch (n.prim!) {
    case "Str":
      return r.str();
    case "Int":
      return r.bigInt();
    case "Num":
      return r.num();
    case "Bool":
      return r.bool();
    case "Bytes":
      return r.bytes();
    case "Timestamp":
      return r.timestamp();
    case "Duration":
      return new Millis(r.duration());
    case "Date":
      return r.date();
    case "Time":
      return r.time();
    case "Money":
      return r.money();
    default:
      return r.json();
  }
}

function readJsonList(n: Node, r: JsonReader): Value {
  r.arrayOpen();
  const list: Value[] = [];
  while (r.arrayMore(list.length === 0)) {
    try {
      list.push(readJson(n.elem!, r));
    } catch (e) {
      throw placed(e, `[${list.length}]`);
    }
  }
  return list;
}

function readJsonMap(n: Node, r: JsonReader): Value {
  r.mapOpen();
  const entries: { key: Value; value: Value }[] = [];
  while (r.mapMore(entries.length === 0)) {
    const key = readJson(n.key!, r);
    r.pairValue();
    try {
      entries.push({ key, value: readJson(n.elem!, r) });
    } catch (e) {
      throw placed(e, `[${String(key)}]`);
    }
    r.pairEnd();
  }
  return new Entries(entries);
}

function readJsonEnum(n: Node, r: JsonReader): Value {
  if (!n.anyFields) return new CaseValue(r.caseOf(n.caseNames, n.name));
  const tag = r.caseTag(n.caseNames, n.name);
  const bare = tag >= 0;
  const i = bare ? tag : -1 - tag;
  const record = n.caseRecords[i];
  if (!record) {
    if (!bare) r.skip();
    return new CaseValue(i);
  }
  if (bare) throw new EncodeError(`${record.name}: the case has fields, and the text has the case with none`);
  return new CaseValue(i, readJsonRecord(record, r, true));
}

function readJsonUnion(n: Node, r: JsonReader): Value {
  if (n.nullable && r.nul()) return null;
  const i = r.tag(n.memberNames, n.name);
  let v: Value;
  try {
    v = readJson(n.members[i]!, r);
  } catch (e) {
    throw placed(e, n.name);
  }
  r.tagEnd();
  return new MemberValue(i, v);
}

/** Reads an object as the record's fields. caseFields: the object is an enum's case, whose member "case" is not
 * a field.
 */
function readJsonRecord(n: Node, r: JsonReader, caseFields: boolean): Rec {
  at(n.name, () => r.objectOpen());
  const count = n.fields.length;
  const level = r.openContainers;
  r.room?.takeAt(count, level);
  const values: Value[] = new Array<Value>(count).fill(null);
  const seen: boolean[] = new Array<boolean>(count).fill(false);
  for (let first = true; ; first = false) {
    const key = at(n.name, () => r.key(first));
    if (key === undefined) break;
    const i = n.byLower.get(key);
    if (i === undefined) {
      if (caseFields && key === "case") at(n.name, () => r.skip());
      else r.unknown(n.name, n.fieldList);
      continue;
    }
    const f = n.fields[i]!;
    if (seen[i]) throw new EncodeError(`${n.name}.${f.name}: the object holds the field twice`);
    seen[i] = true;
    try {
      values[i] = readJson(f.type, r);
    } catch (e) {
      throw placed(e, n.name + "." + f.name);
    }
  }
  for (let i = 0; i < count; i++) {
    if (seen[i]) continue;
    const f = n.fields[i]!;
    if (f.hasDefault) {
      r.room?.takeAt(f.defaultSize, level + f.defaultDepth);
      values[i] = f.default;
    } else if (!(f.type.kind === Kind.Nullable || (f.type.kind === Kind.Union && f.type.nullable))) throw new EncodeError(`${n.name}.${f.name}: the field is missing and has no default`);
  }
  return new Rec(values);
}

export function writeJson(n: Node, w: JsonWriter, v: Value): void {
  while (n.kind === Kind.Nullable) {
    if (v === null) return w.nul();
    n = n.elem!;
  }
  switch (n.kind) {
    case Kind.Prim:
      return writeJsonPrim(n, w, v);
    case Kind.List:
      if (!Array.isArray(v)) throw notA(n, v);
      return writeJsonList(n, w, v);
    case Kind.Map:
      if (!(v instanceof Entries)) throw notA(n, v);
      return writeJsonMap(n, w, v);
    case Kind.Record:
      if (!(v instanceof Rec)) throw notA(n, v);
      w.raw("{");
      return writeJsonFields(n, w, v, true);
    case Kind.Enum:
      if (!(v instanceof CaseValue)) throw notA(n, v);
      return writeJsonEnum(n, w, v);
    default:
      if (v === null && n.nullable) return w.nul();
      if (!(v instanceof MemberValue)) throw notA(n, v);
      return writeJsonUnion(n, w, v);
  }
}

function writeJsonPrim(n: Node, w: JsonWriter, v: Value): void {
  switch (n.prim!) {
    case "Str":
      if (typeof v === "string") return w.str(v);
      break;
    case "Int":
      if (typeof v === "bigint") return w.int(v);
      break;
    case "Num":
      if (v instanceof Num) return w.num(v);
      break;
    case "Bool":
      if (typeof v === "boolean") return w.bool(v);
      break;
    case "Bytes":
      if (v instanceof Uint8Array) return w.bytes(v);
      break;
    case "Timestamp":
      if (v instanceof Date) return w.timestamp(v);
      break;
    case "Duration":
      if (v instanceof Millis) return w.duration(v.millis);
      break;
    case "Date":
      if (v instanceof PlainDate) return w.date(v);
      break;
    case "Time":
      if (v instanceof PlainTime) return w.time(v);
      break;
    case "Money":
      if (v instanceof Money) return w.money(v);
      break;
    default:
      if (v instanceof Json) return w.json(v);
  }
  throw notA(n, v);
}

function writeJsonList(n: Node, w: JsonWriter, v: Value[]): void {
  w.raw("[");
  for (let i = 0; i < v.length; i++) {
    if (i > 0) w.raw(",");
    try {
      writeJson(n.elem!, w, v[i]!);
    } catch (e) {
      throw placed(e, `[${i}]`);
    }
  }
  w.raw("]");
}

function writeJsonMap(n: Node, w: JsonWriter, v: Entries): void {
  w.raw("[");
  for (let i = 0; i < v.entries.length; i++) {
    const e = v.entries[i]!;
    w.raw(i > 0 ? ",[" : "[");
    writeJson(n.key!, w, e.key);
    w.raw(",");
    try {
      writeJson(n.elem!, w, e.value);
    } catch (error) {
      throw placed(error, `[${String(e.key)}]`);
    }
    w.raw("]");
  }
  w.raw("]");
}

function writeJsonEnum(n: Node, w: JsonWriter, v: CaseValue): void {
  const record = caseOf(n, v);
  if (!record) return w.str(n.caseNames[v.index]!);
  w.caseOpen(n.caseNames[v.index]!);
  return writeJsonFields(record, w, v.fields!, false);
}

function writeJsonUnion(n: Node, w: JsonWriter, v: MemberValue): void {
  if (v.index < 0 || v.index >= n.members.length) throw noCase(n.name, v.index, "a member");
  w.tag(n.memberNames[v.index]!);
  try {
    writeJson(n.members[v.index]!, w, v.value);
  } catch (e) {
    throw placed(e, n.name);
  }
  w.raw("}");
}

/** The record of the case a CaseValue holds, undefined for a case with no fields, when the enum has the case
 * and the fields are held as the case has them.
 */
function caseOf(n: Node, c: CaseValue): Node | undefined {
  if (!Number.isInteger(c.index) || c.index < 0 || c.index >= n.caseNames.length) throw noCase(n.name, c.index, "a case");
  const record = n.caseRecords[c.index];
  if ((record === undefined) !== (c.fields === undefined)) throw new EncodeError(`${n.name}.${n.caseNames[c.index]}: the value and the case do not agree on whether the case has fields`);
  return record;
}

function sameCount(n: Node, rec: Rec): void {
  if (rec.fields.length !== n.fields.length) throw new EncodeError(`${n.name}: the value has ${rec.fields.length} fields and ${n.name} has ${n.fields.length}`);
}

/** Writes a record's fields and the closing brace. first: the next member is the object's first. */
function writeJsonFields(n: Node, w: JsonWriter, rec: Rec, first: boolean): void {
  sameCount(n, rec);
  for (let i = 0; i < n.fields.length; i++) {
    const f = n.fields[i]!;
    w.field(first && i === 0, f.member);
    try {
      writeJson(f.type, w, rec.fields[i]!);
    } catch (e) {
      throw placed(e, n.name + "." + f.name);
    }
  }
  w.raw("}");
}

// --- msgpack ---

export function read(n: Node, r: Reader): Value {
  while (n.kind === Kind.Nullable) {
    if (r.nil()) return null;
    n = n.elem!;
  }
  switch (n.kind) {
    case Kind.Prim:
      return readPrim(n, r);
    case Kind.List:
      return readList(n, r);
    case Kind.Map:
      return readMap(n, r);
    case Kind.Record:
      return readRecord(n, r);
    case Kind.Enum:
      return readEnum(n, r);
    default:
      return readUnion(n, r);
  }
}

function readPrim(n: Node, r: Reader): Value {
  switch (n.prim!) {
    case "Str":
      return r.str();
    case "Int":
      return r.bigInt();
    case "Num":
      return r.num();
    case "Bool":
      return r.bool();
    case "Bytes":
      return r.bytes();
    case "Timestamp":
      return r.timestamp();
    case "Duration":
      return new Millis(r.duration());
    case "Date":
      return r.date();
    case "Time":
      return r.time();
    case "Money":
      return r.money();
    default:
      return r.json();
  }
}

function readList(n: Node, r: Reader): Value {
  const count = r.arrayLen();
  const list: Value[] = [];
  for (let i = 0; i < count; i++) {
    try {
      list.push(read(n.elem!, r));
    } catch (e) {
      throw placed(e, `[${i}]`);
    }
  }
  return list;
}

function readMap(n: Node, r: Reader): Value {
  const count = r.mapLen();
  const entries: { key: Value; value: Value }[] = [];
  for (let i = 0; i < count; i++) {
    const key = read(n.key!, r);
    try {
      entries.push({ key, value: read(n.elem!, r) });
    } catch (e) {
      throw placed(e, `[${String(key)}]`);
    }
  }
  return new Entries(entries);
}

function readEnum(n: Node, r: Reader): Value {
  if (!r.isArray()) {
    const i = at(n.name, () => r.bigInt());
    if (i < 0n || i >= BigInt(n.caseNames.length) || n.caseRecords[Number(i)]) throw noCase(n.name, i, "a case without fields");
    return new CaseValue(Number(i));
  }
  const i = at(n.name, () => taggedIndex(r));
  const record = i >= 0 && i < n.caseNames.length ? n.caseRecords[i] : undefined;
  if (!record) throw noCase(n.name, i, "a case with fields");
  return new CaseValue(i, readRecord(record, r));
}

function readUnion(n: Node, r: Reader): Value {
  if (n.nullable && r.nil()) return null;
  const i = at(n.name, () => taggedIndex(r));
  if (i < 0 || i >= n.members.length) throw noCase(n.name, i, "a member");
  try {
    return new MemberValue(i, read(n.members[i]!, r));
  } catch (e) {
    throw placed(e, n.name);
  }
}

/** The index of [index, value]. An index past what a number holds exactly is no case and no member: -1. */
function taggedIndex(r: Reader): number {
  const at = r.tagged64();
  return at >= 0n && at <= 0x7fffffffn ? Number(at) : -1;
}

function readRecord(n: Node, r: Reader): Rec {
  r.record(n.fields.length, n.name);
  const values: Value[] = new Array<Value>(n.fields.length).fill(null);
  for (const i of n.wire) {
    const f = n.fields[i]!;
    if (f.hasDefault && r.nil()) {
      values[i] = f.default;
      continue;
    }
    try {
      values[i] = read(f.type, r);
    } catch (e) {
      throw placed(e, n.name + "." + f.name);
    }
  }
  return new Rec(values);
}

export function write(n: Node, w: Writer, v: Value): void {
  while (n.kind === Kind.Nullable) {
    if (v === null) return w.nil();
    n = n.elem!;
  }
  switch (n.kind) {
    case Kind.Prim:
      return writePrim(n, w, v);
    case Kind.List:
      if (!Array.isArray(v)) throw notA(n, v);
      return writeList(n, w, v);
    case Kind.Map:
      if (!(v instanceof Entries)) throw notA(n, v);
      return writeMap(n, w, v);
    case Kind.Record:
      if (!(v instanceof Rec)) throw notA(n, v);
      return writeRecord(n, w, v);
    case Kind.Enum:
      if (!(v instanceof CaseValue)) throw notA(n, v);
      return writeEnum(n, w, v);
    default:
      if (v === null && n.nullable) return w.nil();
      if (!(v instanceof MemberValue)) throw notA(n, v);
      return writeUnion(n, w, v);
  }
}

function writePrim(n: Node, w: Writer, v: Value): void {
  switch (n.prim!) {
    case "Str":
      if (typeof v === "string") return w.str(v);
      break;
    case "Int":
      if (typeof v === "bigint") return w.int(v);
      break;
    case "Num":
      if (v instanceof Num) return w.num(v);
      break;
    case "Bool":
      if (typeof v === "boolean") return w.bool(v);
      break;
    case "Bytes":
      if (v instanceof Uint8Array) return w.bytes(v);
      break;
    case "Timestamp":
      if (v instanceof Date) return w.timestamp(v);
      break;
    case "Duration":
      if (v instanceof Millis) return w.duration(v.millis);
      break;
    case "Date":
      if (v instanceof PlainDate) return w.date(v);
      break;
    case "Time":
      if (v instanceof PlainTime) return w.time(v);
      break;
    case "Money":
      if (v instanceof Money) return w.money(v);
      break;
    default:
      if (v instanceof Json) return w.json(v);
  }
  throw notA(n, v);
}

function writeList(n: Node, w: Writer, v: Value[]): void {
  w.arrayLen(v.length);
  for (let i = 0; i < v.length; i++) {
    try {
      write(n.elem!, w, v[i]!);
    } catch (e) {
      throw placed(e, `[${i}]`);
    }
  }
}

function writeMap(n: Node, w: Writer, v: Entries): void {
  w.mapLen(v.entries.length);
  for (const e of v.entries) {
    write(n.key!, w, e.key);
    try {
      write(n.elem!, w, e.value);
    } catch (error) {
      throw placed(error, `[${String(e.key)}]`);
    }
  }
}

function writeEnum(n: Node, w: Writer, v: CaseValue): void {
  const record = caseOf(n, v);
  if (!record) return w.int(v.index);
  w.arrayLen(2);
  w.int(v.index);
  return writeRecord(record, w, v.fields!);
}

function writeUnion(n: Node, w: Writer, v: MemberValue): void {
  if (v.index < 0 || v.index >= n.members.length) throw noCase(n.name, v.index, "a member");
  w.arrayLen(2);
  w.int(v.index);
  try {
    write(n.members[v.index]!, w, v.value);
  } catch (e) {
    throw placed(e, n.name);
  }
}

function writeRecord(n: Node, w: Writer, rec: Rec): void {
  sameCount(n, rec);
  w.arrayLen(n.fields.length);
  for (const i of n.wire) {
    const f = n.fields[i]!;
    try {
      write(f.type, w, rec.fields[i]!);
    } catch (e) {
      throw placed(e, n.name + "." + f.name);
    }
  }
}
