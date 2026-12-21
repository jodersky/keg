package app

// A chat server: every message a client sends is broadcast to everyone in the
// same room.
//
// The interesting part is slow clients. `send()` blocks while the peer is not
// keeping up, so a broadcaster that called `send()` on every subscriber in turn
// would be held up by the slowest one. Instead, each subscriber gets a bounded
// outbox and its own writer thread. Broadcasting only puts the message into the
// outboxes, which never blocks.
//
// When an outbox is full, the subscriber is not keeping up and we have to pick
// a policy. Here, the message is dropped for that subscriber. Other options are
// to disconnect it with `ws.abort()`, or to block the broadcaster (which brings
// back the problem we set out to avoid).
//
// Each connection therefore has two threads: the handler thread reads from
// the socket, and the writer thread writes to it.
//
// Full source and tests: [examples/wsbroadcast](examples/wsbroadcast)

import java.util.concurrent.{ArrayBlockingQueue, ConcurrentHashMap}
import java.util.concurrent.atomic.AtomicLong

//snippet:start
class Subscriber(ws: keg.WsConnection):
  private val outbox = ArrayBlockingQueue[String](64)
  val dropped = AtomicLong()

  /** Called by broadcasters. Never blocks. */
  def offer(message: String): Unit =
    if !outbox.offer(message) then dropped.incrementAndGet()

  /** Run by this subscriber's writer thread until it is interrupted or the
    * connection fails. */
  def writeLoop(): Unit =
    try
      while true do ws.send(keg.Ws.Text(outbox.take()))
    catch
      case _: InterruptedException => // the handler is done
      case _: java.io.IOException  => // the connection is closing or failed

class Room:
  private val subscribers = ConcurrentHashMap.newKeySet[Subscriber]()

  def join(s: Subscriber): Unit = subscribers.add(s)
  def leave(s: Subscriber): Unit = subscribers.remove(s)
  def broadcast(message: String): Unit = subscribers.forEach(_.offer(message))

  /** Total number of messages dropped for slow subscribers. */
  def dropped: Long =
    var n = 0L
    subscribers.forEach(s => n += s.dropped.get())
    n

// Rooms are created on demand and never removed, to keep the example short.
val rooms = ConcurrentHashMap[String, Room]()
def room(name: String): Room = rooms.computeIfAbsent(name, _ => Room())

@keg.websocket("/chat/:roomName/:user")
def chat(roomName: String, user: String): keg.WsResponse = keg.WsResponse: ws =>
  val r = room(roomName)
  val me = Subscriber(ws)
  val writer = Thread.ofVirtual().start(() => me.writeLoop())
  r.join(me)
  r.broadcast(s"* $user joined")

  // This thread is the reader.
  try
    var open = true
    while open do
      ws.receive() match
        case keg.Ws.Text(text) => r.broadcast(s"$user: $text")
        case keg.Ws.Binary(_)  => // not supported in this chat
        case keg.Ws.Closed(_)  => open = false
  finally
    r.leave(me)
    // Stop the writer before returning. Wherever it is blocked (waiting for
    // its outbox, or in send() waiting for room), the interrupt wakes it up.
    writer.interrupt()
    writer.join()
    r.broadcast(s"* $user left")

// Server-side code can broadcast too, for example from a regular HTTP endpoint.
@keg.post("/chat/:roomName")
def announce(roomName: String, req: keg.Request): String =
  room(roomName).broadcast(s"* announcement: ${req.text()}")
  "ok\n"
//snippet:end

val server = keg.Server(keg.routes())

@main
def main() =
  server.start()
