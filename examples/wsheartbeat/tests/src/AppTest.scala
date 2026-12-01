import utest.*

import java.net.URI
import java.net.http.{HttpClient, WebSocket}
import java.util.concurrent.{CompletionStage, LinkedBlockingQueue, TimeUnit}
import scala.concurrent.duration.*

/** A websocket client which collects text messages in a queue. The JDK client
  * answers pings automatically. */
class TestClient(uri: String):
  val messages = LinkedBlockingQueue[String]()
  private val buffer = StringBuilder()

  val ws: WebSocket = HttpClient
    .newHttpClient()
    .newWebSocketBuilder()
    .buildAsync(
      URI.create(uri),
      new WebSocket.Listener:
        override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
          buffer.append(data)
          if last then
            messages.put(buffer.toString)
            buffer.clear()
          ws.request(1)
          null
    )
    .get()

  def send(text: String): Unit = ws.sendText(text, true).get()

  def next(): String =
    val m = messages.poll(10, TimeUnit.SECONDS)
    assert(m != null)
    m

object AppTest extends TestSuite:

  val echo = app.Echo(keg.Ws.Settings(keepaliveInterval = 100.millis, keepaliveTimeout = 300.millis))

  def withServer[T](f: Int => T): T =
    val server = keg.Server(echo.routes, listeners = List(keg.Listener.Http("localhost", 0)))
    server.start()
    try f(server.serverPort())
    finally server.stop()

  def eventually(cond: => Boolean): Unit =
    val deadline = System.nanoTime() + 10_000_000_000L
    while !cond && System.nanoTime() < deadline do Thread.sleep(10)
    val ok = cond // utest's assert macro mishandles by-name parameters
    assert(ok)

  val tests = Tests:

    test("a live client stays connected"):
      withServer: port =>
        val client = TestClient(s"ws://localhost:$port/echo")
        Thread.sleep(1000) // several timeouts, with nothing sent by us; the
                           // JDK client answers keg's pings by itself
        client.send("still here")
        assert(client.next() == "still here")
        assert(echo.connections.get() == 1)
        client.ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get()
        eventually(echo.connections.get() == 0)
        assert(echo.lastStatus.get() == keg.Ws.CloseStatus(1000, "bye"))

    test("an unresponsive client is dropped"):
      withServer: port =>
        // A hand-rolled client which completes the handshake and then never
        // answers anything, like a peer that has vanished.
        val socket = java.net.Socket("localhost", port)
        try
          socket.setSoTimeout(10000)
          val out = socket.getOutputStream
          out.write(
            s"""GET /echo HTTP/1.1\r
               |Host: localhost:$port\r
               |Upgrade: websocket\r
               |Connection: Upgrade\r
               |Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r
               |Sec-WebSocket-Version: 13\r
               |\r
               |""".stripMargin.getBytes("UTF-8")
          )
          out.flush()

          // Read everything (keg's pings) until the server drops the
          // connection.
          val received = java.io.ByteArrayOutputStream()
          val in = socket.getInputStream
          try
            var b = in.read()
            while b != -1 do
              received.write(b)
              b = in.read()
          catch case _: java.net.SocketException => () // connection reset

          val bytes = received.toByteArray
          assert(String(bytes, "UTF-8").startsWith("HTTP/1.1 101"))
          // The connection was dropped without a close handshake. The last
          // frame we got is a ping: final bit and opcode 0x9, empty payload.
          assert(bytes.takeRight(2).map(_ & 0xff).toSeq == Seq(0x89, 0))
          eventually(echo.connections.get() == 0)
          assert(echo.lastStatus.get().code == keg.Ws.CloseStatus.Abnormal)
        finally socket.close()
