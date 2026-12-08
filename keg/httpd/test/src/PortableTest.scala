package keg.httpd

import keg.httpd.exchange.*
import utest.*
import java.nio.charset.StandardCharsets.US_ASCII

/** Code written out because Scala Native lacks the JDK version. */
object PortableTest extends TestSuite:
  val tests = Tests:
    test("http date"):
      assert(HttpDate.format(784111777L) == "Sun, 06 Nov 1994 08:49:37 GMT") // RFC 9110 §5.6.7
      assert(HttpDate.format(0L) == "Thu, 01 Jan 1970 00:00:00 GMT")
      assert(HttpDate.format(951782400L) == "Tue, 29 Feb 2000 00:00:00 GMT") // leap day
      assert(HttpDate.format(4102444799L) == "Thu, 31 Dec 2099 23:59:59 GMT")
      assert(HttpDate.format(-1L) == "Wed, 31 Dec 1969 23:59:59 GMT")

    test("sha-1"):
      def hex(s: String) =
        websocket.Sha1(s.getBytes(US_ASCII)).map(b => f"${b & 0xff}%02x").mkString
      // RFC 3174 and FIPS 180 test vectors
      assert(hex("abc") == "a9993e364706816aba3e25717850c26c9cd0d89d")
      assert(hex("") == "da39a3ee5e6b4b0d3255bfef95601890afd80709")
      assert(hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq") ==
        "84983e441c3bd26ebaae4aa1f95129e5e54670f1")
      assert(hex("a" * 1000) == "291e9a6c66994949b57ba5e650361e98fc36b1ba")
      // lengths around the padding boundary
      for n <- 50 to 70 do assert(hex("x" * n).length == 40)
