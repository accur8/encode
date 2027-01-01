// A Descriptor says all of a type (spec/README.md, section 8): what the canonical text says, and the three
// things the JSON form needs that the canonical text does not hold: a field's name as the model writes the
// name, the name of each member of a union, and the value of each default.
//
// A Descriptor is data. compile makes the Schema that reads and writes values of the type.

import { sharedMaxDepth } from "./depth.js";
import { JsonReader, JsonWriter, member } from "./json.js";
import { Reader, Writer } from "./msgpack.js";
import { EncodeError, Json, at, placed } from "./prims.js";
import { DefaultsRoom, MAX_DESCRIPTOR_DEPTH, MAX_OPEN_TYPES, MAX_TYPE_NAME, isName, isTypeName, nameRule, sharedMaxSchemaText, tooManyOpen, typeNameRule, utf8Length } from "./schema_limits.js";
import { sha256Hex } from "./sha256.js";
import { Value, read, readJson, write, writeJson } from "./values.js";

/** types: the records, the enums and the types over a carrier, each declared once. root: the type the
 * Descriptor describes.
 */
export interface Descriptor {
  types: Declared[];
  root: Type;
}

/** One type of a Descriptor's types, named where the type is used. */
export interface Declared {
  name: string;
  is: Shape;
}

/** What a Declared is. Over: a type of the model's own over a carrier, as an opaque type or a named union is. */
export type Shape = { kind: "Record"; fields: Field[] } | { kind: "Enum"; cases: Case[] } | { kind: "Over"; carrier: Type };

export type Scalar = "Str" | "Int" | "Num" | "Bool" | "Bytes" | "Timestamp" | "Duration" | "Json" | "Date" | "Time" | "Money";

/** A type where a type is used. */
export type Type =
  | { kind: Scalar | "Null" }
  | { kind: "List"; of: Type }
  | { kind: "Map"; key: Type; value: Type }
  | { kind: "Union"; members: Type[] }
  | { kind: "Named"; name: string };

/** A type's name in a descriptor. The first eleven in lower case are the type's canonical text. */
export const typeWords: readonly string[] = ["Str", "Int", "Num", "Bool", "Bytes", "Timestamp", "Duration", "Json", "Date", "Time", "Money", "Null", "List", "Map", "Union", "Named"];

/** A field of a record or of an enum's case. default: the default's value in the JSON form of the field's type;
 * absent for a field that has none.
 */
export interface Field {
  name: string;
  type: Type;
  default?: Json;
  /** The names the field had before a rename (spec/README.md, section 12); not in the canonical text. */
  aliases?: string[];
}

/** A case of an enum. fields: absent for a case that has no fields. */
export interface Case {
  name: string;
  fields?: Field[];
}

export const enum Kind {
  Prim,
  List,
  Map,
  Record,
  Enum,
  Union,
  /** T?: one type, or null. */
  Nullable,
}

/** One type of a compiled Schema. */
export interface Node {
  kind: Kind;
  /** What an error calls the type: the declared name, or the type's words. */
  name: string;
  /** Prim. */
  prim?: Scalar;
  /** List: the element. Map: the value. Nullable: the type. */
  elem?: Node;
  /** Map. */
  key?: Node;
  /** Record. fields are in the order the model declares them, which is the order a JSON writer writes; wire
   * holds the fields' indexes in the order of the msgpack form.
   */
  fields: NodeField[];
  wire: number[];
  byLower: Map<string, number>;
  fieldList: string;
  /** Enum. cases are in the order of the msgpack form's indexes; a case's record is undefined for a case with
   * no fields.
   */
  caseNames: string[];
  caseRecords: (Node | undefined)[];
  anyFields: boolean;
  /** Union. members are the members that are not null, in the order of the msgpack form's indexes. */
  members: Node[];
  memberNames: string[];
  nullable: boolean;
}

export interface NodeField {
  name: string;
  lower: string;
  /** The field's aliases in lower case. */
  aliases: string[];
  /** The name as JSON, and the colon. */
  member: string;
  type: Node;
  hasDefault: boolean;
  default: Value;
  /** What the default takes of the room for the schema's defaults (compileWithin). */
  defaultSize: number;
  /** How many levels deep the default nests, each record in it filled. */
  defaultDepth: number;
}

export function node(kind: Kind, name: string): Node {
  return { kind, name, fields: [], wire: [], byLower: new Map(), fieldList: "", caseNames: [], caseRecords: [], anyFields: false, members: [], memberNames: [], nullable: false };
}

const utf8 = new TextEncoder();
const fromUtf8 = new TextDecoder();

/** Schema reads and writes the values of one type with no generated code: the type's Descriptor, compiled. */
export class Schema {
  /** The type's schema hash: the SHA-256 of the canonical text, as 64 hex digits. */
  readonly hashHex: string;

  /** canonicalText: the type's canonical text (spec/README.md, section 2). */
  /** @internal root: the compiled type, which a transcoder plans by. */
  /** @internal size: the bytes the schema is made from, its canonical text and its descriptor in JSON; what it takes to
   * hold is in proportion.
   */
  constructor(readonly root: Node, readonly canonicalText: string, readonly size = canonicalText.length) {
    this.hashHex = sha256Hex(utf8.encode(canonicalText));
  }

  /** One value from JSON text. passUnknown: a name a record does not have is read past, where otherwise the
   * name is refused.
   */
  decodeJson(text: string | Uint8Array, passUnknown = false): Value {
    return this.decodeJsonWithin(text, passUnknown, sharedMaxDepth());
  }

  /** @internal decodeJson, held to a limit of its own. */
  decodeJsonWithin(text: string | Uint8Array, passUnknown: boolean, limit: number): Value {
    const r = JsonReader.within(typeof text === "string" ? text : fromUtf8.decode(text), passUnknown, limit);
    const v = readJson(this.root, r);
    r.done();
    return v;
  }

  /** The value in the JSON form. */
  encodeJson(v: Value): string {
    const w = new JsonWriter();
    writeJson(this.root, w, v);
    return w.toString();
  }

  /** One value from the msgpack form. */
  decode(b: Uint8Array): Value {
    return this.decodeWithin(b, sharedMaxDepth());
  }

  /** @internal decode, held to a limit of its own. */
  decodeWithin(b: Uint8Array, limit: number): Value {
    const r = Reader.within(b, limit);
    const v = read(this.root, r);
    r.done();
    return v;
  }

  /** The value in the msgpack form. */
  encode(v: Value): Uint8Array {
    const w = new Writer();
    write(this.root, w, v);
    return w.toBytes();
  }
}

/** Checks a Descriptor and makes the Schema of the Descriptor's root. The schema is held to the maxSchemaText of
 * MarshalContext.shared.
 */
export function compile(d: Descriptor): Schema {
  return compileWithin(d, sharedMaxSchemaText(), 0);
}

/** @internal compile, held to a limit of its own. descriptorBytes: the length of the descriptor in JSON, 0 when it was not
 * read from there.
 */
export function compileWithin(d: Descriptor, maxText: number, descriptorBytes: number): Schema {
  const declared = new Map<string, Declared>();
  const nodes = new Map<string, Node>();
  // the types over a carrier being resolved, to refuse one that is over itself
  const resolving = new Set<string>();
  // how many types are being compiled, each inside the one before
  let open = 0;
  const defaults: { field: NodeField; text: Json; path: string }[] = [];

  for (const t of d.types) {
    if (!t.name) throw new EncodeError("the descriptor declares a type with no name");
    const bytes = utf8Length(t.name);
    if (bytes > MAX_TYPE_NAME) throw new EncodeError(`the descriptor declares a type with a name of ${bytes} bytes, and the limit is ${MAX_TYPE_NAME}`);
    if (!isTypeName(t.name)) throw new EncodeError(`the descriptor declares a type named "${t.name}", which is not a name: ${typeNameRule}`);
    const lower = t.name.toLowerCase();
    const other = declared.get(lower);
    if (other) throw new EncodeError(`the descriptor declares ${other.name} and ${t.name}, which are one name`);
    if (typeWords.some((w) => w.toLowerCase() === lower)) throw new EncodeError(`the descriptor declares ${t.name}, which is a type's own word`);
    declared.set(lower, t);
  }

  /** The node of a type where the type is used. */
  function compileType(t: Type): Node {
    if (open === MAX_OPEN_TYPES) throw tooManyOpen();
    open++;
    const n = compileKind(t);
    open--;
    return n;
  }

  function compileKind(t: Type): Node {
    if (!t) throw new EncodeError("a type is missing");
    switch (t.kind) {
      case "Null":
        throw new EncodeError("Null is a type only as a member of a union");
      case "List": {
        const list = t as { of: Type };
        if (!list.of) throw new EncodeError("a List with no type of element");
        const elem = compileType(list.of);
        const n = node(Kind.List, `[${elem.name}]`);
        n.elem = elem;
        return n;
      }
      case "Map": {
        const map = t as { key: Type; value: Type };
        if (!map.key || !map.value) throw new EncodeError("a Map with no type of key or of value");
        const key = compileType(map.key);
        if (key.kind !== Kind.Prim || (key.prim !== "Str" && key.prim !== "Int")) throw new EncodeError(`a Map's key is Str or Int, not ${key.name}`);
        const value = compileType(map.value);
        const n = node(Kind.Map, `Map[${key.name}, ${value.name}]`);
        n.key = key;
        n.elem = value;
        return n;
      }
      case "Union":
        return compileUnion((t as { members: Type[] }).members);
      case "Named":
        return named((t as { name: string }).name);
      default: {
        if (!typeWords.includes(t.kind)) throw new EncodeError(`${String(t.kind)} is not a kind of type`);
        const n = node(Kind.Prim, t.kind);
        n.prim = t.kind;
        return n;
      }
    }
  }

  function compileUnion(declaredMembers: Type[]): Node {
    const members: { name: string; node: Node }[] = [];
    let nullable = false;
    let unnamed = "";
    const seen = new Map<string, string>();
    for (const m of declaredMembers ?? []) {
      if (!m) throw new EncodeError("a type is missing");
      if (m.kind === "Null") {
        if (nullable) throw new EncodeError("a union with Null twice");
        nullable = true;
        continue;
      }
      let name: string;
      if (m.kind === "Union") throw new EncodeError("a union is a member of a union only through a declared type");
      // No name: good as the one type of T?, and refused below among other members.
      else if (m.kind === "List" || m.kind === "Map") name = "";
      else if (m.kind === "Named") {
        const written = (m as { name: string }).name;
        name = declared.get(written.toLowerCase())?.name ?? written;
      } else name = m.kind;
      const n = compileType(m);
      if (n.kind === Kind.Union || n.kind === Kind.Nullable) throw new EncodeError(`the member ${name} of a union is itself a union`);
      if (name === "") unnamed = n.name;
      const lower = name.toLowerCase();
      const other = seen.get(lower);
      if (other !== undefined) throw new EncodeError(`a union with the members ${other} and ${name}, which are one name`);
      seen.set(lower, name);
      members.push({ name, node: n });
    }
    if (members.length === 0) throw new EncodeError("a union with no member that is not Null");
    if (members.length === 1) {
      if (!nullable) throw new EncodeError(`a union of the one member ${members[0]!.name}`);
      const n = node(Kind.Nullable, members[0]!.node.name + "?");
      n.elem = members[0]!.node;
      return n;
    }
    if (unnamed !== "") throw new EncodeError(`${unnamed} is a member of a union only through a declared type, which gives the member a name`);
    members.sort((x, y) => compareNames(x.name, y.name));
    const u = node(Kind.Union, members.map((m) => m.name).join(" | "));
    u.nullable = nullable;
    u.members = members.map((m) => m.node);
    u.memberNames = members.map((m) => m.name);
    return u;
  }

  function named(name: string): Node {
    const lower = name.toLowerCase();
    const known = nodes.get(lower);
    if (known) return known;
    const decl = declared.get(lower);
    if (!decl) throw new EncodeError(`the descriptor names the type ${name} and does not declare it`);
    const is = decl.is;
    if (is.kind === "Over") {
      if (resolving.has(lower)) throw new EncodeError(`the type ${decl.name} is over itself`);
      resolving.add(lower);
      let n: Node;
      try {
        n = at(decl.name, () => compileType(is.carrier));
      } finally {
        resolving.delete(lower);
      }
      // A union the model names is called by the name.
      if (n.kind === Kind.Union || n.kind === Kind.Nullable) n = { ...n, name: decl.name };
      nodes.set(lower, n);
      return n;
    }
    if (is.kind === "Record") {
      const n = node(Kind.Record, decl.name);
      nodes.set(lower, n);
      fields(n, is.fields);
      return n;
    }
    if (is.kind !== "Enum") throw new EncodeError(`${decl.name}: ${String((is as { kind: unknown }).kind)} is not a kind of declared type`);
    const n = node(Kind.Enum, decl.name);
    nodes.set(lower, n);
    if (!is.cases || is.cases.length === 0) throw new EncodeError(`${decl.name}: an enum with no case`);
    const seen = new Set<string>();
    const built = is.cases.map((k) => {
      if (!k.name || seen.has(k.name.toLowerCase())) throw new EncodeError(`${decl.name}: the case "${k.name}" is declared twice, or has no name`);
      if (!isName(k.name)) throw new EncodeError(`${decl.name}: the case "${k.name}" is not a name: ${nameRule}`);
      seen.add(k.name.toLowerCase());
      let record: Node | undefined;
      if (k.fields) {
        if (k.fields.length === 0) throw new EncodeError(`${decl.name}.${k.name}: a case that has fields has one field at the least`);
        record = node(Kind.Record, decl.name + "." + k.name);
        fields(record, k.fields);
        n.anyFields = true;
      }
      return { name: k.name, record };
    });
    built.sort((x, y) => compareNames(x.name, y.name));
    n.caseNames = built.map((k) => k.name);
    n.caseRecords = built.map((k) => k.record);
    return n;
  }

  function fields(n: Node, declaredFields: Field[]): void {
    declaredFields.forEach((f, i) => {
      const lower = (f.name ?? "").toLowerCase();
      if (!f.name || n.byLower.has(lower)) throw new EncodeError(`${n.name}: the field "${f.name}" is declared twice, or has no name`);
      if (!isName(f.name)) throw new EncodeError(`${n.name}: the field "${f.name}" is not a name: ${nameRule}`);
      if (lower === "case") throw new EncodeError(`${n.name}: case is not a field's name`);
      const type = at(n.name + "." + f.name, () => compileType(f.type));
      n.byLower.set(lower, i);
      const nf: NodeField = { name: f.name, lower, aliases: [], member: member(f.name), type, hasDefault: f.default !== undefined, default: null, defaultSize: 0, defaultDepth: 0 };
      n.fields.push(nf);
      if (f.default !== undefined) defaults.push({ field: nf, text: f.default, path: n.name + "." + f.name });
    });
    // Every name is in byLower before the aliases, so an alias that is a later field's name is refused too.
    declaredFields.forEach((f, i) => {
      for (const a of f.aliases ?? []) {
        const lower = a.toLowerCase();
        if (lower === "case") throw new EncodeError(`${n.name}: case is not a field's alias`);
        if (!a || n.byLower.has(lower)) throw new EncodeError(`${n.name}: the field ${f.name}'s alias "${a}" is already a name of a field of ${n.name}, or is empty`);
        n.byLower.set(lower, i);
        n.fields[i]!.aliases.push(lower);
      }
    });
    n.wire = declaredFields.map((_, i) => i).sort((x, y) => compareNames(n.fields[x]!.lower, n.fields[y]!.lower));
    n.fieldList = declaredFields.map((f) => f.name).join(", ");
  }

  const root = compileType(d.root);
  // A default is read by the field's own type, which is whole only now. A default's size is the length of its text, one for
  // each field of each record in it, and the size of each default that fills a field of those records: a default that fills
  // another is held once and written each time, so the sizes can double from one default to the next.
  const room = new DefaultsRoom(maxText, (limit) => `the schema's defaults are longer than the limit of ${limit}, each record in them filled`);
  for (const p of defaults) {
    const before = room.used;
    room.deepest = 0;
    try {
      room.take(utf8Length(p.text.text));
      const r = JsonReader.within(p.text.text, false, MAX_DESCRIPTOR_DEPTH);
      r.room = room;
      p.field.default = readJson(p.field.type, r);
      r.done();
    } catch (e) {
      if (room.passed) throw room.error().at(p.path);
      throw room.tooDeep ? room.tooDeepError().at(p.path) : placed(e, `${p.path}: the default ${p.text.text}`);
    }
    p.field.defaultSize = room.used - before;
    p.field.defaultDepth = room.deepest;
  }
  const w = new TextWriter(maxText);
  at(root.name, () => w.write(root));
  return new Schema(root, w.text, w.length + descriptorBytes);
}

/** The order of two names: by their lower case, char by char. */
function compareNames(x: string, y: string): number {
  const a = x.toLowerCase();
  const b = y.toLowerCase();
  return a < b ? -1 : a > b ? 1 : 0;
}

/** @internal Writes the canonical text of a type. A type is written out at each place it is used, so the text can double with
 * each type of a descriptor: nothing is written past the limit, and the first byte that would be ends the writing.
 */
export class TextWriter {
  text = "";
  /** The bytes written. */
  length = 0;
  // the records and enums being written, outermost first, and how many types are open, those with no name too
  private readonly named: Node[] = [];
  private open = 0;

  constructor(private readonly limit: number) {}

  private put(s: string): void {
    const n = utf8Length(s);
    if (n > this.limit - this.length) throw new EncodeError(`the canonical text is longer than the limit of ${this.limit} bytes`);
    this.text += s;
    this.length += n;
  }

  write(n: Node): void {
    if (this.open === MAX_OPEN_TYPES) throw tooManyOpen();
    this.open++;
    switch (n.kind) {
      case Kind.Prim:
        this.put(n.prim!.toLowerCase());
        break;
      case Kind.List:
        this.put("[");
        this.write(n.elem!);
        this.put("]");
        break;
      case Kind.Map:
        this.put("map[");
        this.write(n.key!);
        this.put(",");
        this.write(n.elem!);
        this.put("]");
        break;
      case Kind.Nullable:
        this.write(n.elem!);
        this.put("|null");
        break;
      case Kind.Union:
        this.members(n);
        break;
      default: {
        const out = outward(this.named, n);
        if (out >= 0) {
          this.put("^" + out);
          break;
        }
        this.named.push(n);
        if (n.kind === Kind.Record) {
          this.put("record{");
          this.fields(n);
        } else {
          this.put("enum{");
          this.cases(n);
        }
        this.put("}");
        this.named.pop();
      }
    }
    this.open--;
  }

  private members(n: Node): void {
    for (let i = 0; i < n.members.length; i++) {
      if (i > 0) this.put("|");
      const m = n.members[i]!;
      const name = n.memberNames[i]!.toLowerCase();
      // A type over Str is a member by the type's own name.
      if (m.kind !== Kind.Prim || name !== m.prim!.toLowerCase()) {
        this.put(name);
        this.put("=");
      }
      this.write(m);
    }
    if (n.nullable) this.put("|null");
  }

  private cases(n: Node): void {
    for (let i = 0; i < n.caseNames.length; i++) {
      if (i > 0) this.put(",");
      this.put(n.caseNames[i]!.toLowerCase());
      const record = n.caseRecords[i];
      if (record === undefined) continue;
      this.put("(");
      // A case's fields are not a record of their own in the text: ^n counts the enum.
      this.fields(record);
      this.put(")");
    }
  }

  private fields(n: Node): void {
    for (let at = 0; at < n.wire.length; at++) {
      const f = n.fields[n.wire[at]!]!;
      if (at > 0) this.put(",");
      this.put(f.lower);
      if (f.hasDefault) this.put("?");
      this.put(":");
      this.write(f.type);
    }
  }
}

/** How many of the open records and enums, outermost first, are inside n, which is the n of ^n; -1 when n is not open. */
export function outward(open: Node[], n: Node): number {
  const at = open.lastIndexOf(n);
  return at < 0 ? -1 : open.length - 1 - at;
}
