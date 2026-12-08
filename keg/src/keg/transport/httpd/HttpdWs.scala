package keg.transport.httpd

import keg.httpd as h
import keg.httpd.websocket.{WebSocket, WsMessage, WsOptions, WsSession}
import keg.model.{Ws, WsConnection, WsResponse}
import keg.transport.Platform

import java.nio.charset.StandardCharsets
import java.util.concurrent.locks.ReentrantLock
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal

/** Keg websockets on httpd's websocket sessions.
  *
  * httpd decodes frames, answers pings, pings silent peers and does the
  * closing handshake; its `send` writes synchronously. Keg's `send` queues
  * instead, and `close` sends its Close frame after the queued messages, so
  * every connection has a writer thread that drains a send queue, as in
  * [[keg.transport.UndertowWs]]. This also means that application threads
  * never write to the socket themselves, so interrupting them can't break the
  * connection.
  *
  * Keg has no shutdown event: when the server stops, connections are closed
  * with 1001 (going away), after the queued messages.
  */
private[httpd] object HttpdWs:

  val SendQueueSize = 16

  def serve(req: h.Request, res: h.Response, ws: WsResponse): Unit =
    val options = WsOptions(
      pingInterval = ws.settings.keepaliveInterval,
      pingTimeout = ws.settings.keepaliveTimeout,
      closeTimeout = ws.settings.closeTimeout
    )
    WebSocket.accept(req, res, options): session =>
      val conn = Connection(session, ws.settings)
      conn.start()
      var code = Ws.CloseStatus.InternalError
      try
        ws.handler(conn)
        code = Ws.CloseStatus.Normal
      catch
        case NonFatal(e) =>
          scribe.error("Websocket handler failed", e)
      finally
        conn.close(code, "")
        // Wait for the end, consuming what the handler left unread, so that
        // the peer's answer to our Close frame is seen. Bounded by the close
        // timeout.
        conn.drain()

  private enum State:
    case Open, Closing, Closed

  private class Connection(session: WsSession, settings: Ws.Settings) extends WsConnection:

    private val lock = ReentrantLock()
    private val notFull = lock.newCondition()
    private val notEmpty = lock.newCondition()
    // guarded by `lock`
    private val outbox = java.util.ArrayDeque[Ws.Data]()
    private var pendingClose: Ws.CloseStatus | Null = null // sent after the outbox
    private var state = State.Open

    def start(): Unit =
      Platform.startThread("keg-ws-writer")(writeLoop())
      Platform.startThread("keg-ws-watcher"):
        session.awaitClose()
        ended()

    /** The session is over: wake up everyone. */
    private def ended(): Unit =
      lock.lock()
      try
        state = State.Closed
        outbox.clear()
        pendingClose = null
        notFull.signalAll()
        notEmpty.signalAll()
      finally lock.unlock()

    // -- WsConnection ----------------------------------------------------------

    def send(message: Ws.Data): Unit =
      lock.lockInterruptibly() // throws at once if the interrupt flag is set
      try
        while state == State.Open && outbox.size >= SendQueueSize do notFull.await()
        if state != State.Open then throw Ws.ConnectionClosedException()
        outbox.add(message)
        notEmpty.signal()
      finally lock.unlock()

    def receive(): Ws.Event =
      session.receive() match // throws at once if the interrupt flag is set
        case WsMessage.Text(t) => Ws.Text(t)
        case WsMessage.Binary(b) => Ws.Binary(b)
        case WsMessage.Shutdown =>
          close(Ws.CloseStatus.GoingAway, "")
          receive()
        case c: WsMessage.Closed =>
          ended() // so that a send right after this fails, as documented
          Ws.Closed(status(c))

    def close(code: Int, reason: String): Unit =
      require(Ws.CloseStatus.isSendable(code), s"close code $code may not be sent")
      require(
        reason.getBytes(StandardCharsets.UTF_8).length <= 123,
        "close reason must not exceed 123 UTF-8 bytes"
      )
      lock.lock()
      try
        if state == State.Open then
          state = State.Closing
          pendingClose = Ws.CloseStatus(code, reason)
          notFull.signalAll() // blocked senders throw
          notEmpty.signal()
          // httpd times out the handshake once our Close frame is sent; this
          // covers a peer too slow to receive the queued messages before it
          Platform.startThread("keg-ws-close-timeout"):
            if session.awaitClose(settings.closeTimeout).isEmpty then session.abort()
      finally lock.unlock()

    def abort(): Unit =
      lock.lock()
      try
        outbox.clear()
        pendingClose = null
      finally lock.unlock()
      session.abort()

    def awaitClose(): Ws.CloseStatus = status(session.awaitClose())

    def awaitClose(timeout: FiniteDuration): Option[Ws.CloseStatus] =
      session.awaitClose(timeout).map(status)

    // httpd explains abnormal ends (1006) in the reason ("aborted", "close
    // timeout"...); keg reports them without one
    private def status(c: WsMessage.Closed) =
      Ws.CloseStatus(c.code, if c.code == Ws.CloseStatus.Abnormal then "" else c.reason)

    /** Consume messages until the session is over. */
    def drain(): Unit =
      while session.receive() match
          case _: WsMessage.Closed => false
          case WsMessage.Shutdown => true // closing already
          case _ => true
      do ()

    // -- writing ----------------------------------------------------------------

    /** Runs until the Close frame is sent, or the session is over. */
    private def writeLoop(): Unit =
      try
        var running = true
        while running do
          lock.lock()
          val next: Ws.Data | Ws.CloseStatus | Null =
            try
              while state == State.Open && outbox.isEmpty do notEmpty.await()
              if state == State.Closed then null
              else if !outbox.isEmpty then
                notFull.signal()
                outbox.poll()
              else
                val c = pendingClose
                pendingClose = null
                c
            finally lock.unlock()

          next match
            case Ws.Text(data) => session.send(data)
            case Ws.Binary(data) => session.send(data)
            case Ws.CloseStatus(code, reason) =>
              session.close(code, reason)
              running = false
            case null => running = false
      catch
        case e: java.io.IOException =>
          // the session is closing (e.g. the peer closed) or failed; it ends
          // by itself
          scribe.debug(s"Websocket write failed: $e")
        case _: InterruptedException => session.abort()
