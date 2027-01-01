// How one message goes on the wire: what generated code states for each record of a model, as the Go library's
// encode.Codec. write and read are the msgpack form, writeJson and readJson the JSON form.

import { sharedMaxDepth } from "./depth.js";
import { JsonReader, JsonWriter } from "./json.js";
import { Reader, Writer } from "./msgpack.js";
import { Schema, compileWithin } from "./descriptor.js";
import { readDescriptorJson } from "./descriptor_message.js";
import { EncodeError, at } from "./prims.js";
import { sharedMaxSchemaText, utf8Length } from "./schema_limits.js";

export interface CodecParts<T> {
  /** The message's name in the model, for an error to say. The name is not on the wire. */
  name: string;
  /** The schema hash in hex (spec/README.md, section 2). */
  schema: string;
  write(w: Writer, m: T): void;
  read(r: Reader): T;
  writeJson(w: JsonWriter, m: T): void;
  readJson(r: JsonReader): T;
  /** The message as a JSON Schema: `required` is the fields a writer must give, and a property's `default` is what
   * the field is when the message leaves the field out.
   */
  jsonSchema: string;
  /** The message's descriptor in the JSON form (spec/README.md, section 8): what a reader that holds another schema
   * of the message needs to transcode it (section 10). Absent in a codec generated before descriptors were.
   */
  descriptor?: string;
}

export class Codec<T> implements CodecParts<T> {
  readonly name: string;
  readonly schema: string;
  readonly write: (w: Writer, m: T) => void;
  readonly read: (r: Reader) => T;
  readonly writeJson: (w: JsonWriter, m: T) => void;
  readonly readJson: (r: JsonReader) => T;
  readonly jsonSchema: string;
  readonly descriptor: string;

  constructor(parts: CodecParts<T>) {
    this.name = parts.name;
    this.schema = parts.schema;
    this.write = parts.write;
    this.read = parts.read;
    this.writeJson = parts.writeJson;
    this.readJson = parts.readJson;
    this.jsonSchema = parts.jsonSchema;
    this.descriptor = parts.descriptor ?? "";
  }

  /** The Schema of the codec's descriptor. Refuses a codec with no descriptor, and a descriptor that does not compile
   * or does not have the codec's schema hash.
   */
  compileDescriptor(): Schema {
    return this.compileDescriptorWithin(sharedMaxSchemaText());
  }

  /** @internal compileDescriptor, held to a context's maxSchemaText. */
  compileDescriptorWithin(maxText: number): Schema {
    if (this.descriptor === "") throw new EncodeError(`${this.name}: the codec has no descriptor`);
    return compileDescriptorJsonWithin(this.descriptor, this.schema, maxText);
  }

  /** The descriptor as the bytes an RPC header's requestDescriptor or responseDescriptor carries. */
  descriptorBytes(): Uint8Array {
    return new TextEncoder().encode(this.descriptor);
  }

  /** m in msgpack. A message that holds an enum or a union with no case set cannot be written. */
  encode(m: T): Uint8Array {
    const w = new Writer();
    this.write(w, m);
    return w.toBytes();
  }

  /** The one message b holds, with nothing after the message. */
  decode(b: Uint8Array): T {
    return this.decodeWithin(b, sharedMaxDepth());
  }

  /** @internal decode, held to a context's maxDepth. */
  decodeWithin(b: Uint8Array, limit: number): T {
    const r = Reader.within(b, limit);
    const m = this.read(r);
    at(this.name, () => r.done());
    return m;
  }

  /** m in JSON. */
  encodeJson(m: T): string {
    const w = new JsonWriter();
    this.writeJson(w, m);
    return w.toString();
  }

  /** The one message the JSON text holds. passUnknown: whether a name the message does not have is passed over or
   * refused.
   */
  decodeJson(text: string | Uint8Array, passUnknown = false): T {
    const r = new JsonReader(typeof text === "string" ? text : new TextDecoder().decode(text), passUnknown);
    const m = this.readJson(r);
    at(this.name, () => r.done());
    return m;
  }

  /** The schema hash as the 32 bytes an RPC header carries. */
  schemaBytes(): Uint8Array {
    if (!/^[0-9a-f]{64}$/.test(this.schema)) throw new Error(`the schema hash of ${this.name} is not 64 hex digits: "${this.schema}"`);
    return Uint8Array.from(this.schema.match(/../g)!, (x) => parseInt(x, 16));
  }
}

/** Reads a descriptor in the JSON form and compiles it, and refuses one whose schema hash is not `hash` (64 hex
 * digits): a descriptor is trusted for the hash it says it has only when it has that hash. As the Go library's
 * CompileDescriptorJSON.
 */
export function compileDescriptorJson(text: string | Uint8Array, hash: string): Schema {
  return compileDescriptorJsonWithin(text, hash, sharedMaxSchemaText());
}

/** @internal compileDescriptorJson, held to a context's maxSchemaText. */
export function compileDescriptorJsonWithin(text: string | Uint8Array, hash: string, maxText: number): Schema {
  let s: Schema;
  try {
    s = compileWithin(readDescriptorJson(text), maxText, typeof text === "string" ? utf8Length(text) : text.length);
  } catch (e) {
    if (e instanceof EncodeError) throw new EncodeError(`the descriptor: ${e.message}`);
    throw e;
  }
  if (s.hashHex !== hash) throw new EncodeError(`the descriptor has the schema hash ${s.hashHex}, not ${hash}`);
  return s;
}

/** An endpoint a model declares: the endpoint's name on the wire (service.v1.Method), its request and its response.
 * Generated code states one for each `instance name: Endpoint[Request, Response] {}`.
 */
export class Endpoint<Req, Resp> {
  constructor(readonly name: string, readonly request: Codec<Req>, readonly response: Codec<Resp>) {}
}

/** The error of writing an enum or a union that holds no case. */
export function noCaseSet(name: string): EncodeError {
  return new EncodeError(`${name}: no case is set`);
}

/** The error of a JSON object that does not have a field that has no default. path: the record and the field. */
export function jsonMissing(path: string): EncodeError {
  return new EncodeError(`${path}: the field is missing and has no default`);
}

/** The error of a JSON object that holds one field twice: under one name, or under two that differ only in case. */
export function jsonTwice(path: string): EncodeError {
  return new EncodeError(`${path}: the object holds the field twice`);
}

/** The error of a case that has fields written in JSON as the case's name alone. */
export function jsonNoValue(path: string): EncodeError {
  return new EncodeError(`${path}: the case has fields, and the text has the case with none`);
}

/** The error of writing an enum or a union that holds what is not one of its cases: `held`, or no case at all. */
export function notACase(name: string, held: unknown): EncodeError {
  return held === null || held === undefined ? noCaseSet(name) : new EncodeError(`${name}: ${JSON.stringify(held)} is not a case of ${name}`);
}

// What generated code writes and reads a list and a Map with: the elements by the function given.

export function writeList<T>(w: Writer, xs: readonly T[], write: (x: T) => void): void {
  w.arrayLen(xs.length);
  for (const x of xs) write(x);
}

export function writeMap<K, V>(w: Writer, m: ReadonlyMap<K, V>, key: (k: K) => void, value: (v: V) => void): void {
  w.mapLen(m.size);
  for (const [k, v] of m) {
    key(k);
    value(v);
  }
}

export function readList<T>(r: Reader, read: () => T): T[] {
  const n = r.arrayLen();
  const out = new Array<T>(n);
  for (let i = 0; i < n; i++) out[i] = read();
  return out;
}

export function readMap<K, V>(r: Reader, key: () => K, value: () => V): Map<K, V> {
  const n = r.mapLen();
  const out = new Map<K, V>();
  for (let i = 0; i < n; i++) {
    const k = key();
    out.set(k, value());
  }
  return out;
}

export function writeJsonList<T>(w: JsonWriter, xs: readonly T[], write: (x: T) => void): void {
  w.raw("[");
  for (let i = 0; i < xs.length; i++) {
    if (i > 0) w.raw(",");
    write(xs[i]!);
  }
  w.raw("]");
}

/** A Map in JSON: a list of [key, value] pairs. */
export function writeJsonMap<K, V>(w: JsonWriter, m: ReadonlyMap<K, V>, key: (k: K) => void, value: (v: V) => void): void {
  w.raw("[");
  let first = true;
  for (const [k, v] of m) {
    w.raw(first ? "[" : ",[");
    first = false;
    key(k);
    w.raw(",");
    value(v);
    w.raw("]");
  }
  w.raw("]");
}

export function readJsonList<T>(r: JsonReader, read: () => T): T[] {
  r.arrayOpen();
  const out: T[] = [];
  while (r.arrayMore(out.length === 0)) out.push(read());
  return out;
}

export function readJsonMap<K, V>(r: JsonReader, key: () => K, value: () => V): Map<K, V> {
  r.mapOpen();
  const out = new Map<K, V>();
  for (let first = true; r.mapMore(first); first = false) {
    const k = key();
    r.pairValue();
    const v = value();
    r.pairEnd();
    out.set(k, v);
  }
  return out;
}
