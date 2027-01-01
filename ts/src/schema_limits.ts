// What a descriptor may cost (../spec/README.md, sections 8, 10 and 11). A module of its own, as depth.ts is: the compiler
// takes the shared context's setting from here and imports no marshal context.

import { EncodeError } from "./prims.js";

/** How many bytes long a schema's canonical text may be when MarshalConfig.maxSchemaText is absent. */
export const DEFAULT_MAX_SCHEMA_TEXT = 64 * 1024;

/** The greatest MarshalConfig.maxSchemaText: a descriptor of a few kilobytes can describe a text of any length, and the
 * text is made whole to be hashed, so no setting passes this one number, the same in every library.
 */
export const MAX_SCHEMA_TEXT_LIMIT = 1024 * 1024;

/** How many types may be open at once, a type being open while the types inside it are compiled or written: the compiler,
 * the writer of the text and a transcoder's planner call themselves for each. The same in every library
 * (../spec/README.md, section 8).
 */
export const MAX_OPEN_TYPES = 64;

/** How many bytes long a declared type's name may be: the name is in the name of each list, Map and T? of the type, and
 * of each of an enum's cases.
 */
export const MAX_TYPE_NAME = 256;

export const nameRule = "a name is a letter or _, then letters, digits and _";
export const typeNameRule = "a type's name is a letter or _, then letters, digits and _ . $ -";

/** Whether a type may have the name: isName's, and . $ -, for checkpoint names a record of a program module.Record where
 * two modules have the record, and record$9 where the model gives it no name.
 */
export function isTypeName(s: string): boolean {
  return /^[A-Za-z_][A-Za-z0-9_.$-]*$/.test(s);
}

/** Whether a field or a case may have the name: what the checkpoint language takes for one. The canonical text
 * writes a name as it is, so one that held the text's own punctuation would give two schemas one text, and one hash
 * (spec/README.md, section 2).
 */
export function isName(s: string): boolean {
  return /^[A-Za-z_][A-Za-z0-9_]*$/.test(s);
}

/** How many levels deep a descriptor may nest as a message, in either form, and a default with each record in it filled,
 * whatever the context's maxDepth: a caller of a server sends a descriptor, and it is read on the call stack. Only a
 * type written inside another nests a descriptor, as a list of lists does, and not one that is named: a descriptor with
 * every type named is some 15 levels.
 */
export const MAX_DESCRIPTOR_DEPTH = 100;

let shared = DEFAULT_MAX_SCHEMA_TEXT;

/** The maxSchemaText of MarshalContext.shared, which a schema compiled with no context is held to. */
export function sharedMaxSchemaText(): number {
  return shared;
}

/** MarshalContext.shared says its maxSchemaText here, and nothing else does. */
export function setSharedMaxSchemaText(bytes: number): void {
  shared = bytes;
}

/** The maxSchemaText a configuration sets, absent for the default. A RangeError for one a schema cannot have. */
export function checkedMaxSchemaText(bytes: number | undefined): number {
  if (bytes === undefined) return DEFAULT_MAX_SCHEMA_TEXT;
  if (!Number.isInteger(bytes) || bytes < 1 || bytes > MAX_SCHEMA_TEXT_LIMIT)
    throw new RangeError(`encode: the maxSchemaText ${bytes} is refused: a maxSchemaText is from 1 to ${MAX_SCHEMA_TEXT_LIMIT}`);
  return bytes;
}

export function tooManyOpen(): EncodeError {
  return new EncodeError(`the types nest deeper than the limit of ${MAX_OPEN_TYPES}`);
}

/** How many bytes s is in UTF-8. */
export function utf8Length(s: string): number {
  let n = 0;
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    // a character past 16 bits is two chars here and four bytes
    n += c < 0x80 ? 1 : c < 0x800 || (c >= 0xd800 && c < 0xe000) ? 2 : 3;
  }
  return n;
}

/** What defaults may come to, all told, and what is left of that. refusal words the error past the limit. */
export class DefaultsRoom {
  private left: number;
  /** How deep the default being read nests, each record in it filled. */
  deepest = 0;

  constructor(private readonly limit: number, private readonly refusal: (limit: number) => string) {
    this.left = limit;
  }

  get used(): number {
    return this.limit - this.left;
  }

  get passed(): boolean {
    return this.left < 0;
  }

  error(): EncodeError {
    return new EncodeError(this.refusal(this.limit));
  }

  take(size: number): void {
    this.left -= size;
    if (this.left < 0) throw this.error();
  }

  /** take, of what nests to the level given in the default being read. */
  takeAt(size: number, level: number): void {
    this.take(size);
    this.deepest = Math.max(this.deepest, level);
    if (this.tooDeep) throw this.tooDeepError();
  }

  get tooDeep(): boolean {
    return this.deepest > MAX_DESCRIPTOR_DEPTH;
  }

  tooDeepError(): EncodeError {
    return new EncodeError(`the default nests deeper than the limit of ${MAX_DESCRIPTOR_DEPTH} levels, each record in it filled`);
  }
}
