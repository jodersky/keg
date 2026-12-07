package keg.httpd

import utest.*
import java.io.{InputStream, OutputStream}
import java.net.{Socket, SocketTimeoutException, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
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
    val server = HttpServer(handler, Seq(Listener("127.0.0.1", 0)), config)
    server.start()
    try f(server)
    finally
      server.kill()
      assert(server.awaitTermination(5.seconds))

  extension (server: HttpServer)
    def port: Int = server.boundAddresses.head.getPort
    def uri(path: String) = URI.create(s"http://127.0.0.1:${server.port}$path")

  /** A raw client socket. */
  class Client(port: Int):
    val socket = Socket("127.0.0.1", port)
    socket.setSoTimeout(5000)
    val in: InputStream = socket.getInputStream
    val out: OutputStream = socket.getOutputStream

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
      * (content-length or chunked).
      */
    def readResponse(): (String, Map[String, String], String) =
      val status = readLine()
      var headers = Map.empty[String, String]
      var line = readLine()
      while line.nonEmpty do
        val i = line.indexOf(':')
        headers += line.substring(0, i) -> line.substring(i + 1).trim
        line = readLine()
      val body =
        if headers.get("transfer-encoding").contains("chunked") then
          val s = ChunkedInputStream(BufferedInput(in, _ => ()), HeadParserTest.parser(), Long.MaxValue)
          new String(s.readAllBytes(), ISO_8859_1)
        else
          val n = headers.getOrElse("content-length", "0").toInt
          new String(in.readNBytes(n), ISO_8859_1)
      (status, headers - "date", body)

    def closed: Boolean = in.read() == -1

    def close(): Unit = socket.close()

  val client = HttpClient.newHttpClient()

  val tests = Tests:

    test("http client"):
      withServer(): server =>
        val get = client.send(HttpRequest.newBuilder(server.uri("/a?b=c")).build(), HttpResponse.BodyHandlers.ofString())
        assert(get.statusCode == 200)
        assert(get.headers.firstValue("x-target").get == "/a?b=c")
        assert(get.headers.firstValue("date").isPresent)

        val post = client.send(
          HttpRequest.newBuilder(server.uri("/")).POST(HttpRequest.BodyPublishers.ofString("hello")).build(),
          HttpResponse.BodyHandlers.ofString()
        )
        assert(post.body == "hello")

        val big = "x" * 100000
        val large = client.send(
          HttpRequest.newBuilder(server.uri("/")).POST(HttpRequest.BodyPublishers.ofString(big)).build(),
          HttpResponse.BodyHandlers.ofString()
        )
        assert(large.body == big)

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
        assert(c.readResponse() == ("HTTP/1.1 200 OK", Map("x-method" -> "POST", "x-target" -> "/2", "content-length" -> "3"), "abc"))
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

      test("incomplete response"):
        withServer((_, res) => res.header("a", "b")): server =>
          val c = Client(server.port)
          c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(c.readResponse()._1 == "HTTP/1.1 500 Internal Server Error")
          assert(c.closed)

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
      val server = HttpServer(handler, Seq(Listener("127.0.0.1", 0)))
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
      val server = HttpServer((_, _) => { entered.countDown(); Thread.sleep(60_000) }, Seq(Listener("127.0.0.1", 0)))
      server.start()
      val c = Client(server.port)
      c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
      entered.await()
      server.kill()
      assert(server.awaitTermination(5.seconds))
      assert(c.closed)
