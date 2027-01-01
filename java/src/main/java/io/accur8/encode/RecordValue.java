package io.accur8.encode;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** A record's fields in the order the model declares them, in a value a Schema reads or writes (Values). */
public record RecordValue(List<Object> fields) {
  public RecordValue(Object... fields) {
    // not List.of, which holds no null
    this(Collections.unmodifiableList(Arrays.asList(fields)));
  }
}
