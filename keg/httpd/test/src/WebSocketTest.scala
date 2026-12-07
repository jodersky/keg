package keg.httpd.websocket

import keg.httpd.*
import keg.httpd.ServerTest.{Client, port, withServer}
import utest.*
import java.net.URI
import java.net.http.{HttpClient, WebSocket as JdkWebSocket}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.util.concurrent.{CompletableFuture, CompletionStage, CountDownLatch, LinkedBlockingQueue, TimeUnit}
import scala.concurrent.duration.*

object WebSocketTest extends TestSuite:

  /** Echo messages until the session is over. Returns how it ended. */
  def echo(ws: WsSession): WsMessage.Closed =
    var result: WsMessage.Closed | Null = null
    while result == null do
      ws.receive() match
        case WsMessage.Text(t) => ws.send(t)
        case WsMessage.Binary(b) => ws.send(b)
        case WsMessage.Shutdown => ws.close(1001, "going away")
        case c: WsMessage.Closed => result = c
    result.nn

  /** A handler that runs `f` in a websocket session, and records the result. */
  class Recording(options: WsOptions = WsOptions(), subprotocol: Option[String] = None)(
    f: WsSession => Any = echo
  ):
    val results = new LinkedBlockingQueue[Any]
    val handler: (Request, Response) => Unit = (req, res) =>
      WebSocket.accept(req, res, options, subprotocol): ws =>
        try results.put(f(ws))
        catch case e: Throwable =>
          results.put(e)
          throw e
    def result(): Any = results.poll(10, TimeUnit.SECONDS)

  // --- JDK client ------------------------------------------------------------

  class Listener extends JdkWebSocket.Listener:
    val events = new LinkedBlockingQueue[Any]
    private val text = new StringBuilder
    override def onText(ws: JdkWebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
      text.append(data)
      if last then
        events.put(text.toString)
        text.clear()
      ws.request(1)
      null
    override def onBinary(ws: JdkWebSocket, data: ByteBuffer, last: Boolean): CompletionStage[?] =
      val b = new Array[Byte](data.remaining)
      data.get(b)
      events.put(b.toSeq)
      ws.request(1)
      null
    override def onClose(ws: JdkWebSocket, code: Int, reason: String): CompletionStage[?] =
      events.put((code, reason))
      null
    override def onError(ws: JdkWebSocket, error: Throwable): Unit = events.put(error)
    def next(): Any = events.poll(10, TimeUnit.SECONDS)

  def connect(port: Int, protocols: String*): (JdkWebSocket, Listener) =
    val l = Listener()
    val b = HttpClient.newHttpClient().newWebSocketBuilder()
    if protocols.nonEmpty then b.subprotocols(protocols.head, protocols.tail*)
    val ws = b.buildAsync(URI.create(s"ws://127.0.0.1:$port/"), l).get(10, TimeUnit.SECONDS)
    (ws, l)

  // --- raw client ------------------------------------------------------------

  val handshake =
    "GET / HTTP/1.1\r\nhost: x\r\nconnection: upgrade\r\nupgrade: websocket\r\n" +
      "sec-websocket-version: 13\r\nsec-websocket-key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n"

  def frame(opcode: Int, payload: Array[Byte], fin: Boolean = true, masked: Boolean = true, rsv: Int = 0): Array[Byte] =
    val out = new java.io.ByteArrayOutputStream
    out.write((if fin then 0x80 else 0) | rsv << 4 | opcode)
    val m = if masked then 0x80 else 0
    val n = payload.length
    if n < 126 then out.write(m | n)
    else
      out.write(m | 126)
      out.write(n >> 8)
      out.write(n & 0xff)
    val key = Array[Byte](1, 2, 3, 4)
    if masked then out.write(key)
    for i <- payload.indices do out.write(if masked then payload(i) ^ key(i % 4) else payload(i).toInt)
    out.toByteArray

  def text(s: String) = frame(1, s.getBytes(UTF_8))
  def closeFrame(code: Int, reason: String = "") =
    frame(8, Array((code >> 8).toByte, code.toByte) ++ reason.getBytes(UTF_8))

  extension (c: Client)
    def sendBytes(b: Array[Byte]): Unit =
      c.out.write(b)
      c.out.flush()

    /** Read a frame from the server: opcode and payload. */
    def readFrame(): (Int, Array[Byte]) =
      val b0 = c.in.read()
      assert(b0 >= 0)
      val b1 = c.in.read()
      assert((b1 & 0x80) == 0) // server frames are unmasked
      val n = b1 & 0x7f match
        case 126 => (c.in.read() << 8) | c.in.read()
        case 127 => ByteBuffer.wrap(c.in.readNBytes(8)).getLong.toInt
        case n => n
      (b0 & 0x0f, c.in.readNBytes(n))

    def readClose(): (Int, String) =
      val (op, p) = c.readFrame()
      assert(op == 8)
      (((p(0) & 0xff) << 8) | (p(1) & 0xff), new String(p, 2, p.length - 2, UTF_8))

  def rawSession(port: Int): Client =
    val c = Client(port)
    c.send(handshake)
    assert(c.readResponse()._1 == "HTTP/1.1 101 Switching Protocols")
    c

  val tests = Tests:

    test("accept key"):
      // RFC 6455 §1.3
      assert(WebSocket.acceptKey("dGhlIHNhbXBsZSBub25jZQ==") == "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")

    test("echo with the JDK client"):
      val r = Recording()()
      withServer(r.handler): server =>
        val (ws, l) = connect(server.port)
        ws.sendText("hello", true).get()
        assert(l.next() == "hello")
        ws.sendText("frag", false).get()
        ws.sendText("mented ✓", true).get()
        assert(l.next() == "fragmented ✓")
        ws.sendBinary(ByteBuffer.wrap(Array[Byte](1, 2, 3)), true).get()
        assert(l.next() == Seq[Byte](1, 2, 3))
        val big = "x" * 100_000
        ws.sendText(big, true).get()
        assert(l.next() == big)
        ws.sendClose(1000, "bye").get()
        assert(l.next() == (1000, ""))
        assert(r.result() == WsMessage.Closed(1000, "bye"))

    test("server closes"):
      val r = Recording(): ws =>
        ws.send("last")
        ws.close(4000, "done")
        ws.receive()
      withServer(r.handler): server =>
        val (ws, l) = connect(server.port)
        assert(l.next() == "last")
        assert(l.next() == (4000, "done"))
        // the JDK client answers once onClose returns, echoing the code
        assert(r.result() == WsMessage.Closed(4000, ""))

    test("subprotocol"):
      var offered = Seq.empty[String]
      val handler: (Request, Response) => Unit = (req, res) =>
        offered = WebSocket.requestedProtocols(req)
        WebSocket.accept(req, res, subprotocol = Some("b"))(ws => echo(ws))
      withServer(handler): server =>
        val (ws, l) = connect(server.port, "a", "b")
        assert(ws.getSubprotocol == "b")
        assert(offered == Seq("a", "b"))
        ws.sendClose(1000, "").get()
        assert(l.next() == (1000, ""))

    test("handshake rejected"):
      val r = Recording()()
      withServer(r.handler): server =>
        val c = Client(server.port)
        c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
        assert(c.readResponse()._1 == "HTTP/1.1 400 Bad Request")
        val d = Client(server.port)
        d.send(handshake.replace("dGhlIHNhbXBsZSBub25jZQ==", "c2hvcnQ="))
        assert(d.readResponse()._1 == "HTTP/1.1 400 Bad Request")
        val e = Client(server.port)
        e.send(handshake.replace("version: 13", "version: 8"))
        val (status, headers, _) = e.readResponse()
        assert(status == "HTTP/1.1 426 Upgrade Required")
        assert(headers("sec-websocket-version") == "13")

    test("frames right after the handshake"):
      val r = Recording()()
      withServer(r.handler): server =>
        val c = Client(server.port)
        c.sendBytes(handshake.getBytes(ISO_8859_1) ++ text("early"))
        assert(c.readResponse()._2("sec-websocket-accept") == "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")
        val (op, p) = c.readFrame()
        assert(op == 1 && new String(p, UTF_8) == "early")

    test("ping is answered"):
      val r = Recording()()
      withServer(r.handler): server =>
        val c = rawSession(server.port)
        c.sendBytes(frame(9, "abc".getBytes(UTF_8)))
        val (op, p) = c.readFrame()
        assert(op == 10 && new String(p, UTF_8) == "abc")
        // control frames may come between fragments
        c.sendBytes(frame(1, "a".getBytes(UTF_8), fin = false))
        c.sendBytes(frame(9, Array.emptyByteArray))
        c.sendBytes(frame(0, "b".getBytes(UTF_8)))
        assert(c.readFrame()._1 == 10)
        val (op2, p2) = c.readFrame()
        assert(op2 == 1 && new String(p2, UTF_8) == "ab")

    test("protocol errors"):
      def failsWith(code: Int, options: WsOptions = WsOptions())(frames: Array[Byte]*) =
        val r = Recording(options)()
        withServer(r.handler): server =>
          val c = rawSession(server.port)
          frames.foreach(c.sendBytes)
          assert(c.readClose()._1 == code)
          assert(c.closed)
          assert(r.result().asInstanceOf[WsMessage.Closed].code == code)
      test("unmasked"):
        failsWith(1002)(frame(1, "a".getBytes(UTF_8), masked = false))
      test("reserved bits"):
        failsWith(1002)(frame(1, "a".getBytes(UTF_8), rsv = 4))
      test("unknown opcode"):
        failsWith(1002)(frame(3, Array.emptyByteArray))
      test("fragmented control frame"):
        failsWith(1002)(frame(9, Array.emptyByteArray, fin = false))
      test("unexpected continuation"):
        failsWith(1002)(frame(0, "a".getBytes(UTF_8)))
      test("new message inside a fragmented one"):
        failsWith(1002)(frame(1, "a".getBytes(UTF_8), fin = false), text("b"))
      test("invalid UTF-8"):
        failsWith(1007)(frame(1, Array(0xc3.toByte, 0x28.toByte)))
      test("invalid close code"):
        failsWith(1002)(closeFrame(999))
      test("too large"):
        failsWith(1009, WsOptions(maxMessageSize = 10))(text("x" * 11))
      test("too large, fragmented"):
        failsWith(1009, WsOptions(maxMessageSize = 10))(
          frame(1, ("x" * 6).getBytes(UTF_8), fin = false),
          frame(0, ("x" * 6).getBytes(UTF_8))
        )

    test("client closes"):
      val r = Recording()()
      withServer(r.handler): server =>
        val c = rawSession(server.port)
        c.sendBytes(closeFrame(4001, "bye"))
        assert(c.readClose() == (4001, "")) // the code is echoed
        assert(c.closed)
        assert(r.result() == WsMessage.Closed(4001, "bye"))
      // no status code
      val r2 = Recording()()
      withServer(r2.handler): server =>
        val c = rawSession(server.port)
        c.sendBytes(frame(8, Array.emptyByteArray))
        assert(c.readClose()._1 == 1000)
        assert(r2.result() == WsMessage.Closed(1005, ""))

    test("connection lost"):
      val r = Recording()()
      withServer(r.handler): server =>
        val c = rawSession(server.port)
        c.close()
        assert(r.result() == WsMessage.Closed(1006, ""))

    test("handler returns"):
      val r = Recording(): ws =>
        ws.send("hi")
      withServer(r.handler): server =>
        val c = rawSession(server.port)
        assert(c.readFrame()._1 == 1)
        assert(c.readClose()._1 == 1000)
        c.sendBytes(closeFrame(1000))
        assert(c.closed)

    test("handler throws"):
      val r = Recording(): ws =>
        throw new RuntimeException("boom")
      withServer(r.handler): server =>
        val c = rawSession(server.port)
        assert(c.readClose()._1 == 1011)

    test("ping when silent, abort when silent too long"):
      val r = Recording(WsOptions(pingInterval = 100.millis, pingTimeout = 400.millis))()
      withServer(r.handler): server =>
        val c = rawSession(server.port)
        assert(c.readFrame()._1 == 9) // ping
        // no pong: the connection is aborted
        assert(r.result() == WsMessage.Closed(1006, "ping timeout"))

    test("slow consumer is not a silent client"):
      // the queue fills up and the client isn't read for longer than the ping
      // timeout, because of the application
      val r = Recording(WsOptions(queueSize = 1, pingInterval = 100.millis, pingTimeout = 300.millis)): ws =>
        Thread.sleep(800)
        val received = Seq.fill(3)(ws.receive())
        ws.send("done") // the connection must still be open
        received
      withServer(r.handler): server =>
        val c = rawSession(server.port)
        for i <- 1 to 3 do c.sendBytes(text(s"m$i"))
        assert(r.result() == Seq(WsMessage.Text("m1"), WsMessage.Text("m2"), WsMessage.Text("m3")))
        val (op, p) = c.readFrame()
        assert(op == 1 && new String(p, UTF_8) == "done")

    test("close timeout"):
      val r = Recording(WsOptions(closeTimeout = 200.millis)): ws =>
        ws.close()
        val start = System.nanoTime()
        val m = ws.receive()
        (m, (System.nanoTime() - start) / 1_000_000)
      withServer(r.handler): server =>
        val c = rawSession(server.port)
        assert(c.readClose()._1 == 1000)
        // never answered
        val (m, millis) = r.result().asInstanceOf[(WsMessage, Long)]
        assert(m == WsMessage.Closed(1006, "close timeout"))
        assert(millis >= 200 && millis < 3000)

    test("abort and awaitClose"):
      val r = Recording(): ws =>
        val waiter = new CompletableFuture[WsMessage.Closed]
        Thread.ofVirtual().start(() => waiter.complete(ws.awaitClose()))
        assert(ws.awaitClose(50.millis).isEmpty)
        ws.abort()
        (ws.receive(), waiter.get(5, TimeUnit.SECONDS))
      withServer(r.handler): server =>
        val c = rawSession(server.port)
        val closed = WsMessage.Closed(1006, "aborted")
        assert(r.result() == (closed, closed))
        assert(c.closed) // no close frame

    test("send after close"):
      val r = Recording(): ws =>
        ws.close()
        try
          ws.send("x")
          "sent"
        catch case e: java.io.IOException => e.getMessage
      withServer(r.handler): server =>
        val c = rawSession(server.port)
        assert(r.result() == "websocket is closed")

    test("server shutdown"):
      val entered = CountDownLatch(1)
      val r = Recording(): ws =>
        entered.countDown()
        var shutdown = false
        while !shutdown do
          ws.receive() match
            case WsMessage.Shutdown =>
              shutdown = true
              ws.send("restarting")
              ws.close(1012, "restart")
            case _ =>
        ws.receive()
      val server = HttpServer(r.handler, Seq(keg.httpd.Listener.Tcp("127.0.0.1", 0)))
      server.start()
      val c = rawSession(server.port)
      entered.await()
      server.stop()
      val (op, p) = c.readFrame()
      assert(op == 1 && new String(p, UTF_8) == "restarting")
      assert(c.readClose() == (1012, "restart"))
      c.sendBytes(closeFrame(1012))
      assert(r.result() == WsMessage.Closed(1012, ""))
      assert(server.awaitTermination(5.seconds))

    test("shutdown ignored by the handler"):
      // returning without closing closes with 1001
      val r = Recording(): ws =>
        while ws.receive() != WsMessage.Shutdown do ()
      val server = HttpServer(r.handler, Seq(keg.httpd.Listener.Tcp("127.0.0.1", 0)))
      server.start()
      val c = rawSession(server.port)
      Thread.sleep(50)
      server.stop()
      assert(c.readClose()._1 == 1001)
      c.sendBytes(closeFrame(1001))
      assert(server.awaitTermination(5.seconds))
