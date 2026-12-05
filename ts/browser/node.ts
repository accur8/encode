// What the tests take from Node, for a browser: the page's import map (run.ts) sends node:test, node:assert/strict,
// node:fs, node:path and node:url here, so the tests run unchanged. Each is only as much of Node's module as the
// tests use: test, assert's equal, ok, deepEqual and throws, and the vector files read from what the page has
// fetched.

type Body = () => unknown;

/** The tests of the page, in the order the test files declare them. */
export const tests: { name: string; body: Body }[] = [];

export function test(name: string, body: Body): void {
  tests.push({ name, body });
}

export class AssertionError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "AssertionError";
  }
}

function show(v: unknown): string {
  if (typeof v === "string") return JSON.stringify(v);
  if (typeof v === "bigint") return `${v}n`;
  try {
    return JSON.stringify(v, (_, x: unknown) => (typeof x === "bigint" ? `${x}n` : x instanceof Map ? { Map: Array.from(x) } : x)) ?? String(v);
  } catch {
    return String(v);
  }
}

function fail(message: string | undefined, said: string): never {
  throw new AssertionError(message === undefined ? said : `${message}: ${said}`);
}

/** Node's strict deep equality, for what the tests compare: primitives, arrays, typed arrays, Dates, Maps and
 * objects, each object's prototype the same.
 */
function same(a: unknown, b: unknown): boolean {
  if (Object.is(a, b)) return true;
  if (typeof a !== "object" || typeof b !== "object" || a === null || b === null) return false;
  if (Object.getPrototypeOf(a) !== Object.getPrototypeOf(b)) return false;
  if (a instanceof Date) return a.getTime() === (b as Date).getTime();
  if (a instanceof Map) {
    const m = b as Map<unknown, unknown>;
    if (a.size !== m.size) return false;
    for (const [k, v] of a) if (!m.has(k) || !same(v, m.get(k))) return false;
    return true;
  }
  if (ArrayBuffer.isView(a)) {
    const x = a as unknown as ArrayLike<unknown>;
    const y = b as unknown as ArrayLike<unknown>;
    if (x.length !== y.length) return false;
    for (let i = 0; i < x.length; i++) if (!Object.is(x[i], y[i])) return false;
    return true;
  }
  const ka = Object.keys(a);
  const kb = Object.keys(b);
  if (ka.length !== kb.length) return false;
  for (const k of ka) if (!Object.prototype.hasOwnProperty.call(b, k) || !same((a as Record<string, unknown>)[k], (b as Record<string, unknown>)[k])) return false;
  return true;
}

export const assert = {
  equal(actual: unknown, expected: unknown, message?: string): void {
    if (!Object.is(actual, expected)) fail(message, `${show(actual)} !== ${show(expected)}`);
  },
  ok(value: unknown, message?: string): void {
    if (!value) fail(message, `${show(value)} is not truthy`);
  },
  deepEqual(actual: unknown, expected: unknown, message?: string): void {
    if (!same(actual, expected)) fail(message, `${show(actual)} does not deep-equal ${show(expected)}`);
  },
  throws(body: () => unknown, check?: (e: unknown) => boolean, message?: string): void {
    try {
      body();
    } catch (e) {
      if (check !== undefined && check(e) !== true) fail(message, `the error did not pass the check: ${String(e)}`);
      return;
    }
    fail(message, "nothing was thrown");
  },
};

/** The files the page fetched before the tests were imported, by path. */
export const files = new Map<string, Uint8Array>();

function normal(path: string): string {
  const out: string[] = [];
  for (const part of path.split("/")) {
    if (part === "" || part === ".") continue;
    if (part === "..") out.pop();
    else out.push(part);
  }
  return "/" + out.join("/");
}

export function join(...parts: string[]): string {
  return normal(parts.join("/"));
}

export function dirname(path: string): string {
  return normal(path + "/..");
}

export function fileURLToPath(url: string | URL): string {
  return new URL(url).pathname;
}

export function readFileSync(path: string): Uint8Array {
  const b = files.get(normal(path));
  if (b === undefined) throw new Error(`the page has not fetched ${path}`);
  return b;
}

export function readdirSync(dir: string): string[] {
  const prefix = normal(dir) + "/";
  return Array.from(files.keys()).filter((p) => p.startsWith(prefix) && !p.slice(prefix.length).includes("/")).map((p) => p.slice(prefix.length));
}
