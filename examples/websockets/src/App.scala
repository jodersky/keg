package app

// A websocket handler is a plain function from a `keg.WsConnection` to `Unit`.
// It runs on its own virtual thread, using blocking calls to `receive()` and
// `send()`. Blocking gives you backpressure in both directions: a slow peer
// slows down `send()`, and keg stops reading from the network while the handler
// is not calling `receive()`.
//
// The handler owns the connection: when it returns, the connection is closed
// (with code 1011 if it threw). `receive()` returns `Ws.Closed` as its last
// event, however the connection ended.
//
//snippet:start
@keg.websocket("/hello/:x")
def hello(x: String): keg.RawResponse =
  if x != "secret" then
    // you can also return a normal HTTP response in a websocket handler if you
    // want to
    keg.Response("Unauthorized", status = 401)
  else
    // The handler runs on its own virtual thread once the connection is
    // established. It owns the connection, which is closed when it returns.
    keg.WsResponse: conn =>
      conn.send(keg.Ws.Text("hello world"))

      var open = true
      while open do
        // receive() blocks until the next message arrives
        conn.receive() match
          case keg.Ws.Text(txt) =>
            // send() blocks while the send queue is full
            conn.send(keg.Ws.Text(s"echo: $txt"))
          case keg.Ws.Binary(data) =>
            conn.send(keg.Ws.Binary(data))
          case keg.Ws.Closed(status) =>
            // the last event, however the connection ended
            println(s"Connection closed: ${status.code} ${status.reason}")
            open = false
//snippet:end
//
// `send()`, `close()`, `abort()` and `awaitClose()` may be called from any
// thread, for example to push server-side events to the client while the
// handler thread is waiting in `receive()`. `close()` never blocks: it sends
// the queued messages and a Close frame in the background, and if the peer
// does not complete the close handshake within a timeout, the connection is
// dropped. `abort()` drops it at once, and `awaitClose()` waits until the
// connection has ended and tells you how.
//
// Keg answers pings, and sends keepalive pings itself to detect and drop
// connections to peers that stop responding. The timeouts can be set per
// endpoint with `keg.WsResponse(handler, keg.Ws.Settings(...))`.
//
// The following examples show common patterns. Each one is a complete
// application with tests in the `examples` directory.

val server = keg.Server(keg.routes())

@main
def main() =
  server.start()
