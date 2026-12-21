package keg.httpd

import keg.httpd.http1.{ChunkedInputStream, HeadParserTest, ResponseTest, ServerTunnel}
import keg.httpd.io.*
import utest.*
import java.io.{InputStream, OutputStream}
import java.net.{Socket, SocketTimeoutException, URI, UnixDomainSocketAddress}
import java.nio.channels.FileChannel
import java.nio.file.{Files, Path, StandardOpenOption}
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.util.concurrent.CountDownLatch
import scala.concurrent.duration.*

object ServerTest extends TestSuite:

  /** Echo the request: method, target and body. */
  val echo: (Request, Response) => Unit = (req, res) =>
    val body = req.body().readAllBytes()
    res.header("x-method", req.method())
    res.header("x-target", req.target())
    val out = res.body()
    out.write(body)
    out.close()

  def withServer[A](
    handler: (Request, Response) => Unit = echo,
    config: ServerConfig = ServerConfig()
  )(f: HttpServer => A): A =
    val server = HttpServer(handler, Seq(Listener.Tcp("127.0.0.1", 0)), config)
    server.start()
    try f(server)
    finally
      server.kill()
      assert(server.awaitTermination(5.seconds))

  extension (server: HttpServer)
    def port: Int = server.boundAddresses.head.asInstanceOf[java.net.InetSocketAddress].getPort
    def uri(path: String) = URI.create(s"http://127.0.0.1:${server.port}$path")

  /** A raw client connection. */
  trait RawClient:
    def in: InputStream
    def out: OutputStream
    def close(): Unit

    def send(s: String): Unit =
      out.write(s.getBytes(ISO_8859_1))
      out.flush()

    def readLine(): String =
      val sb = new StringBuilder
      var b = in.read()
      while b != '\n' && b != -1 do
        if b != '\r' then sb += b.toChar
        b = in.read()
      sb.result()

    /** Read one response: status line, headers (without date) and body
      * (content-length or chunked). Chunked bodies are read a byte at a time,
      * unless `readAhead` (when no response follows).
      */
    def readResponse(readAhead: Boolean = false): (String, Map[String, String], String) =
      val status = readLine()
      var headers = Map.empty[String, String]
      var line = readLine()
      while line.nonEmpty do
        val i = line.indexOf(':')
        headers += line.substring(0, i) -> line.substring(i + 1).trim
        line = readLine()
      val body =
        if headers.get("transfer-encoding").contains("chunked") then
          val s = ChunkedInputStream(
            BufferedInput(TestSockets.input(in), IoGuard.unchecked(), bufferSize = if readAhead then 65536 else 1),
            HeadParserTest.parser(),
            Long.MaxValue
          )
          new String(s.readAllBytes(), ISO_8859_1)
        else
          val n = headers.getOrElse("content-length", "0").toInt
          new String(in.readNBytes(n), ISO_8859_1)
      (status, headers - "date", body)

    def closed: Boolean = in.read() == -1

  class Client(port: Int) extends RawClient:
    val socket = Socket("127.0.0.1", port)
    socket.setSoTimeout(5000)
    val in: InputStream = socket.getInputStream
    val out: OutputStream = socket.getOutputStream
    def close(): Unit = socket.close()

  /** A client of a Unix domain socket. Reads don't time out. */
  class UnixClient(path: Path) extends RawClient:
    val socket = Platform.connectUnix(path)
    val in: InputStream = TestSockets.inputStream(socket)
    val out: OutputStream = TestSockets.outputStream(socket)
    def close(): Unit = socket.close()

  val tests = Tests:

    test("a running server keeps the process alive"):
      val server = HttpServer(echo, Seq(Listener.Tcp("127.0.0.1", 0)))
      server.start()
      val t = server.keepAlive.nn
      assert(!t.isDaemon && t.isAlive)
      server.stop()
      assert(server.awaitTermination(5.seconds))
      t.join(5000)
      assert(!t.isAlive)

    test("keep-alive and pipelining"):
      withServer(): server =>
        val c = Client(server.port)
        c.send("GET /1 HTTP/1.1\r\nhost: x\r\n\r\n")
        assert(c.readResponse()._2("x-target") == "/1")
        // two requests in one write
        c.send(
          "POST /2 HTTP/1.1\r\nhost: x\r\ncontent-length: 3\r\n\r\nabc" +
            "POST /3 HTTP/1.1\r\nhost: x\r\ntransfer-encoding: chunked\r\n\r\n2\r\nde\r\n0\r\n\r\n"
        )
        assert(c.readResponse() == ("HTTP/1.1 200 OK", Map("x-method" -> "POST", "x-target" -> "/2", "transfer-encoding" -> "chunked"), "abc"))
        assert(c.readResponse()._3 == "de")
        c.send("GET /4 HTTP/1.1\r\nhost: x\r\nconnection: close\r\n\r\n")
        val (_, headers, _) = c.readResponse()
        assert(headers("connection") == "close")
        assert(c.closed)

    test("HTTP/1.0"):
      withServer(): server =>
        val c = Client(server.port)
        c.send("GET / HTTP/1.0\r\n\r\n")
        assert(c.readResponse()._1 == "HTTP/1.1 200 OK")
        assert(c.closed)

    test("bad request"):
      withServer(): server =>
        val c = Client(server.port)
        c.send("GET / HTTP/1.1\r\nhost: x\r\ncontent-length: 1\r\ntransfer-encoding: chunked\r\n\r\n")
        val (status, headers, _) = c.readResponse()
        assert(status == "HTTP/1.1 400 Bad Request")
        assert(headers("connection") == "close")
        assert(c.closed)

    test("header timeout"):
      withServer(config = ServerConfig(headerTimeout = 200.millis)): server =>
        val c = Client(server.port)
        c.send("GET / HTTP/1.1\r\n")
        // trickling bytes doesn't extend a deadline
        for _ <- 1 to 3 do
          Thread.sleep(100)
          try c.send("x") catch case _: java.io.IOException => ()
        assert(c.readResponse()._1 == "HTTP/1.1 408 Request Timeout")
        assert(c.closed)

    test("idle timeout"):
      withServer(config = ServerConfig(idleTimeout = 200.millis)): server =>
        val c = Client(server.port)
        val start = System.nanoTime()
        assert(c.closed)
        assert((System.nanoTime() - start) / 1_000_000 >= 150)

    test("errors"):
      test("handler exception"):
        withServer((_, _) => throw RuntimeException("boom")): server =>
          val c = Client(server.port)
          c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(c.readResponse()._1 == "HTTP/1.1 500 Internal Server Error")
          assert(c.closed)

      test("body too large"):
        withServer(config = ServerConfig(maxBodySize = 10)): server =>
          val c = Client(server.port)
          c.send("POST / HTTP/1.1\r\nhost: x\r\ntransfer-encoding: chunked\r\n\r\n20\r\n")
          assert(c.readResponse()._1 == "HTTP/1.1 413 Content Too Large")
          assert(c.closed)

      test("body timeout"):
        withServer(config = ServerConfig(bodyTimeout = 200.millis)): server =>
          val c = Client(server.port)
          c.send("POST / HTTP/1.1\r\nhost: x\r\ncontent-length: 10\r\n\r\nabc")
          assert(c.readResponse()._1 == "HTTP/1.1 408 Request Timeout")
          assert(c.closed)

      test("handler's own timeout"):
        // e.g. a call to another service: the server's fault, not the client's
        withServer((_, _) => throw SocketTimeoutException("upstream")): server =>
          val c = Client(server.port)
          c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(c.readResponse()._1 == "HTTP/1.1 500 Internal Server Error")
          assert(c.closed)

      test("incomplete response"):
        withServer((_, res) => res.header("a", "b")): server =>
          val c = Client(server.port)
          c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(c.readResponse()._1 == "HTTP/1.1 500 Internal Server Error")
          assert(c.closed)

      // the client is gone: the handler sees ConnectionClosedException, which
      // the server doesn't log as an error
      def failure(handler: (Request, Response) => Unit)(client: Client => Unit): Throwable =
        val failed = java.util.concurrent.CompletableFuture[Throwable]()
        val h: (Request, Response) => Unit = (req, res) =>
          try handler(req, res)
          catch
            case e: Throwable =>
              failed.complete(e)
              throw e
        withServer(h): server =>
          client(Client(server.port))
          failed.get(5, java.util.concurrent.TimeUnit.SECONDS)

      test("client closes during the response"):
        val e = failure { (_, res) =>
          val out = res.body()
          val chunk = new Array[Byte](64 * 1024)
          for _ <- 1 to 10_000 do out.write(chunk) // until the connection fails
        } { c =>
          c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
          c.close()
        }
        assert(e.isInstanceOf[ConnectionClosedException])

      test("client closes during the request body"):
        val e = failure((req, _) => req.body().readAllBytes()) { c =>
          c.send("POST / HTTP/1.1\r\nhost: x\r\ncontent-length: 10\r\n\r\nabc")
          c.socket.shutdownOutput()
        }
        assert(e.isInstanceOf[ConnectionClosedException])

    test("100-continue"):
      withServer(): server =>
        val c = Client(server.port)
        c.send("POST / HTTP/1.1\r\nhost: x\r\ncontent-length: 5\r\nexpect: 100-continue\r\n\r\n")
        assert(c.readLine() == "HTTP/1.1 100 Continue")
        assert(c.readLine() == "")
        c.send("hello")
        assert(c.readResponse()._3 == "hello")

    test("100-continue refused"):
      withServer(config = ServerConfig(maxBodySize = 3)): server =>
        val c = Client(server.port)
        c.send("POST / HTTP/1.1\r\nhost: x\r\ncontent-length: 5\r\nexpect: 100-continue\r\n\r\n")
        assert(c.readResponse()._1 == "HTTP/1.1 413 Content Too Large")
        assert(c.closed)

    test("unread body"):
      val ignore: (Request, Response) => Unit = (_, res) => res.body().close()
      test("small body is drained"):
        withServer(ignore): server =>
          val c = Client(server.port)
          c.send("POST / HTTP/1.1\r\nhost: x\r\ncontent-length: 3\r\n\r\nabcGET / HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(c.readResponse()._1 == "HTTP/1.1 200 OK")
          assert(c.readResponse()._1 == "HTTP/1.1 200 OK")
      test("large body closes"):
        withServer(ignore, ServerConfig(maxDrainSize = 2)): server =>
          val c = Client(server.port)
          c.send("POST / HTTP/1.1\r\nhost: x\r\ncontent-length: 3\r\n\r\nabc")
          assert(c.readResponse()._1 == "HTTP/1.1 200 OK")
          assert(c.closed)
      test("the response to a rejected body isn't lost"):
        // closing with the rest of the body unread would reset the connection,
        // and with it the response the client hasn't read yet
        withServer(config = ServerConfig(maxBodySize = 10)): server =>
          for _ <- 1 to 20 do
            val c = Client(server.port)
            c.send("POST / HTTP/1.1\r\nhost: x\r\ncontent-length: 262144\r\n\r\n" + "x" * 262144)
            assert(c.readResponse()._1 == "HTTP/1.1 413 Content Too Large")
            assert(c.closed)
            c.close()

    test("connection limit"):
      withServer(config = ServerConfig(maxConnections = 1)): server =>
        val c1 = Client(server.port)
        c1.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
        c1.readResponse()
        // c2 is queued in the backlog, and not served while c1 is open
        val c2 = Client(server.port)
        c2.socket.setSoTimeout(300)
        c2.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
        assertThrows[SocketTimeoutException](c2.in.read())
        c1.close()
        c2.socket.setSoTimeout(5000)
        assert(c2.readResponse()._1 == "HTTP/1.1 200 OK")

    test("graceful stop"):
      val entered = CountDownLatch(1)
      val release = CountDownLatch(1)
      val handler: (Request, Response) => Unit = (_, res) =>
        entered.countDown()
        release.await()
        res.body().close()
      val server = HttpServer(handler, Seq(Listener.Tcp("127.0.0.1", 0)))
      server.start()
      val idle = Client(server.port)
      val busy = Client(server.port)
      busy.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
      entered.await()
      server.stop()
      assert(idle.closed)
      assert(!server.awaitTermination(100.millis))
      release.countDown()
      val (status, headers, _) = busy.readResponse()
      assert(status == "HTTP/1.1 200 OK")
      assert(headers("connection") == "close")
      assert(busy.closed)
      assert(server.awaitTermination(5.seconds))
      assertThrows[java.io.IOException](Socket("127.0.0.1", server.port).getInputStream.read())

    test("kill"):
      val entered = CountDownLatch(1)
      val server = HttpServer((_, _) => { entered.countDown(); Thread.sleep(60_000) }, Seq(Listener.Tcp("127.0.0.1", 0)))
      server.start()
      val c = Client(server.port)
      c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
      entered.await()
      server.kill()
      assert(server.awaitTermination(5.seconds))
      assert(c.closed)

    test("unix domain socket"):
      val dir = Files.createTempDirectory("httpd-test")
      val path = dir.resolve("s.sock")
      try
        val handler: (Request, Response) => Unit = (req, res) =>
          res.header("x-remote", req.remoteAddress().getClass.getSimpleName)
          echo(req, res)
        val server = HttpServer(handler, Seq(Listener.Unix(path)))
        server.start()
        try
          assert(server.boundAddresses == Seq(UnixDomainSocketAddress.of(path)))
          val c = UnixClient(path)
          c.send("POST /a HTTP/1.1\r\nhost: x\r\ncontent-length: 3\r\n\r\nabc")
          val (status, headers, body) = c.readResponse()
          assert(status == "HTTP/1.1 200 OK")
          assert(headers("x-remote") == "UnixDomainSocketAddress")
          assert(body == "abc")
          // keep-alive
          c.send("GET /b HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(c.readResponse()._2("x-target") == "/b")
          c.close()

          // a second server can't take over a live socket
          val other = HttpServer(handler, Seq(Listener.Unix(path)))
          val e = assertThrows[java.net.BindException](other.start())
          assert(e.getMessage.contains("in use"))
          assert(other.awaitTermination(1.second))
        finally
          server.kill()
          assert(server.awaitTermination(5.seconds))
        assert(!Files.exists(path)) // deleted on stop
      finally
        Files.deleteIfExists(path)
        Files.delete(dir)

    test("unix domain socket, existing files"):
      val dir = Files.createTempDirectory("httpd-test")
      val path = dir.resolve("s.sock")
      try
        // a stale socket (its server is gone) is replaced
        Platform.listenUnix(path, 1).close()
        assert(Files.exists(path))
        val server = HttpServer(echo, Seq(Listener.Unix(path)))
        server.start()
        server.kill()
        assert(server.awaitTermination(5.seconds))

        // anything else is left alone
        Files.writeString(path, "precious")
        val s2 = HttpServer(echo, Seq(Listener.Unix(path)))
        assertThrows[java.net.BindException](s2.start())
        assert(Files.readString(path) == "precious")
      finally
        Files.deleteIfExists(path)
        Files.delete(dir)

    test("listeners on several addresses"):
      val dir = Files.createTempDirectory("httpd-test")
      val path = dir.resolve("s.sock")
      try
        val server = HttpServer(echo, Seq(Listener.Tcp("127.0.0.1", 0), Listener.Unix(path)))
        server.start()
        try
          val c1 = Client(server.port)
          c1.send("GET /tcp HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(c1.readResponse()._2("x-target") == "/tcp")
          val c2 = UnixClient(path)
          c2.send("GET /unix HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(c2.readResponse()._2("x-target") == "/unix")
        finally
          server.kill()
          assert(server.awaitTermination(5.seconds))
      finally
        Files.deleteIfExists(path)
        Files.delete(dir)

    test("large file"):
      // larger than socket buffers, so that sendfile takes several rounds
      val size = 8 * 1024 * 1024
      val path = Files.createTempFile("httpd-test", ".bin")
      try
        val data = new Array[Byte](size)
        java.util.Random(42).nextBytes(data)
        Files.write(path, data)
        val handler: (Request, Response) => Unit = (req, res) =>
          val fc = FileChannel.open(path, StandardOpenOption.READ)
          try
            if req.target() == "/fixed" then res.contentLength(size)
            val out = res.body()
            out.transferFrom(fc, 0, size)
            out.close()
          finally fc.close()
        withServer(handler): server =>
          for target <- Seq("/fixed", "/chunked") do
            val c = Client(server.port)
            c.send(s"GET $target HTTP/1.1\r\nhost: x\r\nconnection: close\r\n\r\n")
            val (status, _, body) = c.readResponse(readAhead = true)
            c.close()
            assert(status == "HTTP/1.1 200 OK")
            assert(java.util.Arrays.equals(body.getBytes(ISO_8859_1), data))
      finally Files.delete(path)

    test("minimum rates"):
      /** Send a POST with a body of `n` bytes, one byte every `interval`. */
      def trickle(port: Int, n: Int, interval: FiniteDuration): Client =
        val c = Client(port)
        c.send(s"POST / HTTP/1.1\r\nhost: x\r\ncontent-length: $n\r\n\r\n")
        Thread.ofVirtual().start: () =>
          try
            for _ <- 1 to n do
              Thread.sleep(interval.toMillis)
              c.send("x")
          catch case _: java.io.IOException => () // cut off
        c

      /** Runs `f` in the handler, and returns what it returned or threw. */
      def handled(config: ServerConfig, client: Int => Any)(f: (Request, Response) => Any): Any =
        val result = new java.util.concurrent.CompletableFuture[Any]
        val handler: (Request, Response) => Unit = (req, res) =>
          try result.complete(f(req, res))
          catch case e: Throwable =>
            result.complete(e)
            throw e
        withServer(handler, config): server =>
          client(server.port)
          result.get(10, java.util.concurrent.TimeUnit.SECONDS)

      val slowBody = ServerConfig(minBodyRate = DataRate(1000, 200.millis), bodyTimeout = Duration.Inf)

      test("slow body is cut off"):
        val start = System.nanoTime()
        val r = handled(slowBody, trickle(_, 100, 50.millis)): (req, _) =>
          req.body().readAllBytes().length
        val elapsed = (System.nanoTime() - start) / 1_000_000
        r match
          case e: SocketTimeoutException => assert(e.getMessage.contains("rate below 1000 bytes/s"))
          case other => assert(other == "a timeout")
        assert(elapsed < 2000) // the whole body would take 5s

      test("per-request override"):
        val r = handled(slowBody, trickle(_, 10, 50.millis)): (req, res) =>
          val n = req.body(minRate = DataRate.Off).readAllBytes().length
          res.body().close()
          n
        assert(r == 10)

      test("slow reader is cut off"):
        val config = ServerConfig(minWriteRate = DataRate(10_000_000, 200.millis), writeTimeout = Duration.Inf)
        def neverReads(port: Int) = Client(port).send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
        val r = handled(config, neverReads): (_, res) =>
          val out = res.body()
          val chunk = new Array[Byte](64 * 1024)
          for _ <- 1 to 4096 do out.write(chunk) // 256 MiB
          out.close()
        r match
          case e: SocketTimeoutException => assert(e.getMessage.contains("write rate below"))
          case other => assert(other == "a timeout")

    test("tunnel"):
      /** Echo everything the client sends, until it ends its side. */
      val echoTunnel: (Request, Response) => Unit = (req, res) =>
        res.header("x-protocol", req.upgradeProtocol().getOrElse("none"))
        val t = res.tunnel()
        val buf = new Array[Byte](1024)
        var n = t.in.read(buf)
        while n != -1 do
          t.out.write(buf, 0, n)
          t.out.flush()
          n = t.in.read(buf)
        t.out.close()

      def readN(c: Client, n: Int) = new String(c.in.readNBytes(n), ISO_8859_1)

      test("half-close is bounded by the write timeout"):
        // with TLS, half-closing writes close_notify, which blocks if the
        // client doesn't read
        val released = new java.util.concurrent.CountDownLatch(1)
        val guard = IoGuard("write", () => released.countDown())
        val watchdog = Watchdog(5.millis)
        watchdog.register(guard)
        try
          val tunnel = ServerTunnel(
            BufferedInput(TestSockets.input(java.io.ByteArrayInputStream(Array.emptyByteArray))),
            ConnectionOutput(ResponseTest.Sink(), guard),
            guard,
            Duration.Inf,
            100.millis,
            () => released.await(),
            () => (),
            _ => ()
          )
          // on a thread: without the bound, close() never returns
          val result = java.util.concurrent.LinkedBlockingQueue[Any]()
          Thread.ofVirtual().start: () =>
            result.put(try tunnel.out.close() catch case e: Throwable => e)
          assert(result.poll(3, java.util.concurrent.TimeUnit.SECONDS).isInstanceOf[SocketTimeoutException])
        finally
          released.countDown()
          watchdog.stop()

      test("upgrade"):
        withServer(echoTunnel): server =>
          val c = Client(server.port)
          // data right after the request must not be lost
          c.send("GET / HTTP/1.1\r\nhost: x\r\nconnection: Upgrade\r\nupgrade: echo\r\n\r\nhello")
          val (status, headers, _) = c.readResponse()
          assert(status == "HTTP/1.1 101 Switching Protocols")
          assert(headers == Map("x-protocol" -> "echo", "connection" -> "upgrade", "upgrade" -> "echo"))
          assert(readN(c, 5) == "hello")
          c.send("world")
          assert(readN(c, 5) == "world")
          c.socket.shutdownOutput()
          assert(c.closed)

      test("connect"):
        withServer(echoTunnel): server =>
          val c = Client(server.port)
          c.send("CONNECT example.com:443 HTTP/1.1\r\nhost: example.com:443\r\n\r\n")
          val (status, headers, _) = c.readResponse()
          assert(status == "HTTP/1.1 200 OK")
          assert(headers == Map("x-protocol" -> "none")) // no framing headers
          c.send("ping")
          assert(readN(c, 4) == "ping")

      test("upgrade ignored without connection: upgrade, or in HTTP/1.0"):
        val handler: (Request, Response) => Unit = (req, res) =>
          res.header("x-protocol", req.upgradeProtocol().getOrElse("none"))
          res.contentLength(0)
          res.body().close()
        withServer(handler): server =>
          val c = Client(server.port)
          c.send("GET / HTTP/1.1\r\nhost: x\r\nupgrade: echo\r\n\r\n")
          assert(c.readResponse()._2("x-protocol") == "none")
          c.send("GET / HTTP/1.0\r\nconnection: upgrade, keep-alive\r\nupgrade: echo\r\n\r\n")
          assert(c.readResponse()._2("x-protocol") == "none")

      test("refused"):
        val result = new java.util.concurrent.LinkedBlockingQueue[Throwable]
        val handler: (Request, Response) => Unit = (_, res) =>
          try res.tunnel()
          catch case e: Throwable =>
            result.put(e)
            throw e
        withServer(handler): server =>
          val c = Client(server.port)
          c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(c.readResponse()._1 == "HTTP/1.1 500 Internal Server Error")
          assert(result.take().getMessage.contains("not an upgrade"))
          val d = Client(server.port)
          d.send("POST / HTTP/1.1\r\nhost: x\r\nconnection: upgrade\r\nupgrade: echo\r\ncontent-length: 3\r\n\r\nabc")
          assert(d.readResponse()._1 == "HTTP/1.1 500 Internal Server Error")
          assert(result.take().getMessage.contains("body"))

      test("read timeout"):
        val result = new java.util.concurrent.CompletableFuture[Throwable]
        val handler: (Request, Response) => Unit = (_, res) =>
          val t = res.tunnel()
          t.readTimeout(100.millis)
          try t.in.read()
          catch case e: Throwable => result.complete(e)
        withServer(handler): server =>
          val c = Client(server.port)
          c.send("GET / HTTP/1.1\r\nhost: x\r\nconnection: upgrade\r\nupgrade: echo\r\n\r\n")
          assert(c.readResponse()._1 == "HTTP/1.1 101 Switching Protocols")
          val e = result.get(5, java.util.concurrent.TimeUnit.SECONDS)
          assert(e.isInstanceOf[SocketTimeoutException])
          assert(c.closed)

      test("shutdown hooks"):
        val opened = CountDownLatch(1)
        val handler: (Request, Response) => Unit = (_, res) =>
          val t = res.tunnel()
          t.readTimeout(Duration.Inf)
          // a protocol on top ends its session on shutdown
          t.onShutdown: () =>
            t.out.write("bye".getBytes(ISO_8859_1))
            t.out.close()
          opened.countDown()
          while t.in.read() != -1 do ()
        val server = HttpServer(handler, Seq(Listener.Tcp("127.0.0.1", 0)))
        server.start()
        val c = Client(server.port)
        c.send("GET / HTTP/1.1\r\nhost: x\r\nconnection: upgrade\r\nupgrade: echo\r\n\r\n")
        assert(c.readResponse()._1 == "HTTP/1.1 101 Switching Protocols")
        opened.await()
        server.stop()
        assert(readN(c, 3) == "bye")
        assert(!server.awaitTermination(100.millis)) // the handler is still reading
        c.socket.shutdownOutput()
        assert(server.awaitTermination(5.seconds))
