package io.accur8.encode;

import static io.accur8.encode.Testing.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * The msgpack writer and reader at the level a codec drives them: the cases of the Go library's msgpack_test.go, held
 * here to the same bytes and errors.
 */
class MsgpackTest {

  private static Reader reader(String hex) {
    return new Reader(unhex(hex));
  }

  /** b with room more bytes after it. */
  private static Reader padded(byte[] b, int more) {
    return new Reader(Arrays.copyOf(b, b.length + more));
  }

  @Test
  void everyIntReadsBackAtEachEdgeBetweenTwoForms() {
    for (long i : new long[] {0, 1, 127, 128, 255, 256, 65535, 65536, (1L << 32) - 1, 1L << 32, Long.MAX_VALUE, -1, -32, -33, -128, -129,
        -32768, -32769, Integer.MIN_VALUE, Integer.MIN_VALUE - 1L, Long.MIN_VALUE}) {
      var r = new Reader(packed(w -> w.integer(i)));
      assertEquals(i, r.integer());
      r.done();
    }
  }

  @Test
  void anIntInALongerFormIsReadAndOnePastTheLargestIsRefused() {
    assertEquals(5, reader("cf0000000000000005").integer());
    for (String b : new String[] {"d3fffffffffffffffb", "d0fb", "d1fffb", "d2fffffffb"}) assertEquals(-5, reader(b).integer(), b);
    refused("2^63", "the integer 9223372036854775808 at byte 0 is past the largest Int", () -> reader("cf8000000000000000").integer());
  }

  @Test
  void aStrAndBytesReadBackAtEachLengthWhereTheFormChanges() {
    for (int n : new int[] {0, 1, 31, 32, 255, 256, 65535, 65536}) {
      String s = "x".repeat(n);
      var r = new Reader(packed(w -> {
        w.str(s);
        w.bytes(utf8(s));
      }));
      assertEquals(s, r.str());
      assertArrayEquals(utf8(s), r.bytes());
      r.done();
    }
  }

  @Test
  void aStrWhoseBytesTakeALongerOpeningThanItsCharsReadsBack() {
    for (int n : new int[] {11, 31, 32, 86, 255, 256, 21846, 65535, 65536}) {
      String s = "\u2603".repeat(n);
      byte[] b = packed(w -> {
        w.nil();
        w.str(s);
        w.bool(true);
      });
      var r = new Reader(b);
      assertTrue(r.nil());
      assertEquals(s, r.str());
      assertTrue(r.bool());
      r.done();
    }
  }

  @Test
  void aCountReadsBackAndOneTheMessageCannotBackIsRefused() {
    for (int n : new int[] {0, 15, 16, 65535, 65536}) {
      assertEquals(n, padded(packed(w -> w.arrayLen(n)), n).arrayLen());
      assertEquals(n, padded(packed(w -> w.mapLen(n)), 2 * n).mapLen());
    }
    refused("an array of 2^31 - 1", "an array of 2147483647 values at byte 5, and the message has 0 bytes left", () -> reader("dd7fffffff").arrayLen());
    refused("a map of 2", "a map of 2 entries at byte 1, and the message has 3 bytes left", () -> reader("82000000").mapLen());
    refused("an array", "expected a map and found an array at byte 0", () -> reader("90").mapLen());
  }

  @Test
  void aValueNestedDeepIsReadPastNoDeeperThanTheLimit() {
    byte[] deep = new byte[1_000_000];
    Arrays.fill(deep, (byte) 0x91);
    refused("a million arrays opened", "the message nests deeper than the limit of 1000 levels at byte 1000", () -> new Reader(deep).skip());
    refused("arrays cut short", "an array of 1 values at byte 900, and the message has 0 bytes left", () -> new Reader(Arrays.copyOf(deep, 900)).skip());
    byte[] held = Arrays.copyOf(deep, 1001);
    held[1000] = 1;
    var r = new Reader(held);
    r.skip();
    r.done();
  }

  @Test
  void anIndexAndAValue() {
    var r = reader("9203c3");
    assertTrue(r.isArray());
    assertEquals(3, r.tagged());
    assertTrue(r.bool());
    r.done();
    assertFalse(reader("03").isArray());
    assertFalse(reader("").isArray());
    refused("[3]", "expected an index and a value and found an array of 1 values at byte 0", () -> reader("9103").tagged());
    refused("[\"x\", true]", "expected an integer and found a string at byte 1", () -> reader("92a178c3").tagged());
  }

  @Test
  void theErrorNamesWhatTheSchemaHasWhatTheWireHasAndWhere() {
    var r = new Reader(packed(w -> {
      w.bool(true);
      w.str("x");
    }));
    refused("a boolean", "expected an integer and found a boolean at byte 0", r::integer);
    assertTrue(r.bool());
    refused("a string", "expected bytes and found a string at byte 1", r::bytes);
    assertFalse(r.nil(), "a string is not nil");
    refused("nothing", "expected a string and found the end of the message at byte 0", () -> reader("").str());
    refused("0xc1", "expected a value and found the msgpack byte 0xc1 at byte 0", () -> reader("c1").skip());
    refused("a float", "expected a value and found a float at byte 0", () -> reader("cb0000000000000000").skip());
  }
}
