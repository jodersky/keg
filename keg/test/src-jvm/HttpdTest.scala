package keg.main

import utest.*
import keg.model.{BodyOptions, Cookie, Data, HttpExchangeResponse, RawResponse, Request, Response, Ws, WsConnection, WsResponse}
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket}
import java.nio.ByteBuffer
import java.util.concurrent.{CompletionStage, LinkedBlockingQueue, TimeUnit}
import scala.concurrent.duration.*

/** keg's handlers on a bare httpd server: the conversions of `Httpd`. */
object HttpdTest extends TestSuite:

  def server(handler: Request => RawResponse) =
    keg.httpd.HttpServer(Httpd.handler(handler), Seq(keg.httpd.Listener.Tcp("127.0.0.1", 0)))

  def port(server: keg.httpd.HttpServer): Int =
    server.boundAddresses.head.asInstanceOf[java.net.InetSocketAddress].getPort

  def withServer[A](handler: Request => RawResponse)(f: Int => A): A =
    val s = server(handler)
    s.start()
    try f(port(s))
    finally
      s.kill()
      s.awaitTermination()

  val client = HttpClient.newHttpClient()

  def send(port: Int, path: String, build: HttpRequest.Builder => HttpRequest.Builder = identity) =
    val req = build(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path"))).build()
    client.send(req, HttpResponse.BodyHandlers.ofString())

  /** Collects what a JDK websocket client receives. */
  class WsListener extends WebSocket.Listener:
    val events = new LinkedBlockingQueue[Any]
    override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
      events.put(data.toString)
      ws.request(1)
      null
    override def onBinary(ws: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage[?] =
      val b = new Array[Byte](data.remaining)
      data.get(b)
      events.put(b.toSeq)
      ws.request(1)
      null
    override def onClose(ws: WebSocket, code: Int, reason: String): CompletionStage[?] =
      events.put((code, reason))
      null
    override def onError(ws: WebSocket, error: Throwable): Unit = events.put(error)
    def next(): Any = events.poll(10, TimeUnit.SECONDS)

  def wsConnect(port: Int): (WebSocket, WsListener) =
    val l = WsListener()
    val ws = client.newWebSocketBuilder().buildAsync(URI.create(s"ws://127.0.0.1:$port/"), l).get(10, TimeUnit.SECONDS)
    (ws, l)

  /** A websocket endpoint; `f` runs in the handler, its result is recorded. */
  class WsEndpoint(f: WsConnection => Any):
    val results = new LinkedBlockingQueue[Any]
    val handler: Request => RawResponse = _ =>
      WsResponse: conn =>
        try results.put(f(conn))
        catch case e: Throwable =>
          results.put(e)
          throw e
    def result(): Any = results.poll(10, TimeUnit.SECONDS)

  val tests = Tests:

    test("request"):
      var seen: Request = null
      var body = ""
      withServer: req =>
        seen = req
        body = req.text()
        Response[Data]("ok")
      .apply: port =>
        send(port, "/a%20b?x=1", _.header("X-Custom", "v").header("Cookie", "a=1; b=2")
          .POST(HttpRequest.BodyPublishers.ofString("hello")))
      assert(seen.method == "POST")
      assert(seen.target == "/a%20b?x=1")
      assert(seen.path == "/a b")
      assert(seen.headers.get("x-custom") == Some("v"))
      assert(seen.headers.get("X-Custom") == Some("v")) // lookups ignore case
      assert(seen.cookies.map((k, c) => k -> c.value) == Map("a" -> "1", "b" -> "2"))
      assert(seen.remoteIp.isLoopbackAddress)
      assert(seen.clientCertificate.isEmpty)
      assert(body == "hello")

    test("body options reach the server"):
      // the body throws an HttpException, which the server would render
      val handler = (req: Request) =>
        try Response[Data](req.text(BodyOptions(maxSize = 3)))
        catch case e: keg.HttpException => Response[Data](e.message, e.code)
      withServer(handler): port =>
        val res = send(port, "/", _.POST(HttpRequest.BodyPublishers.ofString("hello")))
        assert(res.statusCode == 413)

    test("the body can be opened once"):
      var second: Any = null
      withServer: req =>
        req.text()
        second = scala.util.Try(req.body(BodyOptions()))
        Response[Data]("ok")
      .apply: port =>
        send(port, "/", _.POST(HttpRequest.BodyPublishers.ofString("hello")))
      assert(second.asInstanceOf[scala.util.Try[?]].failed.get.isInstanceOf[IllegalStateException])

    test("exchange response"):
      withServer: req =>
        HttpExchangeResponse: (raw, res) =>
          val in = raw.body()
          val text = try String(in.readAllBytes()) finally in.close()
          res.status(202)
          res.header("x-path", req.path) // keg's request is still at hand
          val out = res.body()
          out.write(text.toUpperCase.getBytes)
          out.close()
      .apply: port =>
        val res = send(port, "/a%20b", _.POST(HttpRequest.BodyPublishers.ofString("hello")))
        assert(res.statusCode == 202)
        assert(res.body == "HELLO")
        assert(res.headers.firstValue("x-path").get == "/a b")

    test("response"):
      withServer: _ =>
        Response[Data](
          "hello",
          status = 201,
          headers = Seq("x-a" -> "1", "Content-Type" -> "text/custom", "Content-Length" -> "5", "transfer-encoding" -> "x"),
          cookies = Seq(Cookie("s", "v", path = "/", httpOnly = true, maxAge = 10))
        )
      .apply: port =>
        val res = send(port, "/")
        assert(res.statusCode == 201)
        assert(res.body == "hello")
        assert(res.headers.firstValue("x-a").get == "1")
        // response headers override data headers
        assert(res.headers.allValues("content-type") == java.util.List.of("text/custom"))
        assert(res.headers.firstValue("content-length").get == "5")
        assert(res.headers.firstValue("transfer-encoding").isEmpty)
        assert(res.headers.firstValue("set-cookie").get == "s=v; Path=/; Max-Age=10; HttpOnly; SameSite=Lax")

    test("large response"):
      val big = "x" * 100_000
      withServer(_ => Response[Data](big)): port =>
        assert(send(port, "/").body == big)

    test("handler exception"):
      withServer(_ => throw RuntimeException("boom")): port =>
        assert(send(port, "/").statusCode == 500)

    test("scope"):
      test("closed after the response was sent"):
        val events = LinkedBlockingQueue[Any]()
        withServer: req =>
          req.scope.onClose(events.put)
          Response[Data](new Data:
            def headers = Seq.empty
            def contentLength = None
            def write(out: java.io.OutputStream) =
              out.write("ok".getBytes)
              events.put("written")
          )
        .apply: port =>
          assert(send(port, "/").body == "ok")
          assert(events.poll(10, TimeUnit.SECONDS) == "written")
          val outcome = events.poll(10, TimeUnit.SECONDS)
          assert(outcome.asInstanceOf[keg.Scope.Outcome.Completed].response.isInstanceOf[Response[?]])

      test("closed when the handler fails"):
        val events = LinkedBlockingQueue[Any]()
        withServer: req =>
          req.scope.onClose(events.put)
          throw RuntimeException("boom")
        .apply: port =>
          assert(send(port, "/").statusCode == 500)
          val outcome = events.poll(10, TimeUnit.SECONDS)
          assert(outcome.asInstanceOf[keg.Scope.Outcome.Failed].error.getMessage == "boom")

      test("closed after the websocket session"):
        val events = LinkedBlockingQueue[Any]()
        withServer: req =>
          req.scope.defer { events.put("done") }
          WsResponse: conn =>
            events.put("session")
        .apply: port =>
          val (ws, l) = wsConnect(port)
          assert(events.poll(10, TimeUnit.SECONDS) == "session")
          assert(events.poll(10, TimeUnit.SECONDS) == "done")
          ws.abort()

    test("cookie format"):
      val c = Cookie("a", "b", domain = "x.com", expires = java.time.Instant.ofEpochSecond(0), secure = true, sameSite = null)
      assert(Cookie.toHeaderValue(c) == "a=b; Domain=x.com; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Secure")

    test("websocket"):
      test("echo"):
        val e = WsEndpoint: conn =>
          var status: Ws.CloseStatus | Null = null
          while status == null do
            conn.receive() match
              case m: Ws.Data => conn.send(m)
              case Ws.Closed(s) => status = s
          status
        withServer(e.handler): port =>
          val (ws, l) = wsConnect(port)
          ws.sendText("hello", true).get()
          assert(l.next() == "hello")
          ws.sendBinary(ByteBuffer.wrap(Array[Byte](1, 2)), true).get()
          assert(l.next() == Seq[Byte](1, 2))
          ws.sendClose(1000, "bye").get()
          assert(l.next() == (1000, ""))
          assert(e.result() == Ws.CloseStatus(1000, "bye"))

      test("queued messages are sent before the close"):
        val e = WsEndpoint: conn =>
          for i <- 1 to 50 do conn.send(Ws.Text(s"m$i"))
          conn.close(4000, "done")
          assertThrows[Ws.ConnectionClosedException](conn.send(Ws.Text("late")))
          conn.awaitClose()
        withServer(e.handler): port =>
          val (ws, l) = wsConnect(port)
          for i <- 1 to 50 do assert(l.next() == s"m$i")
          assert(l.next() == (4000, "done"))
          // the JDK client answers, echoing the code
          assert(e.result() == Ws.CloseStatus(4000, ""))

      test("handler returns or throws"):
        withServer(WsEndpoint(conn => conn.send(Ws.Text("hi"))).handler): port =>
          val (_, l) = wsConnect(port)
          assert(l.next() == "hi")
          assert(l.next() == (1000, ""))
        withServer(WsEndpoint(_ => throw RuntimeException("boom")).handler): port =>
          val (_, l) = wsConnect(port)
          assert(l.next() == (1011, ""))

      test("abort"):
        val e = WsEndpoint: conn =>
          assert(conn.awaitClose(50.millis).isEmpty)
          conn.abort()
          (conn.receive(), conn.awaitClose())
        withServer(e.handler): port =>
          wsConnect(port)
          val r = e.result().asInstanceOf[(Ws.Event, Ws.CloseStatus)]
          assert(r._1 == Ws.Closed(Ws.CloseStatus(1006, ""))) // keg reports no reason for 1006
          assert(r._2.code == 1006)

      test("not a websocket request"):
        withServer(WsEndpoint(_ => ()).handler): port =>
          assert(send(port, "/").statusCode == 400)

      test("server stop closes with going away"):
        val e = WsEndpoint: conn =>
          conn.send(Ws.Text("ready"))
          conn.receive()
        val t = server(e.handler)
        t.start()
        val (_, l) = wsConnect(port(t))
        assert(l.next() == "ready")
        t.stop()
        assert(l.next() == (1001, ""))
        assert(e.result() == Ws.Closed(Ws.CloseStatus(1001, "")))
        t.awaitTermination()
