// How deep a message may nest (../spec/README.md, sections 3, 4 and 11). A module of its own, which imports no reader and
// no marshal context: the readers take the shared context's setting from here.

import { EncodeError } from "./prims.js";

/** How many levels deep a message may nest when MarshalConfig.maxDepth is absent. */
export const DEFAULT_MAX_DEPTH = 1000;

/** The greatest MarshalConfig.maxDepth: a reader calls itself for each level of a type that holds itself, so no setting
 * passes this one number, the same in every library.
 */
export const MAX_DEPTH_LIMIT = 2048;

let shared = DEFAULT_MAX_DEPTH;

/** The maxDepth of MarshalContext.shared, which a reader made with no context is held to. */
export function sharedMaxDepth(): number {
  return shared;
}

/** MarshalContext.shared says its maxDepth here, and nothing else does. */
export function setSharedMaxDepth(depth: number): void {
  shared = depth;
}

/** The maxDepth a configuration sets, absent for the default. A RangeError for one a reader cannot have. */
export function checkedMaxDepth(depth: number | undefined): number {
  if (depth === undefined) return DEFAULT_MAX_DEPTH;
  if (!Number.isInteger(depth) || depth < 1 || depth > MAX_DEPTH_LIMIT) throw new RangeError(`encode: the maxDepth ${depth} is refused: a maxDepth is from 1 to ${MAX_DEPTH_LIMIT}`);
  return depth;
}

/** The error of an array, a map or an object that opens past the limit, in both forms. */
export function tooDeep(limit: number, at: number): EncodeError {
  return new EncodeError(`the message nests deeper than the limit of ${limit} levels at byte ${at}`);
}
