import utest.*

import java.net.URI
import java.net.http.{HttpClient, WebSocket, WebSocketHandshakeException}
import java.util.concurrent.{CompletableFuture, CompletionStage, ExecutionException, TimeUnit}

object AppTest extends TestSuite:

  def withServer[T](f: Int => T): T =
    val server = app.server.copy(listeners = List(keg.Listener.Http("localhost", 0)))
    server.start()
    try f(server.serverPort())
    finally server.stop()

  val tests = Tests:

    test("progress"):
      withServer: port =>
        val messages = collection.mutable.ArrayBuffer.empty[String]
        val closed = CompletableFuture[Int]()
        HttpClient
          .newHttpClient()
          .newWebSocketBuilder()
          .buildAsync(
            URI.create(s"ws://localhost:$port/jobs/5"),
            new WebSocket.Listener:
              override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
                messages.synchronized(messages += data.toString)
                ws.request(1)
                null
              override def onClose(ws: WebSocket, code: Int, reason: String): CompletionStage[?] =
                closed.complete(code)
                null
          )
          .get()

        assert(closed.get(10, TimeUnit.SECONDS) == keg.Ws.CloseStatus.Normal)
        assert(messages.synchronized(messages.toSeq) == Seq(
          "progress 1/5",
          "progress 2/5",
          "progress 3/5",
          "progress 4/5",
          "progress 5/5",
          "done 15"
        ))

    test("bad parameters are rejected before the upgrade"):
      withServer: port =>
        val ex = assertThrows[ExecutionException]:
          HttpClient
            .newHttpClient()
            .newWebSocketBuilder()
            .buildAsync(URI.create(s"ws://localhost:$port/jobs/1000"), new WebSocket.Listener {})
            .get()
        val handshake = ex.getCause.asInstanceOf[WebSocketHandshakeException]
        assert(handshake.getResponse.statusCode() == 400)
