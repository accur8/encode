package io.accur8.encode;

import java.util.List;
import java.util.Map;

/**
 * Where a program's schemas are kept by schema hash beyond the program: a schema registry (spec/README.md, section 11).
 * An app gives one to the MarshalContext; what is behind it (a table, an endpoint, a file) is the app's. Each operation
 * blocks, as a call does on a virtual thread, and throws when the registry could not answer; the exception's message is
 * named in any refusal that follows. The library checks every descriptor a Resolver answers against the hash it was asked
 * for, so a Resolver needs no trust.
 */
public interface Resolver {

  /**
   * The descriptor, in the JSON form, of each hash the registry holds, keyed by the hash in hex. A hash the registry does
   * not hold is left out: unknown is an answer.
   */
  Map<String, byte[]> resolve(List<String> hashes) throws Exception;

  /** Keeps descriptors in the JSON form. The registry computes each one's hash itself. */
  void register(List<byte[]> descriptors) throws Exception;

  /**
   * Tells the registry the program wrote or read messages under these hashes (in hex) since it last said so: the registry
   * keeps the last time each hash was used. A hash the registry does not hold is ignored.
   */
  void seen(List<String> hashes) throws Exception;
}
