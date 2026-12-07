package keg.httpd.websocket

import keg.httpd.*
import keg.httpd.ServerTest.{port, uri, withServer}
import keg.httpd.websocket.WebSocketTest.{echo, Recording}
import utest.*
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket as JdkWebSocket}
import java.nio.ByteBuffer
import java.util.concurrent.{CompletionStage, LinkedBlockingQueue, TimeUnit}

/** Tests with the JDK's HTTP and websocket clients (not on Scala Native). */
object JdkClientTest extends TestSuite:

  val client = HttpClient.newHttpClient()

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
