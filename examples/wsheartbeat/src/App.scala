package app

// A client that disappears without closing its connection (a laptop going to
// sleep, a dropped mobile connection, a proxy silently forgetting the
// connection) would otherwise not be noticed for a long time: TCP only reports
// an error once it tries to send something and gives up, which can take many
// minutes. Until then, the handler would sit in `receive()`.
//
// Keg therefore sends a ping to every connection at a regular interval.
// Clients answer pings automatically (browsers do so without any JavaScript),
// so a live client always sends something back. If nothing at all has been
// received from a client for longer than a timeout, keg presumes it dead and
// drops the connection. The handler then sees `Closed` with code 1006
// (Abnormal), like for any other connection that ends without a close
// handshake.
//
// Both durations can be set per endpoint with `keg.Ws.Settings`. Shorter
// values detect dead clients sooner, at the cost of more traffic.
//
// Full source and tests: [examples/wsheartbeat](examples/wsheartbeat)

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.*

//snippet:start
class Echo(settings: keg.Ws.Settings):

  /** For tests: the number of open connections, and how the last one ended. */
  val connections = AtomicInteger()
  val lastStatus = AtomicReference[keg.Ws.CloseStatus]()

  @keg.websocket("/echo")
  def echo(): keg.WsResponse = keg.WsResponse(handle, settings)

  private def handle(conn: keg.WsConnection): Unit =
    connections.incrementAndGet()
    try
      var open = true
      while open do
        conn.receive() match
          case keg.Ws.Text(text)   => conn.send(keg.Ws.Text(text))
          case keg.Ws.Binary(data) => conn.send(keg.Ws.Binary(data))
          case keg.Ws.Closed(status) =>
            if status.code == keg.Ws.CloseStatus.Abnormal then
              println("Connection lost (no close handshake)")
            lastStatus.set(status)
            open = false
    finally connections.decrementAndGet()

  val routes = keg.routes()

val echo = Echo(keg.Ws.Settings(keepaliveInterval = 10.seconds, keepaliveTimeout = 30.seconds))
//snippet:end

val server = keg.Server(echo.routes)

@main
def main() =
  server.start()
