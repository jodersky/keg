package app

// A stock ticker, where two threads share one connection. The client sends commands such as `subscribe AAPL` and `unsubscribe AAPL`.
// Meanwhile, the server pushes prices for the current subscriptions every
// 100ms, independently of what the client sends.
//
// - The handler thread reads commands with `receive()` and replies to them.
// - A second thread pushes prices with `send()`.
//
// Both threads call `send()`, which is safe. The set of subscriptions is
// shared between them, so it is a concurrent set.
//
// The part that is easy to get wrong is shutdown. When the client goes away,
// the reader sees `Closed` and must stop the pusher, otherwise the pusher
// thread would leak. The pusher may also notice first, when a `send()` fails;
// it then just exits, and the reader stops when `Closed` arrives.
//
// Full source and tests: [examples/wsticker](examples/wsticker)

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

object Ticker:
  /** Number of running pusher threads, so that tests can check that they stop. */
  val running = AtomicInteger()

  /** A made-up but deterministic price. */
  def price(symbol: String, tick: Long): Double =
    val h = math.abs(symbol.hashCode)
    100 + h % 100 + 5 * math.sin(tick / 10.0 + h)

//snippet:start
@keg.websocket("/ticker")
def ticker(): keg.WsResponse = keg.WsResponse: ws =>
  val symbols = ConcurrentHashMap.newKeySet[String]()

  val pusher = Thread.ofVirtual().start: () =>
    Ticker.running.incrementAndGet()
    try
      var tick = 0L
      while true do
        symbols.forEach: symbol =>
          ws.send(keg.Ws.Text(f"$symbol ${Ticker.price(symbol, tick)}%.2f"))
        tick += 1
        Thread.sleep(100)
    catch
      case _: InterruptedException => // stopped by the reader
      case _: java.io.IOException  => // the connection is closing or failed
    finally
      Ticker.running.decrementAndGet()

  try
    var open = true
    while open do
      ws.receive() match
        case keg.Ws.Text(s"subscribe $symbol") =>
          symbols.add(symbol)
          ws.send(keg.Ws.Text(s"ok subscribe $symbol"))
        case keg.Ws.Text(s"unsubscribe $symbol") =>
          symbols.remove(symbol)
          ws.send(keg.Ws.Text(s"ok unsubscribe $symbol"))
        case keg.Ws.Text(other) =>
          ws.send(keg.Ws.Text(s"error unknown command: $other"))
        case keg.Ws.Binary(_) =>
          ws.send(keg.Ws.Text("error binary messages are not supported"))
        case keg.Ws.Closed(_) =>
          open = false
  finally
    pusher.interrupt()
    pusher.join()
//snippet:end

val server = keg.Server(keg.routes())

@main
def main() =
  server.start()
