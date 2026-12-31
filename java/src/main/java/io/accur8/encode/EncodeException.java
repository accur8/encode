package io.accur8.encode;

/**
 * Every error of this library: a message that is refused, or a value a writer cannot write. The message says where:
 * the record, then the fields down to the value. No stack is kept, so refusing a message costs what answering an
 * error costs. The exception is unchecked, so a codec's functions are method references.
 */
public final class EncodeException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public EncodeException(String message) {
    super(message, null, false, false);
  }

  /**
   * The same error, met at {@code where}. A null is no place: the error as it is, which says where by itself.
   * Generated code has one catch for a record, and sets the place to null before a call whose error says the place.
   */
  public EncodeException at(String where) {
    return where == null ? this : new EncodeException(where + ": " + getMessage());
  }
}
