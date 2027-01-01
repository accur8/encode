// A Descriptor is itself a message (spec/README.md, section 8): a value of the type Descriptor, which
// descriptorOfDescriptor describes. A Descriptor is read and written by that type's Schema, in the JSON form and
// in the msgpack form, as any message is.

import { Case, Declared, Descriptor, Field, Scalar, Schema, Shape, Type, compileWithin, typeWords } from "./descriptor.js";
import { EncodeError, Json } from "./prims.js";
import { DEFAULT_MAX_SCHEMA_TEXT, MAX_DESCRIPTOR_DEPTH } from "./schema_limits.js";
import { CaseValue, Rec, Value } from "./values.js";

const named = (name: string): Type => ({ kind: "Named", name });
const listOf = (of: Type): Type => ({ kind: "List", of });
const nullable = (t: Type): Type => ({ kind: "Union", members: [t, { kind: "Null" }] });
const str: Type = { kind: "Str" };

/** The Descriptor of the type Descriptor. */
export const descriptorOfDescriptor: Descriptor = {
  root: named("Descriptor"),
  types: [
    { name: "Descriptor", is: { kind: "Record", fields: [{ name: "types", type: listOf(named("Declared")) }, { name: "root", type: named("Type") }] } },
    { name: "Declared", is: { kind: "Record", fields: [{ name: "name", type: str }, { name: "is", type: named("Shape") }] } },
    {
      name: "Shape",
      is: {
        kind: "Enum",
        cases: [
          { name: "Record", fields: [{ name: "fields", type: listOf(named("Field")) }] },
          { name: "Enum", fields: [{ name: "cases", type: listOf(named("Case")) }] },
          { name: "Over", fields: [{ name: "carrier", type: named("Type") }] },
        ],
      },
    },
    {
      name: "Type",
      is: {
        kind: "Enum",
        cases: [
          ...typeWords.slice(0, typeWords.indexOf("List")).map((name): Case => ({ name })),
          { name: "List", fields: [{ name: "of", type: named("Type") }] },
          { name: "Map", fields: [{ name: "key", type: named("Type") }, { name: "value", type: named("Type") }] },
          { name: "Union", fields: [{ name: "members", type: listOf(named("Type")) }] },
          { name: "Named", fields: [{ name: "name", type: str }] },
        ],
      },
    },
    { name: "Field", is: { kind: "Record", fields: [{ name: "name", type: str }, { name: "type", type: named("Type") }, { name: "default", type: nullable(named("Default")) }, { name: "aliases", type: nullable(listOf(str)) }] } },
    { name: "Default", is: { kind: "Record", fields: [{ name: "value", type: { kind: "Json" } }] } },
    { name: "Case", is: { kind: "Record", fields: [{ name: "name", type: str }, { name: "fields", type: nullable(listOf(named("Field"))) }] } },
  ],
};

let compiled: Schema | undefined;

/** The Schema of the type Descriptor. */
export function descriptorSchema(): Schema {
  // Under the default and not the shared context's setting: a program that sets a low one still reads descriptors.
  return (compiled ??= compileWithin(descriptorOfDescriptor, DEFAULT_MAX_SCHEMA_TEXT, 0));
}

// The enums Shape and Type of the type Descriptor, each case's index by the case's name. The indexes are the
// msgpack form's: the cases in the order of their names in lower case.
const byLower = (x: string, y: string): number => (x.toLowerCase() < y.toLowerCase() ? -1 : 1);
const shapeCases = ["Record", "Enum", "Over"].sort(byLower);
const typeCases = [...typeWords].sort(byLower);

function fieldsOf(v: Value): Field[] {
  return (v as Value[]).map((x) => {
    const f = (x as Rec).fields;
    const field: Field = { name: f[0] as string, type: typeOf(f[1]!) };
    if (f[2] !== null) field.default = (f[2] as Rec).fields[0] as Json;
    if (f[3] !== null && (f[3] as Value[]).length > 0) field.aliases = [...(f[3] as string[])];
    return field;
  });
}

function typeOf(v: Value): Type {
  const c = v as CaseValue;
  const word = typeCases[c.index]!;
  const held = (i: number): Value => c.fields!.fields[i]!;
  switch (word) {
    case "List":
      return { kind: "List", of: typeOf(held(0)) };
    case "Map":
      return { kind: "Map", key: typeOf(held(0)), value: typeOf(held(1)) };
    case "Union":
      return { kind: "Union", members: (held(0) as Value[]).map(typeOf) };
    case "Named":
      return { kind: "Named", name: held(0) as string };
    default:
      return { kind: word as Scalar | "Null" };
  }
}

/** The Descriptor a value of the type Descriptor holds. */
function descriptorOf(v: Value): Descriptor {
  const rec = (v as Rec).fields;
  const types = (rec[0] as Value[]).map((x): Declared => {
    const t = (x as Rec).fields;
    const shape = t[1] as CaseValue;
    const held = shape.fields!.fields[0]!;
    const word = shapeCases[shape.index]!;
    let is: Shape;
    if (word === "Record") is = { kind: "Record", fields: fieldsOf(held) };
    else if (word === "Over") is = { kind: "Over", carrier: typeOf(held) };
    else
      is = {
        kind: "Enum",
        cases: (held as Value[]).map((c): Case => {
          const k = (c as Rec).fields;
          return k[1] === null ? { name: k[0] as string } : { name: k[0] as string, fields: fieldsOf(k[1]!) };
        }),
      };
    return { name: t[0] as string, is };
  });
  return { types, root: typeOf(rec[1]!) };
}

function valueOfFields(fields: Field[]): Value {
  return fields.map((f) => new Rec([f.name, valueOfType(f.type), f.default === undefined ? null : new Rec([f.default]), f.aliases?.length ? [...f.aliases] : null]));
}

function valueOfType(t: Type): Value {
  if (!t) throw new EncodeError("a type is missing");
  const index = typeCases.indexOf(t.kind);
  if (index < 0) throw new EncodeError(`${String(t.kind)} is not a kind of type`);
  switch (t.kind) {
    case "List":
      return new CaseValue(index, new Rec([valueOfType((t as { of: Type }).of)]));
    case "Map":
      return new CaseValue(index, new Rec([valueOfType((t as { key: Type }).key), valueOfType((t as { value: Type }).value)]));
    case "Union":
      return new CaseValue(index, new Rec([(t as { members: Type[] }).members.map(valueOfType)]));
    case "Named":
      return new CaseValue(index, new Rec([(t as { name: string }).name]));
    default:
      return new CaseValue(index);
  }
}

/** The Descriptor as a value of the type Descriptor. */
function valueOf(d: Descriptor): Value {
  const types = d.types.map((t) => {
    const is = t.is;
    let shape: CaseValue;
    if (is.kind === "Record") shape = new CaseValue(shapeCases.indexOf("Record"), new Rec([valueOfFields(is.fields)]));
    else if (is.kind === "Over") shape = new CaseValue(shapeCases.indexOf("Over"), new Rec([valueOfType(is.carrier)]));
    else shape = new CaseValue(shapeCases.indexOf("Enum"), new Rec([is.cases.map((k) => new Rec([k.name, k.fields === undefined ? null : valueOfFields(k.fields)]))]));
    return new Rec([t.name, shape]);
  });
  return new Rec([types, valueOfType(d.root)]);
}

/** A Descriptor from the JSON form. */
export function readDescriptorJson(text: string | Uint8Array): Descriptor {
  return descriptorOf(descriptorSchema().decodeJsonWithin(text, false, MAX_DESCRIPTOR_DEPTH));
}

/** A Descriptor from the msgpack form. */
export function readDescriptor(b: Uint8Array): Descriptor {
  return descriptorOf(descriptorSchema().decodeWithin(b, MAX_DESCRIPTOR_DEPTH));
}

/** The Descriptor in the JSON form. */
export function descriptorJson(d: Descriptor): string {
  return descriptorSchema().encodeJson(valueOf(d));
}

/** The Descriptor in the msgpack form. */
export function descriptorMsgpack(d: Descriptor): Uint8Array {
  return descriptorSchema().encode(valueOf(d));
}
