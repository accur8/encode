// A Transcoder rewrites a message written in the msgpack form of one schema, the writer's, into the msgpack form of
// another, the reader's (../spec/README.md, section 10). The reader's generated code, or the reader's Schema, then
// reads the rewritten message as one written under the reader's own schema. As the Go library's Transcoder.
//
// new Transcoder(writer, reader) compares the two schemas once and refuses a pair it cannot rewrite, naming the type
// and the field. transcode then follows that plan for each message:
//
//   - a field is matched by name, or by an alias on either side, so fields can be added, dropped, moved and
//     renamed under an alias;
//   - a field the reader has and the writer does not is given the reader's default, or null when the field is
//     nullable;
//   - a field the writer has and the reader does not is passed over;
//   - an enum's case and a union's member are matched by name, so cases and members can be added;
//   - a part whose canonical text is the same in both schemas is copied as bytes.
//
// What the plan refuses: a field the reader needs with no default and not nullable, a field whose type changed, and
// a field that was nullable for the writer and is not for the reader. What transcode refuses, at the message: a case
// or a member the writer has and the reader does not, when the message holds one.

import { sharedMaxDepth } from "./depth.js";
import { Kind, Node, NodeField, Schema, node, outward } from "./descriptor.js";
import { Reader, Writer, noCase } from "./msgpack.js";
import { EncodeError, at, placed } from "./prims.js";
import { DefaultsRoom, MAX_OPEN_TYPES, sharedMaxSchemaText, tooManyOpen, utf8Length } from "./schema_limits.js";
import { write } from "./values.js";

const enum P {
  Copy, // the two types are one on the wire: the value is copied as bytes
  Nullable,
  List,
  Map,
  Record,
  Enum,
  Union,
}

/** One field of the reader's record: the writer's field at position `from` in the writer's msgpack form, read by
 * `plan`; or, with from -1, null, which the reader reads as the field's default or as null.
 */
interface FieldPlan {
  from: number;
  plan?: Plan;
  writerField?: NodeField;
  readerField: NodeField;
}

/** How one value of the writer's type becomes a value of the reader's type. */
interface Plan {
  kind: P;
  writer: Node;
  reader: Node;
  elem?: Plan; // Nullable's type, List's element, Map's value
  fields: FieldPlan[]; // Record, in the order of the reader's msgpack form
  writerFields: number;
  to: number[]; // Enum and Union: for each of the writer's cases or members, the reader's, or -1
  cases: (Plan | undefined)[]; // Enum: undefined for a case whose fields the reader's case does not take
  members: (Plan | undefined)[]; // Union
}

function describe(n: Node): string {
  return n.kind === Kind.Prim ? n.prim! : n.name;
}

function nullable(n: Node): boolean {
  return n.kind === Kind.Nullable || (n.kind === Kind.Union && n.nullable);
}

/** How many steps two schemas may take to compare, for each byte their text may be long. A step is a type met or a byte of a
 * name compared, and a part of the plan is PART_STEPS of them. Each pair of types is compared apart from the others, and
 * two schemas that hold themselves can have as many pairs as the one's types times the other's.
 */
const PLAN_STEPS = 64;
const PART_STEPS = 32;

/** The writer's defaults that transcode puts in the place of nils may come to DEFAULTS_BYTES bytes in a message, and
 * DEFAULTS_PER_BYTE more for each byte of the message: a nil is one byte, and a default as long as the schema's text may be.
 */
const DEFAULTS_BYTES = 1024 * 1024;
const DEFAULTS_PER_BYTE = 16;

export class Transcoder {
  private root?: Plan;
  /** @internal What the transcoder holds, in proportion: the sizes of the two schemas and of the plan. */
  size: number;

  /** The plan that rewrites messages of the writer's schema into the reader's; an EncodeError for a pair it cannot
   * rewrite. What the two schemas may take to compare goes by the maxSchemaText of MarshalContext.shared.
   */
  constructor(writer: Schema, reader: Schema);
  /** @internal maxText: a context's maxSchemaText. */
  constructor(writer: Schema, reader: Schema, maxText: number);
  constructor(writer: Schema, reader: Schema, maxText = sharedMaxSchemaText()) {
    this.size = writer.size + reader.size;
    if (writer.hashHex === reader.hashHex) return;
    const planner = new Planner(PLAN_STEPS * maxText);
    this.root = planner.plan(writer.root, reader.root);
    this.size += planner.parts * PART_STEPS;
  }

  /** One message of the writer's schema in the reader's. A message of two schemas with one hash is answered as it
   * is.
   */
  transcode(msg: Uint8Array): Uint8Array {
    return this.transcodeWithin(msg, sharedMaxDepth());
  }

  /** @internal transcode, held to a context's maxDepth. */
  transcodeWithin(msg: Uint8Array, limit: number): Uint8Array {
    if (this.root === undefined) return msg;
    const r = Reader.within(msg, limit);
    const w = new Writer(msg.length + 16);
    w.defaultsRoom = new DefaultsRoom(DEFAULTS_BYTES + DEFAULTS_PER_BYTE * msg.length, (most) => `the writer's defaults are longer than the limit of ${most} bytes in this message`);
    run(this.root, r, w);
    r.done();
    return w.toBytes();
  }
}

class Planner {
  private readonly plans = new Map<Node, Map<Node, Plan>>();
  private room: number; // the steps left
  /** The plans, and the fields, the cases and the members in them. */
  parts = 0;
  private open = 0; // the plans being made, each inside the one before
  // the records and enums open in the two types being compared, outermost first, and how many types are open there, those
  // with no name too
  private readonly openWriter: Node[] = [];
  private readonly openReader: Node[] = [];
  private comparing = 0;

  /** limit: the steps the plan may take. */
  constructor(private readonly limit: number) {
    this.room = limit;
  }

  /** Whether two types have one canonical text, each standing alone: then they are one on the wire. Neither text is made,
   * and the first difference ends the comparing, as no room for a step does.
   */
  private same(w: Node, r: Node): boolean {
    this.room--;
    if (this.room < 0 || w.kind !== r.kind) return false;
    if (this.comparing === MAX_OPEN_TYPES) throw tooManyOpen();
    this.comparing++;
    const is = this.sameKind(w, r);
    this.comparing--;
    return is;
  }

  private sameKind(w: Node, r: Node): boolean {
    switch (w.kind) {
      case Kind.Prim:
        return w.prim === r.prim;
      case Kind.List:
      case Kind.Nullable:
        return this.same(w.elem!, r.elem!);
      case Kind.Map:
        return this.same(w.key!, r.key!) && this.same(w.elem!, r.elem!);
      case Kind.Union:
        if (w.nullable !== r.nullable || w.members.length !== r.members.length) return false;
        for (let i = 0; i < w.members.length; i++) {
          if (!this.sameName(w.memberNames[i]!.toLowerCase(), r.memberNames[i]!.toLowerCase()) || !this.same(w.members[i]!, r.members[i]!)) return false;
        }
        return true;
    }
    const out = outward(this.openWriter, w);
    const other = outward(this.openReader, r);
    if (out >= 0 || other >= 0) return out === other;
    this.openWriter.push(w);
    this.openReader.push(r);
    const is = w.kind === Kind.Record ? this.sameFields(w, r) : this.sameCases(w, r);
    this.openWriter.pop();
    this.openReader.pop();
    return is;
  }

  private sameName(w: string, r: string): boolean {
    this.room -= utf8Length(w);
    return w === r;
  }

  private sameFields(w: Node, r: Node): boolean {
    if (w.wire.length !== r.wire.length) return false;
    for (let i = 0; i < w.wire.length; i++) {
      const wf = w.fields[w.wire[i]!]!;
      const rf = r.fields[r.wire[i]!]!;
      if (wf.hasDefault !== rf.hasDefault || !this.sameName(wf.lower, rf.lower) || !this.same(wf.type, rf.type)) return false;
    }
    return true;
  }

  private sameCases(w: Node, r: Node): boolean {
    if (w.caseNames.length !== r.caseNames.length) return false;
    for (let i = 0; i < w.caseNames.length; i++) {
      const wk = w.caseRecords[i];
      const rk = r.caseRecords[i];
      if ((wk === undefined) !== (rk === undefined) || !this.sameName(w.caseNames[i]!.toLowerCase(), r.caseNames[i]!.toLowerCase())) return false;
      if (wk !== undefined && !this.sameFields(wk, rk!)) return false;
    }
    return true;
  }

  /** Counts a plan of so many parts, and refuses one there is no room for. */
  private takes(n: number): void {
    this.parts += n;
    this.room -= n * PART_STEPS;
    if (this.room < 0) throw new EncodeError(`the two schemas take more than the limit of ${this.limit} steps to compare`);
  }

  plan(w: Node, r: Node): Plan {
    let byReader = this.plans.get(w);
    if (byReader === undefined) {
      byReader = new Map();
      this.plans.set(w, byReader);
    }
    const held = byReader.get(r);
    if (held !== undefined) return held;
    const is = this.same(w, r);
    this.takes(1 + w.byLower.size + r.byLower.size + w.caseNames.length + r.caseNames.length + w.members.length + r.members.length);
    // A plan is in the map before its parts are made, so a type that holds itself finds its own plan. A pair that is
    // refused ends the Planner, so a plan half made is never used.
    const p: Plan = { kind: P.Copy, writer: w, reader: r, fields: [], writerFields: 0, to: [], cases: [], members: [] };
    byReader.set(r, p);
    if (!is) {
      if (this.open === MAX_OPEN_TYPES) throw tooManyOpen();
      this.open++;
      this.fill(p, w, r);
      this.open--;
    }
    return p;
  }

  private fill(p: Plan, w: Node, r: Node): void {
    const changed = () => new EncodeError(`the writer's type is ${describe(w)} and the reader's is ${describe(r)}`);
    if (r.kind === Kind.Nullable) {
      p.kind = P.Nullable;
      // A type that is nullable for the reader and not for the writer: the writer's value as it is.
      p.elem = this.plan(w.kind === Kind.Nullable ? w.elem! : w, r.elem!);
      return;
    }
    if (w.kind === Kind.Nullable) {
      if (nullable(r)) throw changed();
      throw new EncodeError(`the writer's type is ${describe(w)}, which may be null, and the reader's is ${describe(r)}, which may not`);
    }
    if (w.kind !== r.kind) throw changed();
    switch (w.kind) {
      case Kind.List:
        p.kind = P.List;
        p.elem = this.plan(w.elem!, r.elem!);
        return;
      case Kind.Map:
        if (w.key!.prim !== r.key!.prim) throw changed();
        p.kind = P.Map;
        p.elem = this.plan(w.elem!, r.elem!);
        return;
      case Kind.Record:
        p.kind = P.Record;
        this.fillRecord(p, w, r);
        return;
      case Kind.Enum:
        p.kind = P.Enum;
        this.fillEnum(p, w, r);
        return;
      case Kind.Union:
        p.kind = P.Union;
        this.fillUnion(p, w, r);
        return;
    }
    throw changed(); // two prims of different texts are different prims
  }

  private fillRecord(p: Plan, w: Node, r: Node): void {
    // The writer's fields by each of their names, the name and the aliases, at their positions in the writer's
    // msgpack form. A record's names are distinct, so each name is one field's.
    const position = new Map<string, number>();
    w.wire.forEach((i, from) => {
      const f = w.fields[i]!;
      for (const name of [f.lower, ...f.aliases]) position.set(name, from);
    });
    // For each of the writer's positions, the reader's field that matched the field there.
    const claimed = new Map<number, NodeField>();
    p.writerFields = w.fields.length;
    for (const i of r.wire) {
      const rf = r.fields[i]!;
      // The writer's fields that share a name with rf (spec/README.md, section 12).
      const matches = [...new Set([rf.lower, ...rf.aliases].map((name) => position.get(name)).filter((x) => x !== undefined))].sort((x, y) => x - y);
      if (matches.length > 1) {
        throw new EncodeError(`${r.name}: the reader's ${rf.name} matches two of the writer's fields, ${w.fields[w.wire[matches[0]!]!]!.name} and ${w.fields[w.wire[matches[1]!]!]!.name}`);
      }
      const from = matches[0];
      if (from === undefined) {
        if (rf.hasDefault || nullable(rf.type)) {
          p.fields.push({ from: -1, readerField: rf });
          continue;
        }
        throw new EncodeError(`${r.name}: the reader needs ${rf.name}, the writer's schema has no ${rf.name}, and ${rf.name} has no default`);
      }
      const wf = w.fields[w.wire[from]!]!;
      const other = claimed.get(from);
      if (other) throw new EncodeError(`${r.name}: the writer's ${wf.name} matches two of the reader's fields, ${other.name} and ${rf.name}`);
      claimed.set(from, rf);
      p.fields.push({ from, plan: at(`${r.name}.${rf.name}`, () => this.plan(wf.type, rf.type)), writerField: wf, readerField: rf });
    }
  }

  private fillEnum(p: Plan, w: Node, r: Node): void {
    const byName = new Map(r.caseNames.map((name, i) => [name.toLowerCase(), i] as const));
    p.to = new Array<number>(w.caseNames.length).fill(-1);
    p.cases = new Array<Plan | undefined>(w.caseNames.length).fill(undefined);
    // A case's fields are not a type of their own: the plan of them is not counted as open beside the enum's.
    this.open--;
    w.caseNames.forEach((name, i) => {
      const j = byName.get(name.toLowerCase());
      if (j === undefined) return;
      p.to[i] = j;
      const rk = r.caseRecords[j];
      if (rk === undefined) return; // the reader's case has no fields: the writer's, if any, are dropped
      // A writer's case with no fields: each of the reader's fields is given its default or null.
      p.cases[i] = this.plan(w.caseRecords[i] ?? node(Kind.Record, `${w.name}.${name}`), rk);
    });
    this.open++;
  }

  private fillUnion(p: Plan, w: Node, r: Node): void {
    if (w.nullable && !r.nullable) throw new EncodeError(`the writer's type is ${describe(w)}, which may be null, and the reader's is ${describe(r)}, which may not`);
    const byName = new Map(r.memberNames.map((name, i) => [name.toLowerCase(), i] as const));
    p.to = new Array<number>(w.members.length).fill(-1);
    p.members = new Array<Plan | undefined>(w.members.length).fill(undefined);
    w.memberNames.forEach((name, i) => {
      const j = byName.get(name.toLowerCase());
      if (j === undefined) return;
      p.members[i] = at(`${r.name}.${r.memberNames[j]}`, () => this.plan(w.members[i]!, r.members[j]!));
      p.to[i] = j;
    });
  }
}

/** Reads one value of the writer's type from r and writes the reader's form of the value to w.
 *
 * run calls itself for each level of a message: where it does, the place of an error is said in a catch and not with
 * `at`, whose two calls would stand on the call stack at every level.
 */
function run(p: Plan, r: Reader, w: Writer): void {
  while (p.kind === P.Nullable) {
    if (r.nil()) return w.nil();
    p = p.elem!;
  }
  switch (p.kind) {
    case P.List:
      return runList(p, r, w);
    case P.Map:
      return runMap(p, r, w);
    case P.Record:
      return runRecord(p, r, w);
    case P.Enum:
      return runEnum(p, r, w);
    case P.Union:
      return runUnion(p, r, w);
    default:
      at(describe(p.writer), () => copy(r, w));
  }
}

/** Reads past one value and writes its bytes as they are. */
function copy(r: Reader, w: Writer): void {
  const start = r.i;
  r.skip();
  w.raw(r.b.subarray(start, r.i));
}

function runList(p: Plan, r: Reader, w: Writer): void {
  const count = at(describe(p.writer), () => r.arrayLen());
  w.arrayLen(count);
  for (let k = 0; k < count; k++) {
    try {
      run(p.elem!, r, w);
    } catch (e) {
      throw placed(e, `[${k}]`);
    }
  }
}

function runMap(p: Plan, r: Reader, w: Writer): void {
  const count = at(describe(p.writer), () => r.mapLen());
  w.mapLen(count);
  for (let k = 0; k < count; k++) {
    copy(r, w);
    try {
      run(p.elem!, r, w);
    } catch (e) {
      throw placed(e, `[${k}]`);
    }
  }
}

function runRecord(p: Plan, r: Reader, w: Writer): void {
  r.record(p.writerFields, p.writer.name);
  const depth = r.depth();
  const starts = fieldStarts(p, r);
  w.arrayLen(p.fields.length);
  for (const f of p.fields) {
    if (f.from < 0) {
      w.nil();
      continue;
    }
    try {
      run(f.plan!, fieldReader(f, r, starts[f.from]!, depth, w), w);
    } catch (e) {
      throw placed(e, `${p.reader.name}.${f.readerField.name}`);
    }
  }
}

/** Where each of the writer's fields starts, which r reads past: the reader's order is not the writer's. */
function fieldStarts(p: Plan, r: Reader): number[] {
  const starts: number[] = [];
  for (let k = 0; k < p.writerFields; k++) {
    starts.push(r.i);
    at(`${p.writer.name}.${p.writer.fields[p.writer.wire[k]!]!.name}`, () => r.skip());
  }
  return starts;
}

/** A reader of its own at a field's place, as deep as the field is: r has read past the whole record. */
function fieldReader(f: FieldPlan, r: Reader, start: number, depth: number, w: Writer): Reader {
  const field = r.inner(r.b, start, depth);
  if (!f.writerField!.hasDefault || !field.nil()) return field;
  // A nil for a field with a default is the writer's default (spec/README.md, section 3), which may not be the
  // reader's: the writer's default, in the writer's form, is rewritten in its place.
  const d = new Writer();
  write(f.writerField!.type, d, f.writerField!.default);
  w.defaultsRoom!.take(d.length);
  return r.inner(d.toBytes(), 0, depth);
}

function runEnum(p: Plan, r: Reader, w: Writer): void {
  const wn = p.writer;
  const tagged = r.isArray();
  const i = at(wn.name, () => (tagged ? r.tagged() : r.int()));
  if (i < 0 || i >= wn.caseNames.length || (wn.caseRecords[i] !== undefined) !== tagged) {
    throw noCase(wn.name, i, tagged ? "a case with fields" : "a case without fields");
  }
  const j = p.to[i]!;
  if (j < 0) throw new EncodeError(`${wn.name}: the writer's case ${wn.caseNames[i]} is not a case of the reader's ${p.reader.name}`);
  if (p.reader.caseRecords[j] === undefined) {
    if (tagged) at(`${wn.name}.${wn.caseNames[i]}`, () => r.skip());
    w.int(j);
    return;
  }
  w.arrayLen(2);
  w.int(j);
  // A writer's case with no fields: an empty record stands for them, which is not the message's and is no level of it.
  run(p.cases[i]!, tagged ? r : new Reader(new Uint8Array([0x90])), w);
}

function runUnion(p: Plan, r: Reader, w: Writer): void {
  const wn = p.writer;
  if (wn.nullable && r.nil()) {
    w.nil();
    return;
  }
  const i = at(wn.name, () => r.tagged());
  if (i < 0 || i >= wn.members.length) throw noCase(wn.name, i, "a member");
  const j = p.to[i]!;
  if (j < 0) throw new EncodeError(`${wn.name}: the writer's member ${wn.memberNames[i]} is not a member of the reader's ${p.reader.name}`);
  w.arrayLen(2);
  w.int(j);
  try {
    run(p.members[i]!, r, w);
  } catch (e) {
    throw placed(e, wn.name);
  }
}
