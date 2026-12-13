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
import { EncodeError, Json, Money, Num, PlainDate, PlainTime, at } from "./prims.js";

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

export function readJson(n: Node, r: JsonReader): Value {
  switch (n.kind) {
    case Kind.Prim:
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
    case Kind.Nullable:
      return r.nul() ? null : readJson(n.elem!, r);
    case Kind.List: {
      r.arrayOpen();
      const list: Value[] = [];
      while (r.arrayMore(list.length === 0)) {
        const i = list.length;
        list.push(at(`[${i}]`, () => readJson(n.elem!, r)));
      }
      return list;
    }
    case Kind.Map: {
      r.mapOpen();
      const entries: { key: Value; value: Value }[] = [];
      while (r.mapMore(entries.length === 0)) {
        const key = readJson(n.key!, r);
        r.pairValue();
        const value = at(`[${String(key)}]`, () => readJson(n.elem!, r));
        r.pairEnd();
        entries.push({ key, value });
      }
      return new Entries(entries);
    }
    case Kind.Record:
      return readJsonRecord(n, r, false);
    case Kind.Enum: {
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
    default: {
      if (n.nullable && r.nul()) return null;
      const i = r.tag(n.memberNames, n.name);
      const v = at(n.name, () => readJson(n.members[i]!, r));
      r.tagEnd();
      return new MemberValue(i, v);
    }
  }
}

/** Reads an object as the record's fields. caseFields: the object is an enum's case, whose member "case" is not
 * a field.
 */
function readJsonRecord(n: Node, r: JsonReader, caseFields: boolean): Rec {
  at(n.name, () => r.objectOpen());
  const count = n.fields.length;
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
    values[i] = at(n.name + "." + f.name, () => readJson(f.type, r));
  }
  for (let i = 0; i < count; i++) {
    if (seen[i]) continue;
    const f = n.fields[i]!;
    if (f.hasDefault) values[i] = f.default;
    else if (!(f.type.kind === Kind.Nullable || (f.type.kind === Kind.Union && f.type.nullable))) throw new EncodeError(`${n.name}.${f.name}: the field is missing and has no default`);
  }
  return new Rec(values);
}

export function writeJson(n: Node, w: JsonWriter, v: Value): void {
  switch (n.kind) {
    case Kind.Prim:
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
    case Kind.Nullable:
      return v === null ? w.nul() : writeJson(n.elem!, w, v);
    case Kind.List:
      if (!Array.isArray(v)) throw notA(n, v);
      w.raw("[");
      v.forEach((x, i) => {
        if (i > 0) w.raw(",");
        at(`[${i}]`, () => writeJson(n.elem!, w, x));
      });
      return w.raw("]");
    case Kind.Map:
      if (!(v instanceof Entries)) throw notA(n, v);
      w.raw("[");
      v.entries.forEach((e, i) => {
        w.raw(i > 0 ? ",[" : "[");
        writeJson(n.key!, w, e.key);
        w.raw(",");
        at(`[${String(e.key)}]`, () => writeJson(n.elem!, w, e.value));
        w.raw("]");
      });
      return w.raw("]");
    case Kind.Record:
      if (!(v instanceof Rec)) throw notA(n, v);
      w.raw("{");
      return writeJsonFields(n, w, v, true);
    case Kind.Enum: {
      if (!(v instanceof CaseValue)) throw notA(n, v);
      const record = caseOf(n, v);
      if (!record) return w.str(n.caseNames[v.index]!);
      w.caseOpen(n.caseNames[v.index]!);
      return writeJsonFields(record, w, v.fields!, false);
    }
    default:
      if (v === null && n.nullable) return w.nul();
      if (!(v instanceof MemberValue)) throw notA(n, v);
      if (v.index < 0 || v.index >= n.members.length) throw noCase(n.name, v.index, "a member");
      w.tag(n.memberNames[v.index]!);
      at(n.name, () => writeJson(n.members[v.index]!, w, v.value));
      return w.raw("}");
  }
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
  n.fields.forEach((f, i) => {
    w.field(first && i === 0, f.member);
    at(n.name + "." + f.name, () => writeJson(f.type, w, rec.fields[i]!));
  });
  w.raw("}");
}

// --- msgpack ---

export function read(n: Node, r: Reader): Value {
  switch (n.kind) {
    case Kind.Prim:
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
    case Kind.Nullable:
      return r.nil() ? null : read(n.elem!, r);
    case Kind.List: {
      const count = r.arrayLen();
      const list: Value[] = [];
      for (let i = 0; i < count; i++) list.push(at(`[${i}]`, () => read(n.elem!, r)));
      return list;
    }
    case Kind.Map: {
      const count = r.mapLen();
      const entries: { key: Value; value: Value }[] = [];
      for (let i = 0; i < count; i++) {
        const key = read(n.key!, r);
        entries.push({ key, value: at(`[${String(key)}]`, () => read(n.elem!, r)) });
      }
      return new Entries(entries);
    }
    case Kind.Record:
      return readRecord(n, r);
    case Kind.Enum: {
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
    default: {
      if (n.nullable && r.nil()) return null;
      const i = at(n.name, () => taggedIndex(r));
      if (i < 0 || i >= n.members.length) throw noCase(n.name, i, "a member");
      return new MemberValue(i, at(n.name, () => read(n.members[i]!, r)));
    }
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
    values[i] = f.hasDefault && r.nil() ? f.default : at(n.name + "." + f.name, () => read(f.type, r));
  }
  return new Rec(values);
}

export function write(n: Node, w: Writer, v: Value): void {
  switch (n.kind) {
    case Kind.Prim:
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
    case Kind.Nullable:
      return v === null ? w.nil() : write(n.elem!, w, v);
    case Kind.List:
      if (!Array.isArray(v)) throw notA(n, v);
      w.arrayLen(v.length);
      v.forEach((x, i) => at(`[${i}]`, () => write(n.elem!, w, x)));
      return;
    case Kind.Map:
      if (!(v instanceof Entries)) throw notA(n, v);
      w.mapLen(v.entries.length);
      for (const e of v.entries) {
        write(n.key!, w, e.key);
        at(`[${String(e.key)}]`, () => write(n.elem!, w, e.value));
      }
      return;
    case Kind.Record:
      if (!(v instanceof Rec)) throw notA(n, v);
      return writeRecord(n, w, v);
    case Kind.Enum: {
      if (!(v instanceof CaseValue)) throw notA(n, v);
      const record = caseOf(n, v);
      if (!record) return w.int(v.index);
      w.arrayLen(2);
      w.int(v.index);
      return writeRecord(record, w, v.fields!);
    }
    default:
      if (v === null && n.nullable) return w.nil();
      if (!(v instanceof MemberValue)) throw notA(n, v);
      if (v.index < 0 || v.index >= n.members.length) throw noCase(n.name, v.index, "a member");
      w.arrayLen(2);
      w.int(v.index);
      return at(n.name, () => write(n.members[v.index]!, w, v.value));
  }
}

function writeRecord(n: Node, w: Writer, rec: Rec): void {
  sameCount(n, rec);
  w.arrayLen(n.fields.length);
  for (const i of n.wire) {
    const f = n.fields[i]!;
    at(n.name + "." + f.name, () => write(f.type, w, rec.fields[i]!));
  }
}
