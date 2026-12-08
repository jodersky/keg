package loadtest

import java.nio.ByteBuffer
import io.undertow.{Undertow, UndertowOptions}
import io.undertow.server.{HttpHandler, HttpServerExchange}
import io.undertow.util.{Headers, Methods}
import Endpoints.*

/** Undertow, used as it is meant to be: trivial handlers run on its IO
  * threads, request bodies are read asynchronously, and blocking work is
  * dispatched to its worker pool. Thread counts are Undertow's defaults (IO
  * threads: one per CPU; workers: 8 per IO thread). HTTP/2 is enabled, for
  * clients that start with the preface (prior knowledge).
  */
object UndertowServer:
  def start(config: Config): Unit =
    val hello = ByteBuffer.wrap(Hello).asReadOnlyBuffer()
    val ok = ByteBuffer.wrap(Ok).asReadOnlyBuffer()
    val handler = new HttpHandler:
      def handleRequest(ex: HttpServerExchange): Unit =
        val method = ex.getRequestMethod
        ex.getRequestPath match
          case "/plaintext" if method == Methods.GET =>
            send(ex, Text, hello.duplicate())
          case "/echo" if method == Methods.POST =>
            ex.getRequestReceiver.receiveFullBytes((ex, body) => send(ex, Binary, ByteBuffer.wrap(body)))
          case "/wait" if method == Methods.GET =>
            ex.dispatch: () =>
              Thread.sleep(config.waitMillis)
              send(ex, Text, ok.duplicate())
          case _ =>
            ex.setStatusCode(404)
            send(ex, Text, ByteBuffer.wrap(NotFound))
    Undertow.builder()
      .addHttpListener(config.port, "::")
      .setServerOption(UndertowOptions.ENABLE_HTTP2, true)
      .setHandler(handler)
      .build()
      .start()

  private def send(ex: HttpServerExchange, contentType: String, body: ByteBuffer): Unit =
    ex.getResponseHeaders.put(Headers.CONTENT_TYPE, contentType)
    ex.getResponseHeaders.put(Headers.CONTENT_LENGTH, body.remaining().toLong)
    ex.getResponseSender.send(body)
