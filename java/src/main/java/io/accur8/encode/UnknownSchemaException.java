package io.accur8.encode;

import java.util.Optional;

/** A message written under a schema hash nothing resolved: UnknownSchema.REFUSE. */
public final class UnknownSchemaException extends RuntimeException {
  private static final long serialVersionUID = 1L;
  private final String messageName;
  private final String hash;
  private final String resolverFailure;

  UnknownSchemaException(String messageName, String hash, String resolverFailure) {
    super(messageName + ": written under the schema " + hash + ", which neither this program nor the schema registry holds"
        + (resolverFailure == null ? "" : " (" + resolverFailure + ")"), null, false, false);
    this.messageName = messageName;
    this.hash = hash;
    this.resolverFailure = resolverFailure;
  }

  public String messageName() {
    return messageName;
  }

  public String hash() {
    return hash;
  }

  /** The resolver's failure, when it failed rather than answered unknown. */
  public Optional<String> resolverFailure() {
    return Optional.ofNullable(resolverFailure);
  }
}
