// The marshal context and the schema registry (../spec/README.md, section 11): what a process knows of schemas,
// and where a program's schemas are kept by schema hash beyond the program.

import { Codec, compileDescriptorJsonWithin } from "./codec.js";
import { checkedMaxDepth, setSharedMaxDepth } from "./depth.js";
import { Schema } from "./descriptor.js";
import { EncodeError } from "./prims.js";
import { checkedMaxSchemaText, setSharedMaxSchemaText } from "./schema_limits.js";
import { Transcoder } from "./transcode.js";

/** Where a program's schemas are kept by schema hash beyond the program: a schema registry. An app gives one to the
 * MarshalContext; what is behind it (a table, an endpoint, a file) is the app's. A rejected promise is a failure.
 * The library checks every descriptor a Resolver answers against the hash it was asked for, so a Resolver needs no
 * trust.
 */
export interface Resolver {
  /** The descriptor, in the JSON form, of each hash the registry holds, keyed by the hash in hex. A hash the registry
   * does not hold is left out: unknown is an answer.
   */
  resolve(hashes: string[]): Promise<ReadonlyMap<string, string | Uint8Array>>;
  /** Keeps descriptors in the JSON form. The registry computes each one's hash itself. */
  register(descriptors: Uint8Array[]): Promise<void>;
  /** Tells the registry the program wrote or read messages under these hashes (in hex) since it last said so: the
   * registry keeps the last time each hash was used. A hash the registry does not hold is ignored.
   */
  seen(hashes: string[]): Promise<void>;
}

/** An app's choice of how its MarshalContext behaves. */
export interface MarshalConfig {
  /** The app's schema registry; absent: a schema is only what the program holds and what a caller sends. */
  resolver?: Resolver;
  /** The first write of a message under a schema waits until the registry confirms the schema, and fails when the
   * registry cannot. Otherwise the schema is registered in the background and the write goes on. A registration that
   * fails is tried again at the first write retryAfterMillis or more later.
   */
  waitForRegister?: boolean;
  /** How long after a failed registration the next is tried, in milliseconds; DEFAULT_REGISTER_RETRY_MILLIS when
   * absent. A registry that is down, or an environment with none, is not asked again at every write.
   */
  retryAfterMillis?: number;
  /** How long one call to the resolver may take, in milliseconds; DEFAULT_REGISTRY_TIMEOUT_MILLIS when absent. */
  timeoutMillis?: number;
  /** What reading does with a writer's hash nothing resolves: "refuse" (the default) refuses the message with an
   * UnknownSchemaError, which names the hash; "pass" answers the message's bytes and the hash undecoded, for a reader
   * that stores or forwards what it reads.
   */
  unknown?: "refuse" | "pass";
  /** How often the context tells the resolver the hashes the program wrote or read since it last did
   * (Resolver.seen), in milliseconds; DEFAULT_SEEN_EVERY_MILLIS when absent. The first is told at once.
   */
  seenEveryMillis?: number;
  /** How many levels deep a message may nest (../spec/README.md, sections 3 and 4): one that nests deeper is refused;
   * DEFAULT_MAX_DEPTH when absent. A MarshalContext refuses one that is not a whole number from 1 to MAX_DEPTH_LIMIT with
   * a RangeError. A reader made with no context (new Reader, Codec.decode) takes the setting of MarshalContext.shared.
   */
  maxDepth?: number;
  /** How many bytes long a schema's canonical text may be (../spec/README.md, section 8): a descriptor whose text is
   * longer is refused, and so is one whose defaults are (section 11); DEFAULT_MAX_SCHEMA_TEXT when absent. A
   * MarshalContext refuses one that is not a whole number from 1 to MAX_SCHEMA_TEXT_LIMIT with a RangeError. A schema
   * compiled with no context (compile, compileDescriptorJson) takes the setting of MarshalContext.shared.
   */
  maxSchemaText?: number;
}

export const DEFAULT_REGISTRY_TIMEOUT_MILLIS = 5000;

export const DEFAULT_REGISTER_RETRY_MILLIS = 60_000;

export const DEFAULT_SEEN_EVERY_MILLIS = 3_600_000;

/** Bounds the schemas a process keeps from descriptors that callers send with their calls, which are untrusted input.
 * Past it a sent descriptor is compiled for the call and not kept.
 */
export const MAX_SENT_SCHEMAS = 4096;

/** Bounds them by their size too (Schema.size), and the transcoders by theirs: 4,096 of the largest would be gigabytes. */
const MAX_SENT_BYTES = 8 * 1024 * 1024;

/** A cache of MAX_SENT_SCHEMAS and MAX_SENT_BYTES. What there is no room for is not kept. */
class Kept<T extends { readonly size: number }> {
  private readonly held = new Map<string, T>();
  private bytes = 0;

  get count(): number {
    return this.held.size;
  }

  get(key: string): T | undefined {
    return this.held.get(key);
  }

  keep(key: string, value: T): void {
    if (this.held.has(key) || this.held.size >= MAX_SENT_SCHEMAS || this.bytes + value.size > MAX_SENT_BYTES) return;
    this.held.set(key, value);
    this.bytes += value.size;
  }
}

/** A message read by MarshalContext.decodeFrom: the message, or with unknown "pass" the bytes undecoded. */
export type Decoded<T> = { message: T } | { undecoded: { hash: string; bytes: Uint8Array } };

/** A message written under a schema hash nothing resolved, with unknown "refuse". resolverFailure: the resolver's
 * failure, when it failed rather than answered unknown.
 */
export class UnknownSchemaError extends Error {
  constructor(readonly messageName: string, readonly hash: string, readonly resolverFailure?: string) {
    super(`${messageName}: written under the schema ${hash}, which neither this program nor the schema registry holds` + (resolverFailure === undefined ? "" : ` (${resolverFailure})`));
    this.name = "UnknownSchemaError";
  }
}

interface Registration {
  done: Promise<string | undefined>; // the failure, or undefined once the registry has confirmed
  failedAt?: number; // Date.now() when the registry failed
}

/** What a process knows of schemas: its own, those it resolved and those callers sent, each compiled once, and which
 * of its own it has registered. One per process, shared: MarshalContext.shared.
 */
export class MarshalContext {
  /** The process's MarshalContext, shared by everything in the process that reads or writes messages. */
  static readonly shared = new MarshalContext();

  private config: MarshalConfig;
  private maxDepth: number; // config's, checked
  private maxSchemaText: number; // config's, checked
  private readonly schemas = new Map<string, Schema>(); // the program's own and those resolved, for the life of the process
  private readonly sent = new Kept<Schema>(); // from descriptors callers sent
  private readonly registered = new Map<string, Registration>();
  private readonly transcoders = new Kept<Transcoder>();
  private seenHashes = new Set<string>(); // written or read since the last report to the resolver
  private seenAt: number | undefined; // Date.now() when the last report started
  private reporting = false;

  constructor(config: MarshalConfig = {}) {
    this.maxDepth = checkedMaxDepth(config.maxDepth);
    this.maxSchemaText = checkedMaxSchemaText(config.maxSchemaText);
    this.config = config;
  }

  /** @internal How many schemas and transcoders are kept for callers. */
  kept(): number[] {
    return [this.sent.count, this.transcoders.count];
  }

  /** Sets the context's configuration. What the context holds is kept: a schema does not change. A
   * configuration whose maxDepth or maxSchemaText is refused is not set.
   */
  configure(config: MarshalConfig): void {
    const maxDepth = checkedMaxDepth(config.maxDepth);
    this.maxSchemaText = checkedMaxSchemaText(config.maxSchemaText);
    this.maxDepth = maxDepth;
    this.config = config;
    if (this === MarshalContext.shared) {
      setSharedMaxDepth(this.maxDepth);
      setSharedMaxSchemaText(this.maxSchemaText);
    }
  }

  currentConfig(): MarshalConfig {
    return this.config;
  }

  /** The schema of a codec the program holds, compiled from the codec's descriptor once. */
  own<T>(codec: Codec<T>): Schema {
    let s = this.schemas.get(codec.schema);
    if (s === undefined) {
      try {
        s = codec.compileDescriptorWithin(this.maxSchemaText);
      } catch (e) {
        if (e instanceof EncodeError && codec.descriptor !== "") throw new EncodeError(`${codec.name}: ${e.message}`);
        throw e;
      }
      this.schemas.set(codec.schema, s);
    }
    return s;
  }

  /** The schema of `hash` (64 hex digits), looked for in this order: what the context holds (the program's own
   * schemas and those resolved before), `sent` (a descriptor a caller sent with the call, refused unless it has that
   * hash), then the resolver. undefined: none of them has it, or the resolver failed or passed its timeout; a server
   * then asks the caller for its descriptors.
   */
  async schema(hash: string, sent?: string | Uint8Array): Promise<Schema | undefined> {
    return (await this.find(hash, sent)).schema;
  }

  private async find(hash: string, sent?: string | Uint8Array): Promise<{ schema?: Schema; failure?: string }> {
    const held = this.schemas.get(hash) ?? this.sent.get(hash);
    if (held !== undefined) return { schema: held };
    if (sent !== undefined && sent.length > 0) {
      const s = compileDescriptorJsonWithin(sent, hash, this.maxSchemaText);
      this.sent.keep(hash, s);
      return { schema: s };
    }
    const resolver = this.config.resolver;
    if (resolver === undefined) return {};
    let answered: ReadonlyMap<string, string | Uint8Array>;
    try {
      answered = await this.within(resolver.resolve([hash]));
    } catch (e) {
      return { failure: `the schema registry: ${errorText(e)}` };
    }
    const text = answered.get(hash);
    if (text === undefined) return {};
    try {
      const s = compileDescriptorJsonWithin(text, hash, this.maxSchemaText);
      this.schemas.set(hash, s);
      return { schema: s };
    } catch (e) {
      return { failure: `the schema registry's answer: ${errorText(e)}` };
    }
  }

  /** What a program does before the first write of a message under a codec's schema, and may do before every write:
   * the schema is registered once per process. With waitForRegister the promise settles when the registry has
   * confirmed, and rejects when the registry cannot; otherwise it settles at once. With no resolver, or a codec with no
   * descriptor, there is nothing to register.
   */
  async writing<T>(codec: Codec<T>): Promise<void> {
    this.seen(codec.schema);
    const config = this.config;
    const resolver = config.resolver;
    if (resolver === undefined || codec.descriptor === "") return;
    let r = this.registered.get(codec.schema);
    if (r?.failedAt !== undefined && Date.now() - r.failedAt >= (config.retryAfterMillis ?? DEFAULT_REGISTER_RETRY_MILLIS)) {
      r = undefined; // failed long enough ago: try again
    }
    if (r === undefined) {
      this.own(codec);
      const mine: Registration = {
        done: this.within(resolver.register([codec.descriptorBytes()])).then(
          () => undefined,
          (e: unknown) => {
            mine.failedAt = Date.now();
            return errorText(e);
          },
        ),
      };
      r = mine;
      this.registered.set(codec.schema, r);
    }
    if (!config.waitForRegister) return;
    const failure = await r.done;
    if (failure !== undefined) throw new EncodeError(`${codec.name}: the schema ${codec.schema} is not registered: ${failure}`);
  }

  /** Notes that the program wrote or read messages under these hashes (in hex). The context tells its resolver the
   * hashes it noted, in the background, at once the first time and then at most once per seenEveryMillis; nothing
   * waits on it, and hashes a failed report did not tell are told with the next. writing and decodeFrom note what
   * they write and read; a program that reads by other means notes what it reads here.
   */
  seen(...hashes: string[]): void {
    for (const h of hashes) this.seenHashes.add(h);
    const resolver = this.config.resolver;
    const every = this.config.seenEveryMillis ?? DEFAULT_SEEN_EVERY_MILLIS;
    if (resolver === undefined || this.reporting || this.seenHashes.size === 0) return;
    if (this.seenAt !== undefined && Date.now() - this.seenAt < every) return;
    const told = [...this.seenHashes];
    this.seenHashes = new Set();
    this.seenAt = Date.now();
    this.reporting = true;
    this.within(resolver.seen(told)).then(
      () => {
        this.reporting = false;
      },
      () => {
        this.reporting = false;
        for (const h of told) this.seenHashes.add(h);
      },
    );
  }

  /** The transcoder from the writer's schema to the reader's, made once per pair. */
  transcoder(writer: Schema, reader: Schema): Transcoder {
    const key = writer.hashHex + reader.hashHex;
    let t = this.transcoders.get(key);
    if (t === undefined) {
      t = new Transcoder(writer, reader, this.maxSchemaText);
      this.transcoders.keep(key, t);
    }
    return t;
  }

  /** Reads a message in msgpack that was written under the schema hash `writer` (64 hex digits) as the codec's
   * message: as it is when the hash is the codec's, and otherwise transcoded from the writer's schema, which the
   * context looks for as schema does (spec section 10). A writer's hash nothing resolves is refused with an
   * UnknownSchemaError, or with unknown "pass" answered undecoded. The message is held to this context's maxDepth, as it
   * is written and as it is transcoded.
   */
  async decodeFrom<T>(codec: Codec<T>, writer: string, bytes: Uint8Array): Promise<Decoded<T>> {
    this.seen(writer);
    const limit = this.maxDepth;
    if (writer === codec.schema) return { message: codec.decodeWithin(bytes, limit) };
    let reader: Schema;
    try {
      reader = this.own(codec);
    } catch (e) {
      throw new EncodeError(`${codec.name}: written under the schema ${writer}, and this program cannot read another schema: ${errorText(e)}`);
    }
    const found = await this.find(writer);
    if (found.schema === undefined) {
      if (this.config.unknown === "pass") return { undecoded: { hash: writer, bytes } };
      throw new UnknownSchemaError(codec.name, writer, found.failure);
    }
    let t: Transcoder;
    try {
      t = this.transcoder(found.schema, reader);
    } catch (e) {
      throw new EncodeError(`${codec.name}: written under the schema ${writer}, which this program cannot read: ${errorText(e)}`);
    }
    let body: Uint8Array;
    try {
      body = t.transcodeWithin(bytes, limit);
    } catch (e) {
      throw e instanceof EncodeError ? e.at(codec.name) : e;
    }
    return { message: codec.decodeWithin(body, limit) };
  }

  /** p, or a rejection when p takes longer than the context's timeout. */
  private within<A>(p: Promise<A>): Promise<A> {
    const millis = this.config.timeoutMillis ?? DEFAULT_REGISTRY_TIMEOUT_MILLIS;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const late = new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new Error(`did not answer within ${millis} ms`)), millis);
    });
    return Promise.race([p, late]).finally(() => clearTimeout(timer));
  }
}

function errorText(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}
