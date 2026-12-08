package keg.httpd
package http2

import utest.*

object HpackTest extends TestSuite:

  def hex(s: String): Array[Byte] =
    s.filterNot(_.isWhitespace).grouped(2).map(Integer.parseInt(_, 16).toByte).toArray

  def decode(d: HpackDecoder, block: Array[Byte]): Seq[(String, String)] =
    val b = Seq.newBuilder[(String, String)]
    d.decode(block, 0, block.length)((n, v) => b += n -> v)
    b.result()

  val tests = Tests:

    // RFC 7541 Appendix C.4: requests, with Huffman coding, one connection
    test("requests"):
      val d = HpackDecoder()
      val r1 = decode(d, hex("8286 8441 8cf1 e3c2 e5f2 3a6b a0ab 90f4 ff"))
      assert(r1 == Seq(
        ":method" -> "GET", ":scheme" -> "http", ":path" -> "/",
        ":authority" -> "www.example.com"
      ))
      val r2 = decode(d, hex("8286 84be 5886 a8eb 1064 9cbf"))
      assert(r2 == Seq(
        ":method" -> "GET", ":scheme" -> "http", ":path" -> "/",
        ":authority" -> "www.example.com", "cache-control" -> "no-cache"
      ))
      val r3 = decode(d, hex("8287 85bf 4088 25a8 49e9 5ba9 7d7f 8925 a849 e95b b8e8 b4bf"))
      assert(r3 == Seq(
        ":method" -> "GET", ":scheme" -> "https", ":path" -> "/index.html",
        ":authority" -> "www.example.com", "custom-key" -> "custom-value"
      ))

    // RFC 7541 Appendix C.6: responses, with Huffman coding and evictions
    test("responses"):
      val d = HpackDecoder(maxTableSize = 256)
      val r1 = decode(d, hex(
        """4882 6402 5885 aec3 771a 4b61 96d0 7abe 9410 54d4 44a8 2005 9504 0b81 66e0 82a6
           2d1b ff6e 919d 29ad 1718 63c7 8f0b 97c8 e9ae 82ae 43d3"""
      ))
      assert(r1 == Seq(
        ":status" -> "302", "cache-control" -> "private",
        "date" -> "Mon, 21 Oct 2013 20:13:21 GMT", "location" -> "https://www.example.com"
      ))
      val r2 = decode(d, hex("4883 640e ffc1 c0bf"))
      assert(r2 == Seq(
        ":status" -> "307", "cache-control" -> "private",
        "date" -> "Mon, 21 Oct 2013 20:13:21 GMT", "location" -> "https://www.example.com"
      ))
      val r3 = decode(d, hex(
        """88c1 6196 d07a be94 1054 d444 a820 0595 040b 8166 e084 a62d 1bff c05a 839b d9ab
           77ad 94e7 821d d7f2 e6c7 b335 dfdf cd5b 3960 d5af 2708 7f36 72c1 ab27 0fb5 291f
           9587 3160 65c0 03ed 4ee5 b106 3d50 07"""
      ))
      assert(r3 == Seq(
        ":status" -> "200", "cache-control" -> "private",
        "date" -> "Mon, 21 Oct 2013 20:13:22 GMT", "location" -> "https://www.example.com",
        "content-encoding" -> "gzip",
        "set-cookie" -> "foo=ASDJKHQKBZXOQWEOPIUAXQWEOIU; max-age=3600; version=1"
      ))

    test("round trip"):
      val fields = Seq(
        ":status" -> "200", ":status" -> "418", "content-type" -> "text/plain",
        "x-custom" -> "", "x-bytes" -> (0 until 256).map(_.toChar).mkString,
        "set-cookie" -> "a=b", "date" -> "Sun, 06 Nov 1994 08:49:37 GMT"
      )
      val e = HpackEncoder()
      val d = HpackDecoder()
      for _ <- 1 to 2 do
        val out = ByteBuilder()
        e.begin(out)
        for (n, v) <- fields do e.field(out, n, v)
        assert(decode(d, out.toArray) == fields)

    test("errors"):
      def fails(block: String, d: HpackDecoder = HpackDecoder()) =
        assertThrows[HpackException](decode(d, hex(block)))
      fails("80") // index 0
      fails("be") // empty dynamic table
      fails("ff ff ff ff ff ff 0f") // integer overflow
      fails("41 85 f1e3") // truncated string
      fails("82 20") // size update after a field
      fails("3f e2 1f") // size update above the limit: 4097
      fails("41 81 ff") // Huffman padding longer than 7 bits
      fails("41 81 00") // padding not all 1s
      fails("41 84 ff ff ff ff") // EOS
