package keg.httpd
package http1

import keg.httpd.exchange.*

import utest.*
import java.io.{IOException, InputStream}
import java.net.{InetSocketAddress, SocketTimeoutException}
import java.nio.charset.StandardCharsets.ISO_8859_1
import scala.concurrent.duration.*
import HeadParserTest.{TrickleStream, input, parser}

object BodyTest extends TestSuite:

  def readAll(s: InputStream): String =
    new String(s.readAllBytes(), ISO_8859_1)

  def chunked(raw: String, max: Long = Long.MaxValue, bufferSize: Int = 8192, chunk: Int = Int.MaxValue) =
    ChunkedInputStream(input(raw, bufferSize, chunk), parser(), max)

  /** Read a chunked body with many buffer layouts; all must agree. */
  def readChunked(raw: String): (String, Headers) =
    val results =
      for bufferSize <- Seq(1, 3, 64, 8192); chunk <- Seq(1, 4, Int.MaxValue) yield
        val s = chunked(raw, bufferSize = bufferSize, chunk = chunk)
        val body = readAll(s)
        assert(s.complete)
        (body, s.trailers)
    assert(results.distinct.size == 1)
    results.head

  def malformed(raw: String): Unit =
    val s = chunked(raw)
    assertThrows[MalformedRequestException](readAll(s))
    assert(s.broken)

  class Exchange(raw: String, maxBodySize: Long = 1024, timeout: Duration = 10.seconds):
    val in = input(raw, 16)
    val p = parser()
    var continues = 0
    val head = p.parseRequest(in)
    val request = Http1Source.request(
      head, in, p, maxBodySize, timeout, DataRate.Off,
      InetSocketAddress("127.0.0.1", 1234), None,
      () => continues += 1
    )
    def finish(maxDrain: Long = 1024) =
      request.finish(maxDrain, System.nanoTime() + 10_000_000_000L)
    /** The request that follows on the connection. */
    def next() = p.parseRequest(in)

  def post(headers: String*)(body: String): String =
    "POST / HTTP/1.1\r\nhost: x\r\n" + headers.map(_ + "\r\n").mkString + "\r\n" + body

  val nextRequest = "GET /next HTTP/1.1\r\nhost: x\r\n\r\n"

  val tests = Tests:

    test("fixed length"):
      test("reads exactly the body"):
        val in = input("hello world", 4)
        val s = FixedLengthInputStream(in, 5)
        assert(readAll(s) == "hello")
        assert(s.complete)
        assert(s.read() == -1)
        assert(in.read() == ' ')
      test("truncated"):
        val s = FixedLengthInputStream(input("abc"), 5)
        assertThrows[ConnectionClosedException](readAll(s))
        assert(s.broken)
        assertThrows[IOException](s.read())
      test("readNBytes"):
        // small bodies are read into an array of their size, larger ones by
        // InputStream's own loop: both must read exactly the body
        for length <- Seq(0, 1, 5, BodyInputStream.SmallBody, BodyInputStream.SmallBody + 1, 50000) do
          val data = "y" * length
          val in = input(data + "NEXT", 7)
          val s = FixedLengthInputStream(in, length)
          assert(readAll(s) == data)
          assert(s.complete)
          assert(in.read() == 'N')
        // fewer bytes than the body: the rest stays
        val s = FixedLengthInputStream(input("hello world"), 11)
        assert(new String(s.readNBytes(5), ISO_8859_1) == "hello")
        assert(readAll(s) == " world")
      test("closed"):
        val s = FixedLengthInputStream(input("abc"), 3)
        s.close()
        assertThrows[IOException](s.read())

    test("chunked"):
      test("simple"):
        val (body, trailers) = readChunked("5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n")
        assert(body == "hello world")
        assert(trailers == Headers.empty)
      test("hex sizes"):
        val data = "x" * 0x1a
        assert(readChunked(s"1A\r\n$data\r\n0\r\n\r\n")._1 == data)
        assert(readChunked(s"001a\r\n$data\r\n0\r\n\r\n")._1 == data)
      test("extensions ignored"):
        assert(readChunked("3;a=b\r\nabc\r\n0;c\r\n\r\n")._1 == "abc")
        assert(readChunked("3 ;a=\"b c\"\r\nabc\r\n0\t;c\r\n\r\n")._1 == "abc")
      test("trailers"):
        val (body, trailers) = readChunked("3\r\nabc\r\n0\r\nX-Checksum: 42\r\nb: 1\r\n\r\n")
        assert(body == "abc")
        assert(trailers == Headers.of("x-checksum" -> "42", "b" -> "1"))
      test("empty"):
        assert(readChunked("0\r\n\r\n") == ("", Headers.empty))
      test("does not read past the end"):
        val in = input("3\r\nabc\r\n0\r\n\r\nNEXT", 2)
        assert(readAll(ChunkedInputStream(in, parser(), 100)) == "abc")
        assert(in.read() == 'N')

      test("malformed"):
        test("size"):
          malformed("\r\nabc\r\n0\r\n\r\n")
          malformed("x\r\nabc\r\n0\r\n\r\n")
          malformed("-3\r\nabc\r\n0\r\n\r\n")
          malformed("+3\r\nabc\r\n0\r\n\r\n")
          malformed("0x3\r\nabc\r\n0\r\n\r\n")
          malformed(" 3\r\nabc\r\n0\r\n\r\n")
          malformed("3 3\r\nabc\r\n0\r\n\r\n")
          malformed("3,\r\nabc\r\n0\r\n\r\n")
        test("too many digits"):
          malformed("1000000000000000\r\n")
          malformed("0" * 1000 + "3\r\nabc\r\n0\r\n\r\n")
        test("line endings"):
          malformed("3\nabc\r\n0\r\n\r\n")
          malformed("3\rabc\r\n0\r\n\r\n")
          malformed("3;a\nabc\r\n0\r\n\r\n")
          malformed("3;a\rb\r\nabc\r\n0\r\n\r\n")
        test("data terminator"):
          malformed("3\r\nabcd\r\n0\r\n\r\n")
          malformed("3\r\nabc\n0\r\n\r\n")
          malformed("3\r\nabcXX0\r\n\r\n")
          malformed("3\r\nab\r\n0\r\n\r\n")
        test("extensions"):
          malformed("3;a\u0000\r\nabc\r\n0\r\n\r\n")
          malformed("3;a\u007f\r\nabc\r\n0\r\n\r\n")
          malformed("3;" + "a" * 5000 + "\r\nabc\r\n0\r\n\r\n")
          malformed("3" + " " * 5000 + ";a\r\nabc\r\n0\r\n\r\n")
        test("trailers"):
          malformed("0\r\nbad trailer\r\n\r\n")
          malformed("0\r\na: b\n\r\n")
          malformed("0\r\n a: b\r\n\r\n")
        test("truncated"):
          val raw = "3\r\nabc\r\n0\r\na: b\r\n\r\n"
          for i <- 0 until raw.length do
            val s = chunked(raw.take(i))
            assertThrows[ConnectionClosedException](readAll(s))

      test("too large"):
        test("checked before reading data"):
          // the stream must fail on the chunk header, without the data being there
          val s = chunked("3\r\nabc\r\n100\r\n", max = 10)
          val buf = new Array[Byte](10)
          assert(s.read(buf, 0, 10) == 3)
          assertThrows[PayloadTooLargeException](s.read(buf, 0, 10))
          assert(s.broken)
        test("exact limit"):
          assert(readAll(chunked("3\r\nabc\r\n2\r\nde\r\n0\r\n\r\n", max = 5)) == "abcde")
          assertThrows[PayloadTooLargeException](
            readAll(chunked("3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n", max = 5))
          )

    test("request"):
      test("fixed body, then next request"):
        val ex = Exchange(post("content-length: 5")("hello") + nextRequest)
        assert(readAll(ex.request.body()) == "hello")
        assert(ex.finish())
        assert(ex.next().target == "/next")

      test("chunked body and trailers"):
        val ex = Exchange(post("transfer-encoding: chunked")("3\r\nabc\r\n0\r\nt: 1\r\n\r\n"))
        val body = ex.request.body()
        assertThrows[IllegalStateException](ex.request.trailers())
        assert(readAll(body) == "abc")
        assert(ex.request.trailers() == Headers.of("t" -> "1"))

      test("no body"):
        val ex = Exchange(post()("") + nextRequest)
        assert(readAll(ex.request.body()) == "")
        assert(ex.request.trailers() == Headers.empty)
        assert(ex.finish())
        assert(ex.next().target == "/next")

      test("body only once"):
        val ex = Exchange(post("content-length: 1")("a"))
        ex.request.body()
        assertThrows[IllegalStateException](ex.request.body())

      test("trailers before body"):
        val ex = Exchange(post("content-length: 1")("a"))
        assertThrows[IllegalStateException](ex.request.trailers())

      test("declared length too large"):
        val ex = Exchange(post("content-length: 2000", "expect: 100-continue")(""), maxBodySize = 1024)
        assertThrows[PayloadTooLargeException](ex.request.body())
        assert(ex.continues == 0)
        assert(!ex.finish())

      test("maxSize overrides default"):
        val ex = Exchange(post("content-length: 2000")("x" * 2000), maxBodySize = 10)
        assert(readAll(ex.request.body(maxSize = 2000)).length == 2000)

      test("chunked over limit"):
        val ex = Exchange(post("transfer-encoding: chunked")("800\r\n"), maxBodySize = 1024)
        val body = ex.request.body()
        assertThrows[PayloadTooLargeException](body.read())
        assert(!ex.finish())

      test("100-continue"):
        val ex = Exchange(post("content-length: 3", "expect: 100-continue")("abc"))
        assert(ex.continues == 0)
        val body = ex.request.body()
        assert(ex.continues == 1)
        assert(readAll(body) == "abc")

      test("100-continue not sent for empty body"):
        val ex = Exchange(post("content-length: 0", "expect: 100-continue")(""))
        ex.request.body()
        assert(ex.continues == 0)

      test("expect without body() closes"):
        val ex = Exchange(post("content-length: 3", "expect: 100-continue")("abc"))
        assert(!ex.finish())

      test("timeout"):
        val ex = Exchange(post("content-length: 100")("x" * 100))
        val body = ex.request.body(timeout = Duration.Zero)
        // bytes already buffered are returned, then the deadline applies
        assertThrows[SocketTimeoutException](readAll(body))
        assert(!ex.finish())

      test("drain"):
        test("unread small body"):
          val ex = Exchange(post("content-length: 5")("hello") + nextRequest)
          assert(ex.finish())
          assert(ex.next().target == "/next")
        test("partially read"):
          val ex = Exchange(post("transfer-encoding: chunked")("3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n") + nextRequest)
          ex.request.body().read()
          assert(ex.finish())
          assert(ex.next().target == "/next")
        test("closed stream is still drained"):
          val ex = Exchange(post("content-length: 5")("hello") + nextRequest)
          ex.request.body().close()
          assert(ex.finish())
          assert(ex.next().target == "/next")
        test("too large to drain"):
          assert(!Exchange(post("content-length: 5")("hello")).finish(maxDrain = 4))
          assert(!Exchange(post("transfer-encoding: chunked")("5\r\nhello\r\n0\r\n\r\n")).finish(maxDrain = 4))
        test("exactly the drain limit"):
          assert(Exchange(post("content-length: 5")("hello")).finish(maxDrain = 5))
          assert(Exchange(post("transfer-encoding: chunked")("5\r\nhello\r\n0\r\n\r\n")).finish(maxDrain = 5))
        test("malformed"):
          assert(!Exchange(post("transfer-encoding: chunked")("5\r\nhelloXX")).finish())
        test("truncated"):
          assert(!Exchange(post("content-length: 5")("hel")).finish())
