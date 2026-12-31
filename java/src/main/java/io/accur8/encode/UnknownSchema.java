package io.accur8.encode;

/** What reading a message does when nothing resolves the hash it was written under. */
public enum UnknownSchema {

  /** Refuse the message with an UnknownSchemaException, which names the hash. The default. */
  REFUSE,

  /** Answer the message's bytes and the hash undecoded, for a reader that stores or forwards what it reads. */
  PASS
}
