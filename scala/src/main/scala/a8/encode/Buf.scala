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

  /** s in UTF-8. Half of a surrogate pair with no other half is written as U+FFFD. */
  def putUtf8(s: String): Unit = putUtf8(s, 0, s.length)

  def putUtf8(s: String, from: Int, to: Int): Unit = {
    room((to - from) * 3)
    var i = from
    while (i < to) {
      val c = s.charAt(i)
      if (c < 0x80) { a(n) = c.toByte; n += 1 }
      else if (c < 0x800) {
        a(n) = (0xc0 | (c >> 6)).toByte; a(n + 1) = (0x80 | (c & 0x3f)).toByte; n += 2
      } else if (Character.isHighSurrogate(c) && i + 1 < to && Character.isLowSurrogate(s.charAt(i + 1))) {
        val cp = Character.toCodePoint(c, s.charAt(i + 1))
        a(n) = (0xf0 | (cp >> 18)).toByte; a(n + 1) = (0x80 | ((cp >> 12) & 0x3f)).toByte
        a(n + 2) = (0x80 | ((cp >> 6) & 0x3f)).toByte; a(n + 3) = (0x80 | (cp & 0x3f)).toByte
        n += 4; i += 1
      } else {
        val u = if (Character.isSurrogate(c)) 0xfffd else c.toInt
        a(n) = (0xe0 | (u >> 12)).toByte; a(n + 1) = (0x80 | ((u >> 6) & 0x3f)).toByte; a(n + 2) = (0x80 | (u & 0x3f)).toByte
        n += 3
      }
      i += 1
    }
  }
}

object Buf {

  /** How many bytes putUtf8 writes for s. */
  def utf8Length(s: String): Int = {
    val count = s.length
    var bytes = 0
    var i = 0
    while (i < count) {
      val c = s.charAt(i)
      if (c < 0x80) bytes += 1
      else if (c < 0x800) bytes += 2
      else if (Character.isHighSurrogate(c) && i + 1 < count && Character.isLowSurrogate(s.charAt(i + 1))) { bytes += 4; i += 1 }
      else bytes += 3
      i += 1
    }
    bytes
  }
}
