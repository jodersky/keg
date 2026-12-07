package keg.httpd

import utest.*
import java.io.{ByteArrayInputStream, EOFException, InputStream}
import java.nio.channels.Channels
import java.nio.charset.StandardCharsets.ISO_8859_1
import scala.concurrent.duration.*

object HeadParserTest extends TestSuite:

  /** Returns at most `chunk` bytes per read, to exercise buffer boundaries. */
  class TrickleStream(data: Array[Byte], chunk: Int) extends InputStream:
    private val in = new ByteArrayInputStream(data)
    def read(): Int = in.read()
    override def read(b: Array[Byte], off: Int, len: Int): Int =
      in.read(b, off, math.min(len, chunk))

  def input(raw: String, bufferSize: Int = 8192, chunk: Int = Int.MaxValue) =
    BufferedInput(
      Channels.newChannel(TrickleStream(raw.getBytes(ISO_8859_1), chunk)),
      IoGuard.unchecked(),
      bufferSize
    )

  def parser(
    maxRequestLineSize: Int = 8192,
    maxHeaderSize: Int = 16384,
    maxHeaderCount: Int = 100
  ) = HeadParser(maxRequestLineSize, maxHeaderSize, maxHeaderCount)

  def parse(raw: String): RequestHead = parser().parseRequest(input(raw))

  /** Parse with many buffer layouts; all must give the same result. */
  def parseAll(raw: String): RequestHead =
    val reference = parse(raw)
    for bufferSize <- Seq(1, 2, 3, 7, 64); chunk <- Seq(1, 5, Int.MaxValue) do
      val result = parser().parseRequest(input(raw, bufferSize, chunk))
      assert(result == reference)
    reference

  def status(raw: String, p: HeadParser = parser()): Int =
    assertThrows[RequestHeadException](p.parseRequest(input(raw))).status

  def get(headers: String*): String =
    "GET / HTTP/1.1\r\nhost: x\r\n" + headers.map(_ + "\r\n").mkString + "\r\n"

  val tests = Tests:

    test("valid"):
      test("simple"):
        val h = parseAll("GET /a?b=c HTTP/1.1\r\nHost: example.com\r\n\r\n")
        assert(h.method == "GET")
        assert(h.target == "/a?b=c")
        assert(h.version == "HTTP/1.1")
        assert(h.headers == Headers.of("host" -> "example.com"))
        assert(h.framing == Framing.Length(0))
        assert(h.keepAlive)
        assert(!h.expectContinue)

      test("names lowercased, lookups ignore case"):
        val h = parseAll(get("Content-Type: text/plain", "X-CUSTOM: A"))
        assert(h.headers.get("content-type") == Some("text/plain"))
        assert(h.headers.get("CONTENT-TYPE") == Some("text/plain"))
        assert(h.headers.get("x-custom") == Some("A"))
        h.headers.foreach((name, _) => assert(name == name.toLowerCase))

      test("values trimmed, inner whitespace kept"):
        val h = parseAll(get("a: \t one  two \t "))
        assert(h.headers.get("a") == Some("one  two"))

      test("empty value"):
        assert(parseAll(get("a:")).headers.get("a") == Some(""))

      test("repeated fields keep order"):
        val h = parseAll(get("a: 1", "b: 2", "a: 3"))
        assert(h.headers.getAll("a") == Seq("1", "3"))

      test("obs-text preserved byte for byte"):
        val h = parseAll(get("a: caféÿ"))
        assert(h.headers.get("a") == Some("caféÿ"))

      test("methods are case-sensitive tokens"):
        assert(parseAll("get / HTTP/1.1\r\nhost: x\r\n\r\n").method == "get")
        assert(parseAll("M-SEARCH * HTTP/1.1\r\nhost: x\r\n\r\n").method == "M-SEARCH")

      test("target forms"):
        assert(parseAll("OPTIONS * HTTP/1.1\r\nhost: x\r\n\r\n").target == "*")
        assert(parseAll("GET http://a/b HTTP/1.1\r\nhost: a\r\n\r\n").target == "http://a/b")
        assert(parseAll("CONNECT a:443 HTTP/1.1\r\nhost: a\r\n\r\n").target == "a:443")

      test("leading empty lines ignored"):
        assert(parseAll("\r\n\r\n" + get()).method == "GET")

      test("HTTP/1.0 without host"):
        val h = parseAll("GET / HTTP/1.0\r\n\r\n")
        assert(h.version == "HTTP/1.0")
        assert(!h.keepAlive)

      test("higher minor version treated as 1.1"):
        assert(parseAll("GET / HTTP/1.9\r\nhost: x\r\n\r\n").version == "HTTP/1.1")

      test("pipelined requests"):
        val in = input(get() + "POST /p HTTP/1.1\r\nhost: x\r\ncontent-length: 0\r\n\r\n", 5)
        val p = parser()
        assert(p.parseRequest(in).method == "GET")
        assert(p.parseRequest(in).method == "POST")
        assert(p.parseRequest(in) == null)

      test("bytes after head stay buffered"):
        val in = input(get("content-length: 3") + "abc")
        parser().parseRequest(in)
        val body = new Array[Byte](3)
        assert(in.read(body, 0, 3) == 3)
        assert(new String(body, ISO_8859_1) == "abc")

    test("eof"):
      test("before request"):
        assert(parse("") == null)
        assert(parse("\r\n") == null)
      test("mid request"):
        for i <- 1 until get().length - 1 do
          assertThrows[EOFException](parse(get().take(i)))

    test("malformed"):
      test("bare LF"):
        assert(status("GET / HTTP/1.1\nhost: x\r\n\r\n") == 400)
        assert(status("GET / HTTP/1.1\r\nhost: x\n\r\n") == 400)
        assert(status("GET / HTTP/1.1\r\nhost: x\r\n\n") == 400)
        assert(status("GET / HTTP/1.1\r\nhost: x\na: b\r\n\r\n") == 400)
      test("bare CR"):
        assert(status("GET / HTTP/1.1\rhost: x\r\n\r\n") == 400)
        assert(status(get("a: b\rc: d")) == 400)
        assert(status("GET / HTTP/1.1\r\nhost: x\r\n\rX") == 400)
      test("request line"):
        assert(status("GET  / HTTP/1.1\r\nhost: x\r\n\r\n") == 400)
        assert(status("GET /  HTTP/1.1\r\nhost: x\r\n\r\n") == 400)
        assert(status(" GET / HTTP/1.1\r\nhost: x\r\n\r\n") == 400)
        assert(status("GET\t/ HTTP/1.1\r\nhost: x\r\n\r\n") == 400)
        assert(status("GE(T / HTTP/1.1\r\nhost: x\r\n\r\n") == 400)
        assert(status("GET /é HTTP/1.1\r\nhost: x\r\n\r\n") == 400)
        assert(status("GET /\u0000 HTTP/1.1\r\nhost: x\r\n\r\n") == 400)
        assert(status("GET / HTTP/1.1 \r\nhost: x\r\n\r\n") == 400)
      test("HTTP/0.9"):
        assert(status("GET /\r\n\r\n") == 400)
      test("version"):
        assert(status("GET / http/1.1\r\nhost: x\r\n\r\n") == 400)
        assert(status("GET / HTTP/1.1x\r\nhost: x\r\n\r\n") == 400)
        assert(status("GET / HTTP/11\r\nhost: x\r\n\r\n") == 400)
        assert(status("GET / HTTP/2.0\r\nhost: x\r\n\r\n") == 505)
        assert(status("GET / HTTP/0.9\r\nhost: x\r\n\r\n") == 505)
      test("whitespace before colon"):
        assert(status(get("content-length : 0")) == 400)
        assert(status(get("content-length\t: 0")) == 400)
      test("obs-fold"):
        assert(status(get("a: b", " c")) == 400)
        assert(status(get("a: b", "\tc")) == 400)
      test("whitespace before first field"):
        assert(status("GET / HTTP/1.1\r\n host: x\r\n\r\n") == 400)
      test("invalid name"):
        assert(status(get(": b")) == 400)
        assert(status(get("a b: c")) == 400)
        assert(status(get("aé: c")) == 400)
        assert(status(get("a(b): c")) == 400)
      test("invalid value"):
        assert(status(get("a: b\u0000c")) == 400)
        assert(status(get("a: b\u0001c")) == 400)
        assert(status(get("a: b\u007fc")) == 400)
        assert(status(get("a: b\u000bc")) == 400)

    test("limits"):
      test("request line"):
        val p = parser(maxRequestLineSize = 32)
        val target = "/" + "a" * 16 // line is exactly 32 bytes
        assert(p.parseRequest(input(s"GET $target HTTP/1.1\r\nhost: x\r\n\r\n")) != null)
        assert(status(s"GET ${target}a HTTP/1.1\r\nhost: x\r\n\r\n", p) == 414)
        assert(status("GET /" + "a" * 100000, p) == 414)
      test("header size"):
        val p = parser(maxHeaderSize = 64)
        val fields = "host: x\r\n" + "a: " + "b" * 50 + "\r\n" // 64 bytes, + final CRLF
        assert(status(s"GET / HTTP/1.1\r\n$fields\r\n", p) == 431)
        assert(status("GET / HTTP/1.1\r\na: " + "b" * 100000, p) == 431)
      test("header size, exact"):
        val fields = "host: x\r\n" + "\r\n" // 11 bytes
        assert(parser(maxHeaderSize = 11).parseRequest(input("GET / HTTP/1.1\r\n" + fields)) != null)
        assert(status("GET / HTTP/1.1\r\n" + fields, parser(maxHeaderSize = 10)) == 431)
      test("header count"):
        val p = parser(maxHeaderCount = 3)
        assert(p.parseRequest(input(get("a: 1", "b: 2"))) != null)
        assert(status(get("a: 1", "b: 2", "c: 3"), p) == 431)
      test("empty lines"):
        assert(status("\r\n" * 10 + get()) == 400)

    test("framing"):
      test("content-length"):
        assert(parseAll(get("content-length: 42")).framing == Framing.Length(42))
        assert(parseAll(get("content-length: 0")).framing == Framing.Length(0))
        assert(parseAll(get("content-length: 007")).framing == Framing.Length(7))
        assert(parseAll(get("content-length: 999999999999999999")).framing ==
          Framing.Length(999999999999999999L))
      test("invalid content-length"):
        for v <- Seq("", "-1", "+1", "1.0", "0x10", "1 2", "1,1", "42, 42", "a",
            "9999999999999999999", "99999999999999999999999999") do
          assert(status(get(s"content-length: $v")) == 400)
      test("duplicate content-length"):
        assert(status(get("content-length: 1", "content-length: 1")) == 400)
        assert(status(get("content-length: 1", "content-length: 2")) == 400)
      test("chunked"):
        assert(parseAll(get("transfer-encoding: chunked")).framing == Framing.Chunked)
        assert(parseAll(get("transfer-encoding: CHUNKED")).framing == Framing.Chunked)
        assert(parseAll(get("transfer-encoding: , chunked ,")).framing == Framing.Chunked)
      test("content-length and transfer-encoding"):
        assert(status(get("content-length: 3", "transfer-encoding: chunked")) == 400)
        assert(status(get("transfer-encoding: chunked", "content-length: 3")) == 400)
      test("chunked not last"):
        assert(status(get("transfer-encoding: chunked, gzip")) == 400)
        assert(status(get("transfer-encoding: gzip")) == 400)
        assert(status(get("transfer-encoding: chunked", "transfer-encoding: gzip")) == 400)
        assert(status(get("transfer-encoding: ")) == 400)
        assert(status(get("transfer-encoding: xchunked")) == 400)
        assert(status(get("transfer-encoding: chunked;a=b")) == 400)
      test("chunked twice"):
        assert(status(get("transfer-encoding: chunked, chunked")) == 400)
        assert(status(get("transfer-encoding: chunked", "transfer-encoding: chunked")) == 400)
      test("unsupported coding"):
        assert(status(get("transfer-encoding: gzip, chunked")) == 501)
        assert(status(get("transfer-encoding: gzip", "transfer-encoding: chunked")) == 501)
      test("transfer-encoding in HTTP/1.0"):
        assert(status("POST / HTTP/1.0\r\ntransfer-encoding: chunked\r\n\r\n") == 400)

    test("host"):
      assert(status("GET / HTTP/1.1\r\n\r\n") == 400)
      assert(status(get("host: y")) == 400)
      assert(status("GET / HTTP/1.0\r\nhost: a\r\nhost: b\r\n\r\n") == 400)

    test("keep-alive"):
      assert(parseAll(get()).keepAlive)
      assert(!parseAll(get("connection: close")).keepAlive)
      assert(!parseAll(get("connection: Keep-Alive, CLOSE")).keepAlive)
      assert(!parseAll(get("connection: upgrade", "connection: close")).keepAlive)
      assert(parseAll(get("connection: upgrade")).keepAlive)
      assert(!parseAll("GET / HTTP/1.0\r\n\r\n").keepAlive)
      assert(parseAll("GET / HTTP/1.0\r\nconnection: keep-alive\r\n\r\n").keepAlive)
      assert(!parseAll("GET / HTTP/1.0\r\nconnection: keep-alive, close\r\n\r\n").keepAlive)

    test("expect"):
      assert(parseAll(get("expect: 100-continue")).expectContinue)
      assert(parseAll(get("expect: 100-Continue")).expectContinue)
      assert(status(get("expect: something")) == 417)
      // ignored for HTTP/1.0
      assert(!parseAll("GET / HTTP/1.0\r\nexpect: 100-continue\r\n\r\n").expectContinue)
      assert(!parseAll("GET / HTTP/1.0\r\nexpect: something\r\n\r\n").expectContinue)

    test("trailers"):
      val in = input("a: 1\r\nB: 2\r\n\r\nnext")
      val p = parser()
      assert(p.parseFields(in) == Headers.of("a" -> "1", "b" -> "2"))
      assert(in.read() == 'n')
      assert(p.parseFields(input("\r\n")) == Headers.empty)

    test("deadline"):
      val in = input(get())
      in.setDeadline(System.nanoTime() - 1)
      assertThrows[java.net.SocketTimeoutException](parser().parseRequest(in))

    // A blocked read is aborted by the watchdog once the guard expires.
    def blockedRead(setup: BufferedInput => Unit): (Throwable, Long) =
      val (source, sink) = TestSockets.pair()
      val guard = IoGuard("read", () => source.close())
      val watchdog = Watchdog(5.millis)
      watchdog.register(guard)
      try
        sink.write(java.nio.ByteBuffer.wrap("GET".getBytes)) // partial request
        val in = BufferedInput(source, guard)
        setup(in)
        val t0 = System.nanoTime()
        val e = assertThrows[java.net.SocketTimeoutException](parser().parseRequest(in))
        (e, (System.nanoTime() - t0) / 1_000_000)
      finally
        watchdog.stop()
        sink.close()
        source.close()

    test("idle timeout aborts a blocked read"):
      val (e, millis) = blockedRead(_.setIdleTimeout(50))
      assert(e.getMessage.contains("read"))
      assert(millis >= 50 && millis < 2000)

    test("deadline aborts a blocked read"):
      val (_, millis) = blockedRead(_.setDeadline(System.nanoTime() + 50_000_000L))
      assert(millis >= 40 && millis < 2000)

    test("idle timeout is per read"):
      val (source, sink) = TestSockets.pair()
      val guard = IoGuard("read", () => source.close())
      val watchdog = Watchdog(5.millis)
      watchdog.register(guard)
      try
        val in = BufferedInput(source, guard, bufferSize = 1)
        in.setIdleTimeout(100)
        val writer = Thread.ofVirtual().start: () =>
          for b <- get().getBytes(ISO_8859_1) do
            Thread.sleep(5) // the whole request takes longer than 100ms
            sink.write(java.nio.ByteBuffer.wrap(Array(b)))
        assert(parser().parseRequest(in).method == "GET")
        writer.join()
      finally
        watchdog.stop()
        sink.close()
        source.close()

    test("Headers.of validates"):
      assertThrows[IllegalArgumentException](Headers.of("a b" -> "c"))
      assertThrows[IllegalArgumentException](Headers.of("" -> "c"))
      assertThrows[IllegalArgumentException](Headers.of("a" -> "b\r\nc: d"))
      assertThrows[IllegalArgumentException](Headers.of("a" -> "Ā"))
      assert(Headers.of("A-B" -> "c").get("a-b") == Some("c"))
