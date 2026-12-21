package app

// Streaming the progress of a long-running job.
//
// The client opens a connection to start a job. The server sends a message
// after every step, then the result, and then simply returns from the handler,
// which closes the connection.
//
// The handler never calls `receive()`, since the client has nothing to say
// here. If the client disconnects early, the next `send()` fails with a
// `ConnectionClosedException`, which ends the handler; keg only logs it at debug
// level, since the connection is already gone.
//
// Parameters are validated before the connection is upgraded, so a bad request
// still gets a regular HTTP error response.
//
// Full source and tests: [examples/wsprogress](examples/wsprogress)

//snippet:start
@keg.websocket("/jobs/:steps")
def job(steps: Int): keg.RawResponse =
  if steps < 1 || steps > 100 then
    keg.Response("steps must be between 1 and 100\n", status = 400)
  else
    keg.WsResponse: ws =>
      var total = 0L
      for i <- 1 to steps do
        Thread.sleep(50) // pretend to do some work
        total += i
        ws.send(keg.Ws.Text(s"progress $i/$steps"))
      ws.send(keg.Ws.Text(s"done $total"))
//snippet:end

val server = keg.Server(keg.routes())

@main
def main() =
  server.start()
