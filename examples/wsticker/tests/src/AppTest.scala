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

  /** Skip messages until one matches. */
  def awaitMatching(p: String => Boolean): String =
    val deadline = System.nanoTime() + 10_000_000_000L
    var found: String = null
    while found == null do
      val m = messages.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
      assert(m != null)
      if p(m) then found = m
    found

  /** All messages received within the given time. */
  def collect(millis: Long): Seq[String] =
    Thread.sleep(millis)
    val buf = java.util.ArrayList[String]()
    messages.drainTo(buf)
    scala.jdk.CollectionConverters.ListHasAsScala(buf).asScala.toSeq

object AppTest extends TestSuite:

  def withServer[T](f: Int => T): T =
    val server = app.server.copy(listeners = List(keg.Listener.Http("localhost", 0)))
    server.start()
    try f(server.serverPort())
    finally server.stop()

  def eventually(cond: => Boolean): Unit =
    val deadline = System.nanoTime() + 5_000_000_000L
    while !cond && System.nanoTime() < deadline do Thread.sleep(10)
    val ok = cond // utest's assert macro mishandles by-name parameters
    assert(ok)

  val tests = Tests:

    test("subscriptions"):
      withServer: port =>
        val client = TestClient(s"ws://localhost:$port/ticker")

        // Replies and prices come from different threads, so they can
        // interleave in any order.
        client.send("subscribe AAPL")
        client.awaitMatching(_ == "ok subscribe AAPL")
        client.awaitMatching(_.startsWith("AAPL "))

        client.send("subscribe GOOG")
        client.awaitMatching(_ == "ok subscribe GOOG")
        client.awaitMatching(_.startsWith("GOOG "))

        client.send("unsubscribe AAPL")
        client.awaitMatching(_ == "ok unsubscribe AAPL")
        client.collect(300) // a price that was in flight may still arrive
        val later = client.collect(500)
        assert(!later.exists(_.startsWith("AAPL ")))
        assert(later.exists(_.startsWith("GOOG ")))

        client.send("hello")
        client.awaitMatching(_ == "error unknown command: hello")

    test("closing the connection stops the pusher"):
      withServer: port =>
        val client = TestClient(s"ws://localhost:$port/ticker")
        client.send("subscribe AAPL")
        client.awaitMatching(_.startsWith("AAPL "))
        assert(app.Ticker.running.get() == 1)

        client.ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get()
        eventually(app.Ticker.running.get() == 0)
