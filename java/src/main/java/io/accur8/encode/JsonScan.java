package io.accur8.encode;

import java.util.Arrays;

/** Holds bytes to JSON's grammar: Prims.jsonEnd. Each method that answers a boolean says whether what it reads is there. */
final class JsonScan {
  private final byte[] b;
  private final int to;
  private int i;
  private boolean[] stack = new boolean[32]; // true: an object. false: an array.
  private int depth = 0;
  private final int limit;

  /** limit: how deep the value may nest. */
  JsonScan(byte[] b, int from, int to, int limit) {
    this.limit = limit;
    this.b = b;
    this.i = from;
    this.to = to;
  }

  /** Where the one value ends, or -1, for one that is not JSON and one that nests past the limit. */
  int end() {
    while (true) {
      // a value is next
      space();
      if (i >= to) return -1;
      boolean opened = false;
      if ((b[i] == '{' || b[i] == '[') && depth >= limit) return -1;
      switch (b[i]) {
        case '{' -> {
          i++;
          space();
          if (is('}')) i++;
          else {
            push(true);
            if (!key()) return -1;
            opened = true;
          }
        }
        case '[' -> {
          i++;
          space();
          if (is(']')) i++;
          else {
            push(false);
            opened = true;
          }
        }
        case '"' -> { if (!string()) return -1; }
        case 't' -> { if (!word("true")) return -1; }
        case 'f' -> { if (!word("false")) return -1; }
        case 'n' -> { if (!word("null")) return -1; }
        default -> { if (!number()) return -1; }
      }
      // a value has ended: close every container the value ends, up to the next value
      boolean more = opened;
      while (!more) {
        if (depth == 0) return i;
        space();
        if (i >= to) return -1;
        byte c = b[i];
        if (c == ',') {
          i++;
          if (stack[depth - 1] && !key()) return -1;
          more = true;
        } else if (c == (stack[depth - 1] ? '}' : ']')) {
          i++;
          depth--;
        } else return -1;
      }
    }
  }

  private boolean is(char c) {
    return i < to && b[i] == c;
  }

  private void space() {
    while (i < to && Prims.isSpace(b[i])) i++;
  }

  private boolean string() {
    if (!is('"')) return false;
    i++;
    for (; i < to; i++) {
      int c = b[i] & 0xff;
      if (c == '"') {
        i++;
        return true;
      }
      if (c < 0x20) return false;
      if (c == '\\') {
        i++;
        if (i >= to) return false;
        switch (b[i]) {
          case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {}
          case 'u' -> {
            if (JsonReader.hex4(b, i + 1, to) < 0) return false;
            i += 4;
          }
          default -> { return false; }
        }
      }
    }
    return false;
  }

  private boolean digits() {
    int start = i;
    while (i < to && b[i] >= '0' && b[i] <= '9') i++;
    return i > start;
  }

  private boolean number() {
    if (is('-')) i++;
    int whole = i;
    if (!digits() || (b[whole] == '0' && i - whole > 1)) return false;
    if (is('.')) {
      i++;
      if (!digits()) return false;
    }
    if (is('e') || is('E')) {
      i++;
      if (is('+') || is('-')) i++;
      return digits();
    }
    return true;
  }

  private boolean word(String w) {
    if (to - i < w.length()) return false;
    for (int k = 0; k < w.length(); k++) if (b[i + k] != w.charAt(k)) return false;
    i += w.length();
    return true;
  }

  private void push(boolean isObject) {
    if (depth == stack.length) stack = Arrays.copyOf(stack, depth * 2);
    stack[depth++] = isObject;
  }

  /** An object's member name and the colon. */
  private boolean key() {
    space();
    if (!string()) return false;
    space();
    if (!is(':')) return false;
    i++;
    return true;
  }
}
