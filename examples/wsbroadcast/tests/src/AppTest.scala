import utest.*

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket}
import java.util.concurrent.{CompletableFuture, CompletionStage, LinkedBlockingQueue, TimeUnit}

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

  def next(): String =
    val m = messages.poll(10, TimeUnit.SECONDS)
    assert(m != null)
    m

object AppTest extends TestSuite:

  def withServer[T](f: Int => T): T =
    val server = app.server.copy(listeners = List(keg.Listener.Http("localhost", 0)))
    server.start()
    try f(server.serverPort())
    finally server.stop()

  val tests = Tests:

    test("chat"):
      withServer: port =>
        val alice = TestClient(s"ws://localhost:$port/chat/lobby/alice")
        assert(alice.next() == "* alice joined")

        val bob = TestClient(s"ws://localhost:$port/chat/lobby/bob")
        assert(bob.next() == "* bob joined")
        assert(alice.next() == "* bob joined")

        alice.send("hi")
        assert(alice.next() == "alice: hi")
        assert(bob.next() == "alice: hi")

        HttpClient.newHttpClient().send(
          HttpRequest.newBuilder(URI.create(s"http://localhost:$port/chat/lobby"))
            .POST(HttpRequest.BodyPublishers.ofString("closing soon"))
            .build(),
          HttpResponse.BodyHandlers.ofString()
        )
        assert(alice.next() == "* announcement: closing soon")
        assert(bob.next() == "* announcement: closing soon")

        bob.ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get()
        assert(alice.next() == "* bob left")

    test("a stalled subscriber does not hold up the others"):
      withServer: port =>
        // A client which reads its first message and then stops reading.
        val stalledJoined = CompletableFuture[Unit]()
        val stalled = HttpClient
          .newHttpClient()
          .newWebSocketBuilder()
          .buildAsync(
            URI.create(s"ws://localhost:$port/chat/busy/stalled"),
            new WebSocket.Listener:
              override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
                stalledJoined.complete(()) // and no ws.request(1)
                null
          )
          .get()
        stalledJoined.get(10, TimeUnit.SECONDS)

        val reader = TestClient(s"ws://localhost:$port/chat/busy/reader")
        assert(reader.next() == "* reader joined")
        val writer = TestClient(s"ws://localhost:$port/chat/busy/writer")
        assert(writer.next() == "* writer joined")
        assert(reader.next() == "* writer joined")

        // Send far more than fits in the stalled client's socket buffers and
        // outbox. Each message is only sent once the reader got the previous
        // one, so the reader's own outbox never fills up.
        val big = "x" * (256 * 1024)
        for i <- 0 until 200 do
          writer.send(s"$i $big")
          assert(reader.next() == s"writer: $i $big")

        assert(app.room("busy").dropped > 0)
        stalled.abort()
