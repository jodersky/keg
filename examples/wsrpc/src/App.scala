package app

// Request/response (RPC) over a websocket. The client sends requests such as
//
// ```json
// {"id": 1, "method": "add", "params": [1, 2]}
// ```
//
// and the server answers each one with a response carrying the same id:
//
// ```json
// {"id": 1, "result": 3}
// ```
//
// Every request runs on its own virtual thread, so a slow request does not
// hold up the ones behind it, and responses can arrive in a different order
// than the requests were sent. That is what the ids are for.
//
// The number of requests in flight per connection is limited by a semaphore.
// When the limit is reached, the reader blocks before calling `receive()`
// again, and keg stops reading from the network: a client that sends requests
// faster than they can be handled is slowed down instead of piling up threads.
//
// When the connection closes, requests that are still running are interrupted,
// and the handler waits for them to finish before returning.
//
// Full source and tests: [examples/wsrpc](examples/wsrpc)

import java.util.concurrent.{Executors, Semaphore}
import scala.util.control.NonFatal

//snippet:start
def call(method: String, params: ujson.Value): ujson.Value = method match
  case "add"   => ujson.Num(params.arr.map(_.num).sum)
  case "upper" => ujson.Str(params.str.toUpperCase)
  case "sleep" => // a slow request
    Thread.sleep(params.num.toLong)
    params
  case other => throw IllegalArgumentException(s"unknown method: $other")

def handle(request: String): String =
  var id: ujson.Value = ujson.Null
  val response =
    try
      val req = ujson.read(request)
      id = req.obj.getOrElse("id", ujson.Null)
      val params = req.obj.getOrElse("params", ujson.Null)
      ujson.Obj("id" -> id, "result" -> call(req("method").str, params))
    catch case NonFatal(e) => ujson.Obj("id" -> id, "error" -> e.getMessage)
  ujson.write(response)

@keg.websocket("/rpc")
def rpc(): keg.WsResponse = keg.WsResponse: ws =>
  val executor = Executors.newVirtualThreadPerTaskExecutor()
  val slots = Semaphore(16)
  try
    var open = true
    while open do
      ws.receive() match
        case keg.Ws.Text(request) =>
          slots.acquire()
          try
            executor.execute: () =>
              try ws.send(keg.Ws.Text(handle(request)))
              catch
                case _: InterruptedException => // the connection closed
                case _: java.io.IOException  => // the connection is closing or failed
              finally slots.release()
          catch
            case e: Throwable =>
              slots.release() // the task was never scheduled
              throw e
        case keg.Ws.Binary(_) => ws.close(keg.Ws.CloseStatus.Unsupported, "text only")
        case keg.Ws.Closed(_) => open = false
  finally
    executor.shutdownNow() // interrupts requests that are still running...
    executor.close() // ...and waits for them to finish
//snippet:end

val server = keg.Server(keg.routes())

@main
def main() =
  server.start()
