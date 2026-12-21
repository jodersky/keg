import utest.*

import java.net.URI
import java.net.http.{HttpClient, WebSocket}
import java.util.concurrent.{CompletableFuture, CompletionStage, CountDownLatch, LinkedBlockingQueue, TimeUnit}
import scala.concurrent.duration.*

object WsTest extends TestSuite:

  def withServer[T](handler: keg.WsConnection => Unit, settings: keg.Ws.Settings = keg.Ws.Settings())(
      f: Int => T
  ): T =
    val server = keg.Server(
      endpoints = Seq(
        keg.Endpoint(
          "/ws",
          Seq(keg.Accept.Websocket),
          invoke = (req: keg.Request) => keg.WsResponse(handler, settings),
          keg.EndpointMeta()
        )
      ),
      listeners = Seq(keg.Listener.Http("localhost", 0))
    )
    server.start()
    try f(server.serverPort())
    finally server.stop()

  /** A client which collects text messages and the close code sent by the
    * server. The JDK client answers pings, and answers a Close frame with its
    * own once onClose returns. */
  class TestClient(port: Int, read: Boolean = true):
    val messages = LinkedBlockingQueue[String]()
    val closed = CompletableFuture[(Int, String)]()
    val ws: WebSocket = HttpClient
      .newHttpClient()
      .newWebSocketBuilder()
      .buildAsync(
        URI.create(s"ws://localhost:$port/ws"),
        new WebSocket.Listener:
          override def onOpen(ws: WebSocket): Unit = if read then ws.request(1)
          override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
            messages.put(data.toString)
            ws.request(1)
            null
          override def onClose(ws: WebSocket, code: Int, reason: String): CompletionStage[?] =
            closed.complete((code, reason))
            null
      )
      .get()

    def send(text: String): Unit = ws.sendText(text, true).get()
    def next(): String =
      val m = messages.poll(10, TimeUnit.SECONDS)
      assert(m != null)
      m
    def closeCode(): Int = closed.get(10, TimeUnit.SECONDS)._1

  /** Completes the handshake and then never reads or answers anything, like a
    * peer that has vanished. */
  def silentClient(port: Int): java.net.Socket =
    val socket = java.net.Socket("localhost", port)
    socket.getOutputStream.write(
      s"""GET /ws HTTP/1.1\r
         |Host: localhost:$port\r
         |Upgrade: websocket\r
         |Connection: Upgrade\r
         |Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r
         |Sec-WebSocket-Version: 13\r
         |\r
         |""".stripMargin.getBytes("UTF-8")
    )
    socket.getOutputStream.flush()
    socket

  /** Receives until Closed, returning everything received. */
  def drain(conn: keg.WsConnection): Seq[keg.Ws.Event] =
    val buf = collection.mutable.ArrayBuffer.empty[keg.Ws.Event]
    var open = true
    while open do
      val e = conn.receive()
      buf += e
      if e.isInstanceOf[keg.Ws.Closed] then open = false
    buf.toSeq

  def await[A](f: CompletableFuture[A]): A = f.get(10, TimeUnit.SECONDS)

  val tests = Tests:

    test("echo"):
      withServer: conn =>
        conn.send(keg.Ws.Text("hello"))
        var open = true
        while open do
          conn.receive() match
            case keg.Ws.Text(t)   => conn.send(keg.Ws.Text(s"echo: $t"))
            case keg.Ws.Binary(_) =>
            case keg.Ws.Closed(_) => open = false
      .apply: port =>
        val client = TestClient(port)
        assert(client.next() == "hello")
        client.send("hi")
        assert(client.next() == "echo: hi")

    test("returning from the handler closes with 1000"):
      withServer(conn => ()): port =>
        assert(TestClient(port).closeCode() == 1000)

    test("handler errors close with 1011"):
      withServer(conn => throw RuntimeException("boom (expected in test)")): port =>
        assert(TestClient(port).closeCode() == 1011)

    test("peer-initiated close"):
      val events = CompletableFuture[Seq[keg.Ws.Event]]()
      withServer: conn =>
        val received = drain(conn)
        // Closed is returned again, and sending fails.
        val again = conn.receive()
        val sendFailed =
          try
            conn.send(keg.Ws.Text("too late")); false
          catch case _: keg.Ws.ConnectionClosedException => true
        events.complete(received :+ again :+ keg.Ws.Text(s"send failed: $sendFailed"))
      .apply: port =>
        val client = TestClient(port)
        client.send("a")
        client.ws.sendClose(4001, "bye").get()
        assert(client.closeCode() == 4001) // the server echoes the code
        assert(await(events) == Seq(
          keg.Ws.Text("a"),
          keg.Ws.Closed(keg.Ws.CloseStatus(4001, "bye")),
          keg.Ws.Closed(keg.Ws.CloseStatus(4001, "bye")),
          keg.Ws.Text("send failed: true")
        ))

    test("server-initiated close"):
      val status = CompletableFuture[keg.Ws.Event]()
      withServer: conn =>
        conn.send(keg.Ws.Text("before close"))
        conn.close(4000, "done")
        conn.close(4002, "ignored") // only the first call counts
        status.complete(drain(conn).last)
      .apply: port =>
        val client = TestClient(port)
        assert(client.next() == "before close") // queued messages go first
        assert(client.closed.get(10, TimeUnit.SECONDS) == (4000, "done"))
        // Closed reports the peer's Close frame. The JDK client echoes the
        // code but not the reason.
        assert(await(status) == keg.Ws.Closed(keg.Ws.CloseStatus(4000, "")))

    test("close timeout aborts an unresponsive peer"):
      val events = CompletableFuture[Seq[keg.Ws.Event]]()
      withServer(
        conn =>
          conn.close()
          events.complete(drain(conn)),
        keg.Ws.Settings(closeTimeout = 300.millis)
      ): port =>
        val socket = silentClient(port)
        try
          assert(await(events) == Seq(keg.Ws.Closed(keg.Ws.CloseStatus(1006, ""))))
        finally socket.close()

    test("keepalive aborts an unresponsive peer"):
      val events = CompletableFuture[Seq[keg.Ws.Event]]()
      withServer(
        conn => events.complete(drain(conn)),
        keg.Ws.Settings(keepaliveInterval = 100.millis, keepaliveTimeout = 300.millis)
      ): port =>
        val socket = silentClient(port)
        try
          assert(await(events) == Seq(keg.Ws.Closed(keg.Ws.CloseStatus(1006, ""))))
        finally socket.close()

    test("keepalive keeps a responsive peer"):
      val alive = CountDownLatch(1)
      withServer(
        conn =>
          Thread.sleep(1000)
          conn.send(keg.Ws.Text("still here")),
        keg.Ws.Settings(keepaliveInterval = 100.millis, keepaliveTimeout = 300.millis)
      ): port =>
        val client = TestClient(port) // answers pings by itself
        assert(client.next() == "still here")

    test("inbound flow control does not lose messages"):
      // The client sends many more messages than the receive buffer holds
      // while the handler is not reading, so reads get suspended. All messages
      // must still arrive, in order, once the handler starts reading.
      val n = 2000
      val received = CompletableFuture[Seq[String]]()
      withServer: conn =>
        Thread.sleep(500)
        val buf = collection.mutable.ArrayBuffer.empty[String]
        while buf.size < n do
          conn.receive() match
            case keg.Ws.Text(t) => buf += t
            case _              =>
        received.complete(buf.toSeq)
      .apply: port =>
        val client = TestClient(port)
        for i <- 0 until n do client.send(i.toString)
        assert(await(received) == (0 until n).map(_.toString))

    test("send is safe from other threads"):
      val n = 500
      val count = CountDownLatch(4 * n)
      withServer: conn =>
        val threads = for t <- 0 until 4 yield Thread.ofVirtual().start: () =>
          for i <- 0 until n do conn.send(keg.Ws.Text(s"$t-$i"))
        threads.foreach(_.join())
        drain(conn)
      .apply: port =>
        val client = TestClient(port)
        for _ <- 0 until 4 * n do
          client.next()
          count.countDown()
        assert(count.getCount == 0)

    def blockedSender(stop: keg.WsConnection => Unit): (keg.WsConnection => Unit, CompletableFuture[(Throwable, Seq[keg.Ws.Event])]) =
      val result = CompletableFuture[(Throwable, Seq[keg.Ws.Event])]()
      val handler = (conn: keg.WsConnection) =>
        val failure = CompletableFuture[Throwable]()
        Thread.ofVirtual().start: () =>
          val big = keg.Ws.Binary(new Array[Byte](1024 * 1024))
          try while true do conn.send(big)
          catch case e: Throwable => failure.complete(e)
        Thread.sleep(1000) // long enough to fill the socket buffers and queue
        assert(!failure.isDone)
        val t0 = System.nanoTime()
        stop(conn)
        assert(System.nanoTime() - t0 < 100_000_000L) // never blocks
        result.complete((await(failure), drain(conn)))
        ()
      (handler, result)

    test("close wakes up a blocked sender"):
      val (handler, result) = blockedSender(_.close())
      withServer(handler, keg.Ws.Settings(closeTimeout = 300.millis)): port =>
        TestClient(port, read = false)
        val (failure, events) = await(result)
        assert(failure.isInstanceOf[keg.Ws.ConnectionClosedException])
        // the peer never reads, so the close times out
        assert(events == Seq(keg.Ws.Closed(keg.Ws.CloseStatus(1006, ""))))

    test("abort wakes up a blocked sender"):
      val (handler, result) = blockedSender(_.abort())
      withServer(handler): port =>
        TestClient(port, read = false)
        val (failure, events) = await(result)
        assert(failure.isInstanceOf[java.io.IOException])
        assert(events == Seq(keg.Ws.Closed(keg.Ws.CloseStatus(1006, ""))))

    test("close validates its arguments"):
      val errors = CompletableFuture[Seq[Boolean]]()
      withServer: conn =>
        def rejected(code: Int, reason: String = "") =
          try
            conn.close(code, reason); false
          catch case _: IllegalArgumentException => true
        errors.complete(Seq(
          rejected(1005),
          rejected(1006),
          rejected(999),
          rejected(5000),
          rejected(1000, "x" * 124),
          rejected(4000, "x" * 123) // valid: closes
        ))
      .apply: port =>
        TestClient(port)
        assert(await(errors) == Seq(true, true, true, true, true, false))

    test("an interrupt does not consume an event"):
      val result = CompletableFuture[Seq[String]]()
      withServer: conn =>
        val log = collection.mutable.ArrayBuffer.empty[String]
        Thread.currentThread().interrupt()
        try conn.receive()
        catch case _: InterruptedException => log += "interrupted"
        conn.receive() match
          case keg.Ws.Text(t) => log += t
          case other          => log += other.toString
        result.complete(log.toSeq)
      .apply: port =>
        TestClient(port).send("first")
        assert(await(result) == Seq("interrupted", "first"))

    test("awaitClose from another thread than the reader"):
      // The handler is the reader. Another thread closes the connection and
      // waits for it to end, which only works with awaitClose().
      val results = CompletableFuture[(Option[keg.Ws.CloseStatus], keg.Ws.CloseStatus, Seq[keg.Ws.Event])]()
      withServer: conn =>
        val closer = CompletableFuture[(Option[keg.Ws.CloseStatus], keg.Ws.CloseStatus)]()
        Thread.ofVirtual().start: () =>
          val early = conn.awaitClose(100.millis) // still open
          conn.close(4000, "kicked")
          closer.complete((early, conn.awaitClose()))
        val events = drain(conn)
        val (early, status) = await(closer)
        results.complete((early, status, events))
      .apply: port =>
        TestClient(port)
        val (early, status, events) = await(results)
        assert(early == None)
        assert(status.code == 4000) // the JDK client echoes our code
        assert(events == Seq(keg.Ws.Closed(status))) // same status for the reader

    test("awaitClose after abort"):
      val status = CompletableFuture[keg.Ws.CloseStatus]()
      withServer: conn =>
        conn.abort()
        status.complete(conn.awaitClose())
      .apply: port =>
        TestClient(port)
        assert(await(status) == keg.Ws.CloseStatus(1006, ""))

    test("awaitClose waits for the close timeout with an unresponsive peer"):
      val result = CompletableFuture[(Option[keg.Ws.CloseStatus], keg.Ws.CloseStatus)]()
      withServer(
        conn =>
          conn.close()
          val early = conn.awaitClose(50.millis)
          result.complete((early, conn.awaitClose())),
        keg.Ws.Settings(closeTimeout = 300.millis)
      ): port =>
        val socket = silentClient(port)
        try
          val (early, status) = await(result)
          assert(early == None)
          assert(status == keg.Ws.CloseStatus(1006, ""))
        finally socket.close()

    test("cross-origin handshakes are rejected before the handler runs"):
      val handlerRan = java.util.concurrent.atomic.AtomicBoolean(false)
      withServer(conn => handlerRan.set(true)): port =>
        def connect(origin: String) =
          HttpClient.newHttpClient().newWebSocketBuilder()
            .header("Origin", origin)
            .buildAsync(URI.create(s"ws://localhost:$port/ws"), new WebSocket.Listener {})

        val ex = assertThrows[java.util.concurrent.ExecutionException](connect("https://evil.com").get())
        val handshake = ex.getCause.asInstanceOf[java.net.http.WebSocketHandshakeException]
        assert(handshake.getResponse.statusCode() == 403)
        assert(!handlerRan.get())

        // the same origin is fine
        connect(s"http://localhost:$port").get()
