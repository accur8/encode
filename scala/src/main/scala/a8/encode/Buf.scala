package a8.encode

import java.nio.charset.StandardCharsets

/** EncodeException is every error of this library: a message that is refused, or a value a writer cannot write.
  * The message says where: the record, then the fields down to the value. No stack is kept, so refusing a
  * message costs what answering an error costs.
  */
final class EncodeException(message: String) extends RuntimeException(message, null, false, false) {

  /** The same error, met at `where`. */
  def at(where: String): EncodeException = new EncodeException(where + ": " + getMessage)
}

/** Buf is the bytes a writer has written so far. */
final class Buf(initial: Int = 64) {
  private var a = new Array[Byte](math.max(initial, 16))
  private var n = 0

  def length: Int = n

  /** Nothing is written: the Buf is used again for the next message, with the room it has grown to. */
  def reset(): Unit = n = 0

  def toByteArray: Array[Byte] = java.util.Arrays.copyOf(a, n)

  override def toString: String = new String(a, 0, n, StandardCharsets.UTF_8)

  private def room(more: Int): Unit =
    if (a.length - n < more) a = java.util.Arrays.copyOf(a, math.max(a.length * 2, n + more))

  def put(b: Int): Unit = { room(1); a(n) = b.toByte; n += 1 }

  def put(b0: Int, b1: Int): Unit = { room(2); a(n) = b0.toByte; a(n + 1) = b1.toByte; n += 2 }

  def put(bytes: Array[Byte]): Unit = put(bytes, 0, bytes.length)

  def put(bytes: Array[Byte], from: Int, count: Int): Unit = {
    room(count)
    System.arraycopy(bytes, from, a, n, count)
    n += count
  }

  /** The byte at `at` becomes b. */
  def set(at: Int, b: Int): Unit = a(at) = b.toByte

  /** v in `size` bytes, the high byte first. */
  def putBigEndian(v: Long, size: Int): Unit = {
    room(size)
    var shift = (size - 1) * 8
    while (shift >= 0) { a(n) = (v >>> shift).toByte; n += 1; shift -= 8 }
  }

  /** Text that is ASCII, as a number's digits are. */
  def putAscii(s: String): Unit = {
    val count = s.length
    room(count)
    var i = 0
    while (i < count) { a(n) = s.charAt(i).toByte; n += 1; i += 1 }
  }

  /** Room for k bytes that are written later, by set: the answer is where they are. */
  def reserve(k: Int): Int = { room(k); val at = n; n += k; at }

  /** The bytes from `from` to the end move by `by` places, toward the end when by is more than zero. */
  def shift(from: Int, by: Int): Unit = {
    if (by > 0) room(by)
    System.arraycopy(a, from, a, from + by, n - from)
    n += by
  }

  /** v in `size` bytes at `at`, the high byte first. */
  def setBigEndian(at: Int, v: Long, size: Int): Unit = {
    var k = 0
    while (k < size) { a(at + k) = (v >>> ((size - 1 - k) * 8)).toByte; k += 1 }
  }

  /** v in decimal. */
  def putDecimal(v: Long): Unit = {
    if (v == Long.MinValue) { putAscii("-9223372036854775808"); return }
    room(20)
    var x = v
    if (v < 0) { a(n) = '-'; n += 1; x = -v }
    var digits = 1
    var t = x
    while (t >= 10) { t /= 10; digits += 1 }
    var p = n + digits
    n = p
    while (digits > 0) { p -= 1; a(p) = ('0' + (x % 10)).toByte; x /= 10; digits -= 1 }
  }

  /** v, which is zero or more, in `width` decimal digits, zeros before. */
  def putDigits(v: Int, width: Int): Unit = {
    room(width)
    var x = v
    var p = n + width
    n = p
    var k = 0
    while (k < width) { p -= 1; a(p) = ('0' + (x % 10)).toByte; x /= 10; k += 1 }
  }

  // The chars of the string being written: a loop over an array is several times faster than one over a String.
  private var scratch = new Array[Char](64)

  /** The chars of s, in an array that is good until the next call. */
  def chars(s: String): Array[Char] = {
    val count = s.length
    if (scratch.length < count) scratch = new Array[Char](math.max(count, scratch.length * 2))
    s.getChars(0, count, scratch, 0)
    scratch
  }

  /** s in UTF-8: the answer is how many bytes. Half of a surrogate pair with no other half is written as
    * U+FFFD.
    */
  def putUtf8(s: String): Int = {
    val start = n
    putUtf8(chars(s), 0, s.length)
    n - start
  }

  /** The chars from `from` up to `to` in UTF-8. */
  def putUtf8(cs: Array[Char], from: Int, to: Int): Unit = {
    room((to - from) * 3)
    val out = a
    var p = n
    var i = from
    while (i < to && cs(i) < 0x80) { out(p) = cs(i).toByte; p += 1; i += 1 }
    while (i < to) {
      val c = cs(i)
      if (c < 0x80) { out(p) = c.toByte; p += 1 }
      else if (c < 0x800) {
        out(p) = (0xc0 | (c >> 6)).toByte; out(p + 1) = (0x80 | (c & 0x3f)).toByte; p += 2
      } else if (Character.isHighSurrogate(c) && i + 1 < to && Character.isLowSurrogate(cs(i + 1))) {
        val cp = Character.toCodePoint(c, cs(i + 1))
        out(p) = (0xf0 | (cp >> 18)).toByte; out(p + 1) = (0x80 | ((cp >> 12) & 0x3f)).toByte
        out(p + 2) = (0x80 | ((cp >> 6) & 0x3f)).toByte; out(p + 3) = (0x80 | (cp & 0x3f)).toByte
        p += 4; i += 1
      } else {
        val u = if (Character.isSurrogate(c)) 0xfffd else c.toInt
        out(p) = (0xe0 | (u >> 12)).toByte; out(p + 1) = (0x80 | ((u >> 6) & 0x3f)).toByte; out(p + 2) = (0x80 | (u & 0x3f)).toByte
        p += 3
      }
      i += 1
    }
    n = p
  }
}
