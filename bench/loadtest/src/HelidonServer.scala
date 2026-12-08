package loadtest

import io.helidon.http.HeaderNames
import io.helidon.webserver.WebServer
import io.helidon.webserver.http.{HttpRouting, ServerResponse}
import Endpoints.*

/** Helidon's web server (formerly Níma): like httpd, a virtual thread per
  * connection and per HTTP/2 stream, and blocking handlers. Helidon's
  * defaults; HTTP/2 comes with the helidon-webserver-http2 module.
  */
object HelidonServer:
  def start(config: Config): Unit =
    WebServer.builder()
      .host("::")
      .port(config.port)
      .routing((r: HttpRouting.Builder) =>
        r.get("/plaintext", (_, res) => send(res, Text, Hello))
          .post("/echo", (req, res) => send(res, Binary, req.content().as(classOf[Array[Byte]])))
          .get("/wait", (_, res) =>
            Thread.sleep(config.waitMillis)
            send(res, Text, Ok)
          )
        ()
      )
      .build()
      .start()

  private def send(res: ServerResponse, contentType: String, body: Array[Byte]): Unit =
    res.header(HeaderNames.CONTENT_TYPE, contentType)
    res.send(body)
