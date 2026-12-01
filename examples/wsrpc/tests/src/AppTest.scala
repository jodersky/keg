import utest.*

import java.net.URI
import java.net.http.{HttpClient, WebSocket}
import java.util.concurrent.{CompletionStage, LinkedBlockingQueue, TimeUnit}

/** A websocket client which collects text messages in a queue. */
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

  def next(): ujson.Value =
    val m = messages.poll(10, TimeUnit.SECONDS)
    assert(m != null)
    ujson.read(m)

object AppTest extends TestSuite:

  def withServer[T](f: Int => T): T =
    val server = app.server.copy(listeners = List(keg.Listener.Http("localhost", 0)))
    server.start()
    try f(server.serverPort())
    finally server.stop()

  val tests = Tests:

    test("calls"):
      withServer: port =>
        val client = TestClient(s"ws://localhost:$port/rpc")
        client.send("""{"id": 1, "method": "add", "params": [1, 2]}""")
        assert(client.next() == ujson.Obj("id" -> 1, "result" -> 3))

        client.send("""{"id": 2, "method": "upper", "params": "hello"}""")
        assert(client.next() == ujson.Obj("id" -> 2, "result" -> "HELLO"))

        client.send("""{"id": 3, "method": "nope"}""")
        assert(client.next() == ujson.Obj("id" -> 3, "error" -> "unknown method: nope"))

    test("a slow request does not block later ones"):
      withServer: port =>
        val client = TestClient(s"ws://localhost:$port/rpc")
        client.send("""{"id": 1, "method": "sleep", "params": 500}""")
        client.send("""{"id": 2, "method": "add", "params": [1, 2]}""")
        assert(client.next()("id").num == 2)
        assert(client.next()("id").num == 1)
