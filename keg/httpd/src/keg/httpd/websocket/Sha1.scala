package keg.httpd.websocket

/** SHA-1 (RFC 3174), for the websocket handshake only, where it is not used
  * for security. Written out because Scala Native lacks MessageDigest.
  */
private[httpd] object Sha1:
  def apply(message: Array[Byte]): Array[Byte] =
    var h0 = 0x67452301
    var h1 = 0xefcdab89
    var h2 = 0x98badcfe
    var h3 = 0x10325476
    var h4 = 0xc3d2e1f0

    // padding: 0x80, zeros, and the length in bits (big-endian), to a
    // multiple of 64 bytes
    val length = message.length
    val padded = new Array[Byte](((length + 8) / 64 + 1) * 64)
    System.arraycopy(message, 0, padded, 0, length)
    padded(length) = 0x80.toByte
    val bits = length.toLong * 8
    for i <- 0 until 8 do padded(padded.length - 1 - i) = (bits >>> (8 * i)).toByte

    val w = new Array[Int](80)
    var block = 0
    while block < padded.length do
      for i <- 0 until 16 do
        val j = block + i * 4
        w(i) = (padded(j) & 0xff) << 24 | (padded(j + 1) & 0xff) << 16 |
          (padded(j + 2) & 0xff) << 8 | (padded(j + 3) & 0xff)
      for i <- 16 until 80 do
        w(i) = Integer.rotateLeft(w(i - 3) ^ w(i - 8) ^ w(i - 14) ^ w(i - 16), 1)
      var a = h0
      var b = h1
      var c = h2
      var d = h3
      var e = h4
      for i <- 0 until 80 do
        val (f, k) =
          if i < 20 then ((b & c) | (~b & d), 0x5a827999)
          else if i < 40 then (b ^ c ^ d, 0x6ed9eba1)
          else if i < 60 then ((b & c) | (b & d) | (c & d), 0x8f1bbcdc)
          else (b ^ c ^ d, 0xca62c1d6)
        val t = Integer.rotateLeft(a, 5) + f + e + k + w(i)
        e = d
        d = c
        c = Integer.rotateLeft(b, 30)
        b = a
        a = t
      h0 += a
      h1 += b
      h2 += c
      h3 += d
      h4 += e
      block += 64

    val out = new Array[Byte](20)
    for (h, i) <- Seq(h0, h1, h2, h3, h4).zipWithIndex; j <- 0 until 4 do
      out(i * 4 + j) = (h >>> (24 - 8 * j)).toByte
    out
