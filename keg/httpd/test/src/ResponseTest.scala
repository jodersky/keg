package keg.httpd

import utest.*
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, EOFException, IOException}
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.{FileChannel, GatheringByteChannel}
import java.nio.file.{Files, StandardOpenOption}
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.util.concurrent.CountDownLatch
import scala.concurrent.duration.*

object ResponseTest extends TestSuite:

  /** A channel that collects what is written, and the size of each write
    * (a gathering write counts as one).
    */
  class Sink extends GatheringByteChannel:
    val bytes = new ByteArrayOutputStream()
    val writes = collection.mutable.ArrayBuffer.empty[Int]
    private var open = true
    private def take(src: ByteBuffer): Int =
      val n = src.remaining
      val a = new Array[Byte](n)
      src.get(a)
      bytes.write(a)
      n
    def write(src: ByteBuffer): Int =
      val n = take(src)
      writes += n
      n
    def write(srcs: Array[ByteBuffer], offset: Int, length: Int): Long =
      var n = 0L
      for i <- offset until offset + length do n += take(srcs(i))
      writes += n.toInt
      n
    def write(srcs: Array[ByteBuffer]): Long = write(srcs, 0, srcs.length)
    def isOpen = open
    def close() = open = false

  class Fixture(
    isHead: Boolean = false,
    http11: Boolean = true,
    keepAlive: Boolean = true,
    // the head (~85 bytes with the date) and body data until the first send
    bufferSize: Int = 128
  ):
    val sink = Sink()
    val bytes = sink.bytes
    val guard = IoGuard.unchecked("write")
    val res = ServerResponse(
      ConnectionOutput(sink, guard, bufferSize),
      guard, isHead, http11, keepAlive, 10.seconds
    )
    /** Output, without the date header (tested separately). */
    def output: String = bytes.toString(ISO_8859_1).replaceFirst("date: [^\r]*\r\n", "")
    def head: String = output.substring(0, output.indexOf("\r\n\r\n") + 4)
    def rawBody: String = output.substring(output.indexOf("\r\n\r\n") + 4)

    /** Decode a chunked body with the request-side parser. */
    def chunkedBody: (String, Headers) =
      val s = ChunkedInputStream(HeadParserTest.input(rawBody), HeadParserTest.parser(), Long.MaxValue)
      val body = new String(s.readAllBytes(), ISO_8859_1)
      assert(s.complete)
      (body, s.trailers)

    def send(data: String): Unit =
      val out = res.body()
      out.write(data.getBytes(ISO_8859_1))
      out.close()

  val tests = Tests:

    test("framing"):
      test("small body is chunked, in one write"):
        val f = Fixture()
        f.res.header("Content-Type", "text/plain")
        f.send("hello")
        assert(f.output == "HTTP/1.1 200 OK\r\ncontent-type: text/plain\r\ntransfer-encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n")
        assert(f.sink.writes.size == 1)
        assert(f.res.finish())

      test("empty body"):
        val f = Fixture()
        f.res.status(204)
        f.res.body().close()
        assert(f.output == "HTTP/1.1 204 No Content\r\n\r\n")
        val g = Fixture()
        g.res.body().close()
        assert(g.output == "HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n0\r\n\r\n")
        val h = Fixture()
        h.res.contentLength(0)
        h.res.body().close()
        assert(h.output == "HTTP/1.1 200 OK\r\ncontent-length: 0\r\n\r\n")

      test("large body is chunked"):
        val f = Fixture()
        val data = (1 to 100).mkString(",")
        val out = f.res.body()
        for c <- data.grouped(7) do out.write(c.getBytes(ISO_8859_1))
        out.close()
        assert(f.head == "HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n")
        assert(f.chunkedBody == (data, Headers.empty))
        assert(f.res.finish())

      test("single large write is chunked"):
        val f = Fixture()
        f.send("x" * 100)
        assert(f.chunkedBody._1 == "x" * 100)

      test("flush commits to chunked"):
        val f = Fixture()
        val out = f.res.body()
        out.write("hi".getBytes(ISO_8859_1))
        out.flush()
        assert(f.output == "HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n2\r\nhi\r\n")
        out.close()
        assert(f.chunkedBody == ("hi", Headers.empty))

      test("declared length"):
        val f = Fixture()
        f.res.contentLength(100)
        f.send("x" * 100)
        assert(f.output == "HTTP/1.1 200 OK\r\ncontent-length: 100\r\n\r\n" + "x" * 100)
        assert(f.res.finish())

      test("HTTP/1.0"):
        test("declared length keeps the connection"):
          val f = Fixture(http11 = false)
          f.res.contentLength(5)
          f.send("hello")
          assert(f.head == "HTTP/1.1 200 OK\r\ncontent-length: 5\r\nconnection: keep-alive\r\n\r\n")
          assert(f.res.finish())
        test("small body is close-delimited"):
          val f = Fixture(http11 = false)
          f.send("hello")
          assert(f.output == "HTTP/1.1 200 OK\r\n\r\nhello")
          assert(!f.res.finish())
        test("large body is close-delimited"):
          val f = Fixture(http11 = false)
          f.send("x" * 100)
          assert(f.output == "HTTP/1.1 200 OK\r\n\r\n" + "x" * 100)
          assert(!f.res.finish())
        test("client without keep-alive"):
          val f = Fixture(http11 = false, keepAlive = false)
          f.res.contentLength(5)
          f.send("hello")
          assert(f.head == "HTTP/1.1 200 OK\r\ncontent-length: 5\r\n\r\n")
          assert(!f.res.finish())

    test("declared length enforced"):
      test("overflow"):
        val f = Fixture()
        f.res.contentLength(3)
        val out = f.res.body()
        out.write("abc".getBytes(ISO_8859_1))
        assertThrows[IOException](out.write('d'))
      test("underflow before anything was sent"):
        val f = Fixture()
        f.res.contentLength(10)
        val out = f.res.body()
        out.write("abc".getBytes(ISO_8859_1))
        assertThrows[IOException](out.close())
        assert(!f.res.finish())
        assert(f.head.startsWith("HTTP/1.1 500 "))
        assert(f.rawBody == "")
      test("underflow after head was sent"):
        val f = Fixture()
        f.res.contentLength(100)
        val out = f.res.body()
        out.write(("x" * 80).getBytes(ISO_8859_1)) // more than fits in the buffer
        assertThrows[IOException](out.close())
        assert(!f.res.finish())
        assert(f.output.startsWith("HTTP/1.1 200 OK\r\ncontent-length: 100\r\n"))

    test("no body"):
      test("HEAD sends declared length, discards body"):
        val f = Fixture(isHead = true)
        f.res.contentLength(5)
        f.send("hello")
        assert(f.output == "HTTP/1.1 200 OK\r\ncontent-length: 5\r\n\r\n")
        assert(f.res.finish())
      test("HEAD with unknown length"):
        val f = Fixture(isHead = true)
        f.send("x" * 100)
        assert(f.output == "HTTP/1.1 200 OK\r\n\r\n")
        assert(f.res.finish())
      test("HEAD without writing the body"):
        val f = Fixture(isHead = true)
        f.res.contentLength(1000)
        f.res.body().close()
        assert(f.output == "HTTP/1.1 200 OK\r\ncontent-length: 1000\r\n\r\n")
        assert(f.res.finish())
      test("204 never has a content length"):
        val f = Fixture()
        f.res.status(204)
        f.res.contentLength(5)
        f.send("hello")
        assert(f.output == "HTTP/1.1 204 No Content\r\n\r\n")
      test("304 keeps the content length"):
        val f = Fixture()
        f.res.status(304)
        f.res.contentLength(5)
        f.res.body().close()
        assert(f.output == "HTTP/1.1 304 Not Modified\r\ncontent-length: 5\r\n\r\n")

    test("connection close"):
      test("requested by the application"):
        val f = Fixture()
        f.res.closeConnection()
        f.res.contentLength(2)
        f.send("hi")
        assert(f.head == "HTTP/1.1 200 OK\r\ncontent-length: 2\r\nconnection: close\r\n\r\n")
        assert(!f.res.finish())
      test("requested by the client"):
        val f = Fixture(keepAlive = false)
        f.res.contentLength(2)
        f.send("hi")
        assert(f.head == "HTTP/1.1 200 OK\r\ncontent-length: 2\r\nconnection: close\r\n\r\n")
        assert(!f.res.finish())

    test("status"):
      val f = Fixture()
      f.res.status(299)
      f.res.body().close()
      assert(f.head.startsWith("HTTP/1.1 299 \r\n"))
      val g = Fixture()
      g.res.status(404, "Nope")
      g.res.body().close()
      assert(g.head.startsWith("HTTP/1.1 404 Nope\r\n"))
      for code <- Seq(100, 101, 199, 600, 0, -1) do
        assertThrows[IllegalArgumentException](Fixture().res.status(code))
      assertThrows[IllegalArgumentException](Fixture().res.status(200, "OK\r\nx: y"))

    test("date"):
      val f = Fixture()
      f.res.body().close()
      val raw = f.bytes.toString(ISO_8859_1)
      assert(raw.matches("(?s).*\r\ndate: [A-Z][a-z]{2}, \\d{2} [A-Z][a-z]{2} \\d{4} \\d{2}:\\d{2}:\\d{2} GMT\r\n.*"))
      val g = Fixture()
      g.res.header("Date", "custom")
      g.res.body().close()
      assert(g.bytes.toString(ISO_8859_1).split("date: ").length == 2)
      assert(g.bytes.toString(ISO_8859_1).contains("date: custom\r\n"))

    test("header validation"):
      val f = Fixture()
      for name <- Seq("Content-Length", "transfer-encoding", "CONNECTION") do
        assertThrows[IllegalArgumentException](f.res.header(name, "1"))
      for name <- Seq("", "a b", "a:b", "a\r\nb", "é") do
        assertThrows[IllegalArgumentException](f.res.header(name, "1"))
      for value <- Seq("a\r\nb: c", "a\nb", "a\rb", "a\u0000b", "Ā") do
        assertThrows[IllegalArgumentException](f.res.header("x", value))
      f.res.header("X", "a")
      f.res.header("x", "b")
      f.res.body().close()
      assert(f.head == "HTTP/1.1 200 OK\r\nx: a\r\nx: b\r\ntransfer-encoding: chunked\r\n\r\n")

    test("lifecycle"):
      test("frozen after body()"):
        val f = Fixture()
        f.res.body()
        assertThrows[IllegalStateException](f.res.status(201))
        assertThrows[IllegalStateException](f.res.header("a", "b"))
        assertThrows[IllegalStateException](f.res.contentLength(1))
        assertThrows[IllegalStateException](f.res.body())
      test("write after close"):
        val f = Fixture()
        val out = f.res.body()
        out.close()
        out.close() // idempotent
        assertThrows[IOException](out.write(1))
        assertThrows[IOException](out.flush())
      test("handler never called body()"):
        val f = Fixture()
        f.res.header("a", "b")
        assert(!f.res.finish())
        assert(f.output == "HTTP/1.1 500 Internal Server Error\r\ncontent-length: 0\r\nconnection: close\r\n\r\n")
      test("body not closed, nothing sent"):
        val f = Fixture()
        f.res.body().write('x')
        assert(!f.res.finish())
        assert(f.head.startsWith("HTTP/1.1 500 "))
      test("body not closed, head sent"):
        val f = Fixture()
        val out = f.res.body()
        out.write(("x" * 100).getBytes(ISO_8859_1))
        assert(!f.res.finish())
        // truncated: no last chunk
        assert(!f.output.endsWith("0\r\n\r\n"))
      test("sendError replaces an unsent response"):
        val f = Fixture()
        f.res.header("a", "b")
        f.res.body().write("partial".getBytes(ISO_8859_1))
        f.res.sendError(413)
        assert(f.output == "HTTP/1.1 413 Content Too Large\r\ncontent-length: 0\r\nconnection: close\r\n\r\n")
        assert(!f.res.finish())
      test("sendError after head was sent"):
        val f = Fixture()
        f.res.body().flush()
        assertThrows[IllegalStateException](f.res.sendError(500))

    test("trailers"):
      test("sent after chunked body"):
        val f = Fixture()
        val out = f.res.body()
        out.write(("x" * 100).getBytes(ISO_8859_1))
        f.res.trailer("X-Checksum", "42")
        out.close()
        assert(f.chunkedBody == ("x" * 100, Headers.of("x-checksum" -> "42")))
      test("force chunked for small body"):
        val f = Fixture()
        val out = f.res.body()
        out.write("hi".getBytes(ISO_8859_1))
        f.res.trailer("t", "1")
        out.close()
        assert(f.head == "HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n")
        assert(f.chunkedBody == ("hi", Headers.of("t" -> "1")))
      test("not allowed"):
        assertThrows[IllegalStateException](Fixture().res.trailer("t", "1")) // before body
        val f = Fixture()
        f.res.contentLength(1)
        f.res.body()
        assertThrows[IllegalStateException](f.res.trailer("t", "1"))
        val g = Fixture(http11 = false)
        g.res.body()
        assertThrows[IllegalStateException](g.res.trailer("t", "1"))
        val h = Fixture()
        h.res.body().close()
        assertThrows[IllegalStateException](h.res.trailer("t", "1"))
        val i = Fixture()
        i.res.body()
        assertThrows[IllegalArgumentException](i.res.trailer("t", "a\r\nb"))

    test("head larger than the buffer"):
      // The head is written separately, but the response is the same. (Chunk
      // boundaries may differ, as the buffer sizes do.)
      def run(bufferSize: Int)(f: Fixture => Unit): (String, Any) =
        val fixture = Fixture(bufferSize = bufferSize)
        f(fixture)
        assert(fixture.res.finish())
        val body =
          if fixture.head.contains("transfer-encoding: chunked") then fixture.chunkedBody
          else fixture.rawBody
        (fixture.head, body)
      def same(f: Fixture => Unit) = assert(run(32)(f) == run(1024)(f))
      same(_.send("hello"))
      same(_.send("x" * 100))
      same: f =>
        f.res.header("a", "b" * 100)
        f.send("x" * 100)
      same: f =>
        val out = f.res.body()
        out.write(("x" * 50).getBytes(ISO_8859_1))
        f.res.trailer("t", "1")
        out.flush()
        out.write(("y" * 10).getBytes(ISO_8859_1))
        out.close()

    test("socket writes"):
      // Counts the writes that reach the socket, below the connection's buffer.
      def writes(f: ServerResponse => Unit): Seq[Int] =
        val socket = Sink()
        val res = ServerResponse(
          ConnectionOutput(socket), IoGuard.unchecked(), false, true, true, 10.seconds
        )
        f(res)
        assert(res.finish())
        socket.writes.toSeq

      /** No small writes (e.g. a chunk header on its own), except the last. */
      def noSmallWrites(ws: Seq[Int]) =
        assert(ws.init.forall(_ >= ConnectionOutput.DefaultSize / 2))

      val data = ("x" * 100_000).getBytes(ISO_8859_1)

      test("small body in one write"):
        val ws = writes: res =>
          val out = res.body()
          out.write(data, 0, 100)
          out.close()
        assert(ws.size == 1)

      test("declared length"):
        val ws = writes: res =>
          res.contentLength(data.length)
          val out = res.body()
          out.write(data)
          out.close()
        noSmallWrites(ws)

      test("chunked, small writes"):
        val ws = writes: res =>
          val out = res.body()
          for i <- 0 until 1000 do out.write(data, i * 100, 100)
          out.close()
        noSmallWrites(ws)

      test("chunked, one large write"):
        val ws = writes: res =>
          val out = res.body()
          out.write(data)
          out.close()
        noSmallWrites(ws)

    test("transferFrom stream"):
      val data = (0 until 1000).map(i => ('a' + i % 26).toChar).mkString
      def stream = ByteArrayInputStream(data.getBytes(ISO_8859_1))

      test("chunked"):
        val f = Fixture()
        val out = f.res.body()
        assert(out.transferFrom(stream) == 1000)
        out.close()
        assert(f.head.contains("transfer-encoding: chunked"))
        assert(f.chunkedBody == (data, Headers.empty))
      test("fully buffered, in one write"):
        val f = Fixture(bufferSize = 2000)
        val out = f.res.body()
        assert(out.transferFrom(stream) == 1000)
        out.close()
        assert(f.chunkedBody == (data, Headers.empty))
        assert(f.sink.writes.size == 1)
      test("mixed with writes"):
        val f = Fixture()
        val out = f.res.body()
        out.write("<".getBytes(ISO_8859_1))
        out.transferFrom(stream)
        out.write(">".getBytes(ISO_8859_1))
        out.close()
        assert(f.chunkedBody._1 == "<" + data + ">")
      test("declared length"):
        val f = Fixture()
        f.res.contentLength(1000)
        val out = f.res.body()
        assert(out.transferFrom(stream) == 1000)
        out.close()
        assert(f.head.contains("content-length: 1000"))
        assert(f.rawBody == data)
        assert(f.res.finish())
      test("exceeds declared length"):
        val f = Fixture()
        f.res.contentLength(999)
        val out = f.res.body()
        assertThrows[IOException](out.transferFrom(stream))
        assert(!f.res.finish())
      test("HEAD reads nothing"):
        val f = Fixture(isHead = true)
        val in = stream
        val out = f.res.body()
        assert(out.transferFrom(in) == 0)
        out.close()
        assert(in.available() == 1000)
        assert(f.rawBody == "")

    test("transferFrom file"):
      val data = (0 until 1000).map(i => ('a' + i % 26).toChar).mkString
      def withFile[A](f: FileChannel => A): A =
        val path = Files.createTempFile("httpd-test", ".txt")
        try
          Files.write(path, data.getBytes(ISO_8859_1))
          val fc = FileChannel.open(path, StandardOpenOption.READ)
          try f(fc) finally fc.close()
        finally Files.delete(path)

      test("declared length"):
        val f = Fixture()
        f.res.contentLength(1010)
        val out = f.res.body()
        out.write("<<<<<".getBytes(ISO_8859_1))
        withFile(out.transferFrom(_, 0, 1000))
        out.write(">>>>>".getBytes(ISO_8859_1))
        out.close()
        assert(f.head.contains("content-length: 1010"))
        assert(f.rawBody == "<<<<<" + data + ">>>>>")
        assert(f.res.finish())
      test("range"):
        val f = Fixture()
        f.res.contentLength(20)
        val out = f.res.body()
        withFile(out.transferFrom(_, 10, 20))
        out.close()
        assert(f.rawBody == data.substring(10, 30))
      test("HTTP/1.0, delimited by close"):
        val f = Fixture(http11 = false)
        val out = f.res.body()
        withFile(out.transferFrom(_, 0, 1000))
        out.close()
        assert(f.rawBody == data)
      test("chunked"):
        val f = Fixture()
        val out = f.res.body()
        out.write("<".getBytes(ISO_8859_1))
        withFile(out.transferFrom(_, 0, 1000))
        out.close()
        assert(f.head.contains("transfer-encoding: chunked"))
        assert(f.chunkedBody == ("<" + data, Headers.empty))
      test("exceeds declared length"):
        val f = Fixture()
        f.res.contentLength(999)
        val out = f.res.body()
        assertThrows[IOException](withFile(out.transferFrom(_, 0, 1000)))
      test("short file"):
        for chunked <- Seq(true, false) do
          val f = Fixture()
          if !chunked then f.res.contentLength(2000)
          val out = f.res.body()
          assertThrows[EOFException](withFile(out.transferFrom(_, 0, 2000)))
          assert(!f.res.finish())
      test("HEAD"):
        val f = Fixture(isHead = true)
        f.res.contentLength(1000)
        val out = f.res.body()
        withFile(out.transferFrom(_, 0, 1000))
        out.close()
        assert(f.head.contains("content-length: 1000"))
        assert(f.rawBody == "")

    test("minimum write rate"):
      // a client that doesn't read: writes block until the channel is closed
      val released = new CountDownLatch(1)
      val stuck = new GatheringByteChannel:
        def write(src: ByteBuffer): Int =
          released.await()
          throw new IOException("socket closed")
        def write(srcs: Array[ByteBuffer], offset: Int, length: Int): Long =
          write(srcs(offset)).toLong
        def write(srcs: Array[ByteBuffer]): Long = write(srcs(0)).toLong
        def isOpen = true
        def close() = ()
      val guard = IoGuard("write", () => released.countDown())
      val watchdog = Watchdog(10.millis)
      watchdog.register(guard)
      try
        val res = ServerResponse(
          ConnectionOutput(stuck, guard, 256), guard, false, true, true, Duration.Inf,
          defaultMinWriteRate = DataRate(1000, 100.millis)
        )
        val out = res.body()
        val start = System.nanoTime()
        val e = assertThrows[SocketTimeoutException]:
          out.write(("x" * 400).getBytes(ISO_8859_1))
        val elapsed = (System.nanoTime() - start) / 1_000_000
        assert(e.getMessage.contains("rate below 1000 bytes/s"))
        // the write is credited with its ~500 bytes (head and data), so it
        // fails only after grace + 500 bytes / 1000 bytes/s
        assert(elapsed >= 450 && elapsed < 3000)
      finally watchdog.stop()

    test("write deadline"):
      test("expired before writing"):
        val guard = IoGuard.unchecked("write")
        val res = ServerResponse(ConnectionOutput(Sink(), guard, 256), guard, false, true, true, 10.seconds)
        res.writeTimeout(Duration.Zero)
        val out = res.body()
        assertThrows[SocketTimeoutException](out.write(("x" * 300).getBytes(ISO_8859_1)))
        assertThrows[IOException](out.write(1))
        assert(!res.finish())
      test("watchdog unblocks a stuck write"):
        val released = new CountDownLatch(1)
        // a socket whose peer doesn't read: blocks until closed
        val stuck = new GatheringByteChannel:
          def write(src: ByteBuffer): Int =
            released.await()
            throw new IOException("socket closed")
          def write(srcs: Array[ByteBuffer], offset: Int, length: Int): Long =
            write(srcs(offset)).toLong
          def write(srcs: Array[ByteBuffer]): Long = write(srcs(0)).toLong
          def isOpen = true
          def close() = ()
        val guard = IoGuard("write", () => released.countDown())
        val watchdog = Watchdog(10.millis)
        watchdog.register(guard)
        try
          val res = ServerResponse(ConnectionOutput(stuck, guard, 256), guard, false, true, true, 50.millis)
          val out = res.body()
          val start = System.nanoTime()
          assertThrows[SocketTimeoutException]:
            out.write(("x" * 300).getBytes(ISO_8859_1))
          val elapsed = (System.nanoTime() - start) / 1_000_000
          assert(elapsed >= 40 && elapsed < 2000)
          assert(!res.finish())
        finally watchdog.stop()
