package keg.httpd
package http2

import java.io.IOException

/** The header block could not be decoded: a connection error of type
  * COMPRESSION_ERROR (RFC 9113 §4.3).
  */
private[httpd] final class HpackException(message: String) extends IOException(message)

/** A growable byte array, for encoding. */
private[httpd] final class ByteBuilder(initial: Int = 256):
  private var buf = new Array[Byte](initial)
  private var len = 0

  def length: Int = len
  def array: Array[Byte] = buf
  def clear(): Unit = len = 0

  private def ensure(n: Int): Unit =
    if len + n > buf.length then
      buf = java.util.Arrays.copyOf(buf, math.max(buf.length * 2, len + n))

  def +=(b: Int): Unit =
    ensure(1)
    buf(len) = b.toByte
    len += 1

  def append(b: Array[Byte], off: Int, n: Int): Unit =
    ensure(n)
    System.arraycopy(b, off, buf, len, n)
    len += n

  def toArray: Array[Byte] = java.util.Arrays.copyOf(buf, len)

/** The Huffman code of HPACK (RFC 7541 §5.2, Appendix B). */
private[httpd] object Huffman:

  /** The code of each symbol (256 is EOS), right-aligned. */
  val Codes: Array[Int] = Array(
    0x1ff8, 0x7fffd8, 0xfffffe2, 0xfffffe3, 0xfffffe4, 0xfffffe5, 0xfffffe6, 0xfffffe7,
    0xfffffe8, 0xffffea, 0x3ffffffc, 0xfffffe9, 0xfffffea, 0x3ffffffd, 0xfffffeb, 0xfffffec,
    0xfffffed, 0xfffffee, 0xfffffef, 0xffffff0, 0xffffff1, 0xffffff2, 0x3ffffffe, 0xffffff3,
    0xffffff4, 0xffffff5, 0xffffff6, 0xffffff7, 0xffffff8, 0xffffff9, 0xffffffa, 0xffffffb,
    0x14, 0x3f8, 0x3f9, 0xffa, 0x1ff9, 0x15, 0xf8, 0x7fa,
    0x3fa, 0x3fb, 0xf9, 0x7fb, 0xfa, 0x16, 0x17, 0x18,
    0x0, 0x1, 0x2, 0x19, 0x1a, 0x1b, 0x1c, 0x1d,
    0x1e, 0x1f, 0x5c, 0xfb, 0x7ffc, 0x20, 0xffb, 0x3fc,
    0x1ffa, 0x21, 0x5d, 0x5e, 0x5f, 0x60, 0x61, 0x62,
    0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a,
    0x6b, 0x6c, 0x6d, 0x6e, 0x6f, 0x70, 0x71, 0x72,
    0xfc, 0x73, 0xfd, 0x1ffb, 0x7fff0, 0x1ffc, 0x3ffc, 0x22,
    0x7ffd, 0x3, 0x23, 0x4, 0x24, 0x5, 0x25, 0x26,
    0x27, 0x6, 0x74, 0x75, 0x28, 0x29, 0x2a, 0x7,
    0x2b, 0x76, 0x2c, 0x8, 0x9, 0x2d, 0x77, 0x78,
    0x79, 0x7a, 0x7b, 0x7ffe, 0x7fc, 0x3ffd, 0x1ffd, 0xffffffc,
    0xfffe6, 0x3fffd2, 0xfffe7, 0xfffe8, 0x3fffd3, 0x3fffd4, 0x3fffd5, 0x7fffd9,
    0x3fffd6, 0x7fffda, 0x7fffdb, 0x7fffdc, 0x7fffdd, 0x7fffde, 0xffffeb, 0x7fffdf,
    0xffffec, 0xffffed, 0x3fffd7, 0x7fffe0, 0xffffee, 0x7fffe1, 0x7fffe2, 0x7fffe3,
    0x7fffe4, 0x1fffdc, 0x3fffd8, 0x7fffe5, 0x3fffd9, 0x7fffe6, 0x7fffe7, 0xffffef,
    0x3fffda, 0x1fffdd, 0xfffe9, 0x3fffdb, 0x3fffdc, 0x7fffe8, 0x7fffe9, 0x1fffde,
    0x7fffea, 0x3fffdd, 0x3fffde, 0xfffff0, 0x1fffdf, 0x3fffdf, 0x7fffeb, 0x7fffec,
    0x1fffe0, 0x1fffe1, 0x3fffe0, 0x1fffe2, 0x7fffed, 0x3fffe1, 0x7fffee, 0x7fffef,
    0xfffea, 0x3fffe2, 0x3fffe3, 0x3fffe4, 0x7ffff0, 0x3fffe5, 0x3fffe6, 0x7ffff1,
    0x3ffffe0, 0x3ffffe1, 0xfffeb, 0x7fff1, 0x3fffe7, 0x7ffff2, 0x3fffe8, 0x1ffffec,
    0x3ffffe2, 0x3ffffe3, 0x3ffffe4, 0x7ffffde, 0x7ffffdf, 0x3ffffe5, 0xfffff1, 0x1ffffed,
    0x7fff2, 0x1fffe3, 0x3ffffe6, 0x7ffffe0, 0x7ffffe1, 0x3ffffe7, 0x7ffffe2, 0xfffff2,
    0x1fffe4, 0x1fffe5, 0x3ffffe8, 0x3ffffe9, 0xffffffd, 0x7ffffe3, 0x7ffffe4, 0x7ffffe5,
    0xfffec, 0xfffff3, 0xfffed, 0x1fffe6, 0x3fffe9, 0x1fffe7, 0x1fffe8, 0x7ffff3,
    0x3fffea, 0x3fffeb, 0x1ffffee, 0x1ffffef, 0xfffff4, 0xfffff5, 0x3ffffea, 0x7ffff4,
    0x3ffffeb, 0x7ffffe6, 0x3ffffec, 0x3ffffed, 0x7ffffe7, 0x7ffffe8, 0x7ffffe9, 0x7ffffea,
    0x7ffffeb, 0xffffffe, 0x7ffffec, 0x7ffffed, 0x7ffffee, 0x7ffffef, 0x7fffff0, 0x3ffffee,
    0x3fffffff
  )

  /** The length of each code, in bits. */
  val Lengths: Array[Byte] = Array(
    13, 23, 28, 28, 28, 28, 28, 28, 28, 24, 30, 28, 28, 30, 28, 28,
    28, 28, 28, 28, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 28,
    6, 10, 10, 12, 13, 6, 8, 11, 10, 10, 8, 11, 8, 6, 6, 6,
    5, 5, 5, 6, 6, 6, 6, 6, 6, 6, 7, 8, 15, 6, 12, 10,
    13, 6, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7,
    7, 7, 7, 7, 7, 7, 7, 7, 8, 7, 8, 13, 19, 13, 14, 6,
    15, 5, 6, 5, 6, 5, 6, 6, 6, 5, 7, 7, 6, 6, 6, 5,
    6, 7, 6, 5, 5, 6, 7, 7, 7, 7, 7, 15, 11, 14, 13, 28,
    20, 22, 20, 20, 22, 22, 22, 23, 22, 23, 23, 23, 23, 23, 24, 23,
    24, 24, 22, 23, 24, 23, 23, 23, 23, 21, 22, 23, 22, 23, 23, 24,
    22, 21, 20, 22, 22, 23, 23, 21, 23, 22, 22, 24, 21, 22, 23, 23,
    21, 21, 22, 21, 23, 22, 23, 23, 20, 22, 22, 22, 23, 22, 22, 23,
    26, 26, 20, 19, 22, 23, 22, 25, 26, 26, 26, 27, 27, 26, 24, 25,
    19, 21, 26, 27, 27, 26, 27, 24, 21, 21, 26, 26, 28, 27, 27, 27,
    20, 24, 20, 21, 22, 21, 21, 23, 22, 22, 25, 25, 24, 24, 26, 23,
    26, 27, 26, 26, 27, 27, 27, 27, 27, 28, 27, 27, 27, 27, 27, 26,
    30
  )

  final val Eos = 256

  // The decoding tree: node 0 is the root. For an inner node, child(2n + bit)
  // is the next node; a leaf is stored as -(symbol + 1).
  private val child: Array[Int] =
    val c = new Array[Int](2 * 512)
    var nodes = 1
    var sym = 0
    while sym <= Eos do
      var node = 0
      var i = Lengths(sym) - 1
      while i >= 0 do
        val bit = (Codes(sym) >>> i) & 1
        val slot = 2 * node + bit
        if i == 0 then c(slot) = -(sym + 1)
        else
          if c(slot) == 0 then
            c(slot) = nodes
            nodes += 1
          node = c(slot)
        i -= 1
      sym += 1
    c

  /** Decode `len` bytes of `src` from `off`, as ISO-8859-1 characters. */
  def decode(src: Array[Byte], off: Int, len: Int, sb: java.lang.StringBuilder): Unit =
    var node = 0
    var depth = 0 // bits since the last symbol
    var ones = true // whether those bits are all 1 (a prefix of EOS)
    var i = off
    val end = off + len
    while i < end do
      val b = src(i)
      var bit = 7
      while bit >= 0 do
        val v = (b >>> bit) & 1
        val next = child(2 * node + v)
        if next < 0 then
          val sym = -next - 1
          if sym == Eos then throw new HpackException("EOS in a Huffman-encoded string")
          sb.append(sym.toChar)
          node = 0
          depth = 0
          ones = true
        else
          node = next
          depth += 1
          ones &&= v == 1
        bit -= 1
      i += 1
    // RFC 7541 §5.2: padding is at most 7 bits, all 1
    if depth > 7 || !ones then throw new HpackException("invalid Huffman padding")

  /** The length of `s` (ISO-8859-1) once encoded, in bytes. */
  def encodedLength(s: String): Int =
    var bits = 0L
    var i = 0
    while i < s.length do
      bits += Lengths(s.charAt(i) & 0xff)
      i += 1
    ((bits + 7) / 8).toInt

  def encode(s: String, out: ByteBuilder): Unit =
    var acc = 0L // pending bits, right-aligned
    var n = 0 // number of pending bits
    var i = 0
    while i < s.length do
      val c = s.charAt(i) & 0xff
      acc = (acc << Lengths(c)) | (Codes(c) & 0xffffffffL)
      n += Lengths(c)
      while n >= 8 do
        n -= 8
        out += (acc >>> n).toInt
      i += 1
    if n > 0 then out += ((acc << (8 - n)) | (0xff >>> n)).toInt // pad with EOS bits

/** The static table and integer and string primitives of HPACK (RFC 7541). */
private[httpd] object Hpack:

  /** RFC 7541 Appendix A, 1-based. */
  val Static: Array[(String, String)] = Array(
    "" -> "",
    ":authority" -> "", ":method" -> "GET", ":method" -> "POST", ":path" -> "/",
    ":path" -> "/index.html", ":scheme" -> "http", ":scheme" -> "https", ":status" -> "200",
    ":status" -> "204", ":status" -> "206", ":status" -> "304", ":status" -> "400",
    ":status" -> "404", ":status" -> "500", "accept-charset" -> "",
    "accept-encoding" -> "gzip, deflate", "accept-language" -> "", "accept-ranges" -> "",
    "accept" -> "", "access-control-allow-origin" -> "", "age" -> "", "allow" -> "",
    "authorization" -> "", "cache-control" -> "", "content-disposition" -> "",
    "content-encoding" -> "", "content-language" -> "", "content-length" -> "",
    "content-location" -> "", "content-range" -> "", "content-type" -> "", "cookie" -> "",
    "date" -> "", "etag" -> "", "expect" -> "", "expires" -> "", "from" -> "", "host" -> "",
    "if-match" -> "", "if-modified-since" -> "", "if-none-match" -> "", "if-range" -> "",
    "if-unmodified-since" -> "", "last-modified" -> "", "link" -> "", "location" -> "",
    "max-forwards" -> "", "proxy-authenticate" -> "", "proxy-authorization" -> "",
    "range" -> "", "referer" -> "", "refresh" -> "", "retry-after" -> "", "server" -> "",
    "set-cookie" -> "", "strict-transport-security" -> "", "transfer-encoding" -> "",
    "user-agent" -> "", "vary" -> "", "via" -> "", "www-authenticate" -> ""
  )

  final val StaticSize = 61

  /** The first static index of each name. */
  val StaticName: Map[String, Int] =
    (1 to StaticSize).reverse.map(i => Static(i)._1 -> i).toMap

  /** The static index of each name-value pair that has a value. */
  val StaticPair: Map[(String, String), Int] =
    (1 to StaticSize).filter(i => Static(i)._2.nonEmpty).map(i => Static(i) -> i).toMap

  /** Overhead of an entry in the dynamic table (RFC 7541 §4.1). */
  final val EntryOverhead = 32

  def writeInt(out: ByteBuilder, first: Int, prefixBits: Int, value: Int): Unit =
    val max = (1 << prefixBits) - 1
    if value < max then out += (first | value)
    else
      out += (first | max)
      var v = value - max
      while v >= 128 do
        out += ((v & 0x7f) | 0x80)
        v >>>= 7
      out += v

  def writeString(out: ByteBuilder, s: String): Unit =
    val h = Huffman.encodedLength(s)
    if h < s.length then
      writeInt(out, 0x80, 7, h)
      Huffman.encode(s, out)
    else
      writeInt(out, 0, 7, s.length)
      var i = 0
      while i < s.length do
        out += s.charAt(i)
        i += 1

/** Decodes the header blocks of one connection (RFC 7541).
  *
  * @param maxTableSize the largest dynamic table the encoder may use: our
  *   SETTINGS_HEADER_TABLE_SIZE
  */
private[httpd] final class HpackDecoder(maxTableSize: Int = 4096):
  import Hpack.*

  // the dynamic table, newest first: a ring buffer
  private var names = new Array[String](16)
  private var values = new Array[String](16)
  private var head = 0 // index of the newest entry
  private var count = 0
  private var tableSize = 0 // in the sense of §4.1
  private var tableLimit = maxTableSize

  private var buf: Array[Byte] = Array.emptyByteArray
  private var pos = 0
  private var end = 0
  private val sb = new java.lang.StringBuilder

  /** Decode a complete header block, calling `field` for each field in
    * order.
    */
  def decode(block: Array[Byte], off: Int, len: Int)(field: (String, String) => Unit): Unit =
    buf = block
    pos = off
    end = off + len
    var start = true // size updates are only allowed at the start (§4.2)
    while pos < end do
      val b = buf(pos) & 0xff
      if (b & 0x80) != 0 then // indexed field (§6.1)
        val i = readInt(7)
        if i == 0 then throw new HpackException("index 0")
        field(name(i), value(i))
        start = false
      else if (b & 0xc0) == 0x40 then // literal with incremental indexing (§6.2.1)
        val (n, v) = literal(6)
        insert(n, v)
        field(n, v)
        start = false
      else if (b & 0xe0) == 0x20 then // dynamic table size update (§6.3)
        if !start then throw new HpackException("table size update after a field")
        val size = readInt(5)
        if size > maxTableSize then throw new HpackException("table size update too large")
        tableLimit = size
        evict(0)
      else // literal without indexing, or never indexed (§6.2.2, §6.2.3)
        val (n, v) = literal(4)
        field(n, v)
        start = false
    buf = Array.emptyByteArray

  private def literal(prefixBits: Int): (String, String) =
    val i = readInt(prefixBits)
    val n = if i == 0 then readString() else name(i)
    (n, readString())

  private def readInt(prefixBits: Int): Int =
    val max = (1 << prefixBits) - 1
    var v = buf(pos) & max
    pos += 1
    if v < max then return v
    var shift = 0
    var b = 0
    while
      if pos == end then throw new HpackException("truncated integer")
      b = buf(pos) & 0xff
      pos += 1
      if shift > 21 then throw new HpackException("integer too large")
      v += (b & 0x7f) << shift
      shift += 7
      (b & 0x80) != 0
    do ()
    if v < 0 then throw new HpackException("integer too large")
    v

  private def readString(): String =
    if pos == end then throw new HpackException("truncated string")
    val huffman = (buf(pos) & 0x80) != 0
    val len = readInt(7)
    if len > end - pos then throw new HpackException("truncated string")
    val s =
      if huffman then
        sb.setLength(0)
        Huffman.decode(buf, pos, len, sb)
        sb.toString
      else new String(buf, pos, len, java.nio.charset.StandardCharsets.ISO_8859_1)
    pos += len
    s

  private def entry(i: Int): Int =
    val d = i - StaticSize - 1 // 0: newest
    if d >= count then throw new HpackException(s"index $i out of range")
    (head + d) % names.length

  private def name(i: Int): String =
    if i <= StaticSize then Static(i)._1 else names(entry(i))

  private def value(i: Int): String =
    if i <= StaticSize then Static(i)._2 else values(entry(i))

  private def insert(n: String, v: String): Unit =
    val size = n.length + v.length + EntryOverhead
    evict(size)
    // an entry larger than the table empties it, and is not added (§4.4)
    if size <= tableLimit then
      if count == names.length then grow()
      head = (head - 1 + names.length) % names.length
      names(head) = n
      values(head) = v
      count += 1
      tableSize += size

  /** Evict entries until `room` more fits. */
  private def evict(room: Int): Unit =
    while count > 0 && tableSize + room > tableLimit do
      val last = (head + count - 1) % names.length
      tableSize -= names(last).length + values(last).length + EntryOverhead
      names(last) = null
      values(last) = null
      count -= 1

  private def grow(): Unit =
    val n = new Array[String](names.length * 2)
    val v = new Array[String](names.length * 2)
    var i = 0
    while i < count do
      n(i) = names((head + i) % names.length)
      v(i) = values((head + i) % names.length)
      i += 1
    names = n
    values = v
    head = 0

/** Encodes the header blocks of one connection.
  *
  * Doesn't use the dynamic table: fields are sent as static table entries or
  * literals without indexing, so the encoder has no state to keep in step with
  * the peer's decoder, except for the table size update that starts the first
  * block.
  */
private[httpd] final class HpackEncoder:
  import Hpack.*

  private var first = true

  /** Start a header block. */
  def begin(out: ByteBuilder): Unit =
    if first then
      // the dynamic table is unused: say so, whatever SETTINGS_HEADER_TABLE_SIZE
      // the peer sets later (§4.2)
      writeInt(out, 0x20, 5, 0)
      first = false

  def field(out: ByteBuilder, name: String, value: String): Unit =
    StaticPair.get((name, value)) match
      case Some(i) => writeInt(out, 0x80, 7, i)
      case None =>
        // never index fields that could be guessed, see §7.1.3
        val flags = if name == "set-cookie" || name == "authorization" then 0x10 else 0
        StaticName.get(name) match
          case Some(i) => writeInt(out, flags, 4, i)
          case None =>
            writeInt(out, flags, 4, 0)
            writeString(out, name)
        writeString(out, value)
