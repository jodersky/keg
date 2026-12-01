package keg.model

import scala.concurrent.duration.*

object Ws:

  /** What can be sent. */
  sealed trait Data

  /** What can be received. */
  sealed trait Event

  case class Text(data: String) extends Data, Event
  case class Binary(data: Array[Byte]) extends Data, Event

  /** The connection has ended. Always the last event: once returned, every
    * later `receive()` returns it again. */
  case class Closed(status: CloseStatus) extends Event

  /** How a connection ended.
    *
    * `code` is the code from the peer's Close frame, whichever side started
    * the close. Two codes are only ever reported, never sent:
    *   - 1005 (NoStatus): the peer's Close frame had no code
    *   - 1006 (Abnormal): the connection ended without the peer sending a
    *     Close frame (dropped, keepalive timeout, close timeout or `abort()`)
    *
    * See https://datatracker.ietf.org/doc/html/rfc6455#section-7.4
    */
  case class CloseStatus(code: Int, reason: String)

  object CloseStatus:
    val Normal = 1000
    val GoingAway = 1001
    val ProtocolError = 1002
    val Unsupported = 1003
    val NoStatus = 1005
    val Abnormal = 1006
    val InvalidData = 1007
    val PolicyViolation = 1008
    val TooBig = 1009
    val MissingExtension = 1010
    val InternalError = 1011

    /** Whether `code` may be sent in a Close frame. */
    def isSendable(code: Int): Boolean =
      code >= 1000 && code <= 4999 && code != 1004 && code != NoStatus && code != Abnormal && code != 1015

  /** Thrown by `send()` once the connection is closing or closed. The final
    * status is reported by `receive()`. */
  class ConnectionClosedException
      extends java.io.IOException("websocket connection is closing or closed")

  /** Timing settings of a websocket connection.
    *
    * @param closeTimeout
    *   After `close()`, how long to wait for the queued messages to be sent and
    *   the peer to answer with its own Close frame, before aborting the
    *   connection.
    * @param keepaliveInterval
    *   How often to send a ping to the peer. Pings are answered automatically
    *   by websocket clients, including browsers.
    * @param keepaliveTimeout
    *   If nothing at all is received from the peer for this long, it is
    *   presumed dead and the connection is aborted. Should be well above
    *   `keepaliveInterval`.
    */
  case class Settings(
      closeTimeout: FiniteDuration = 10.seconds,
      keepaliveInterval: FiniteDuration = 30.seconds,
      keepaliveTimeout: FiniteDuration = 75.seconds
  )

/** A server-side websocket connection with a blocking API.
  *
  * The handler given to [[WsResponse]] runs on its own thread and owns the
  * connection. When it returns, the transport calls `close(1000, "")`; if it
  * throws, `close(1011, "")`. Either does nothing if the handler had already
  * closed. Messages that were received but not read by then are discarded.
  * Helper threads started by the handler should therefore be stopped before
  * it returns.
  *
  * The transport answers pings and sends keepalive pings itself; they are never
  * visible here. See [[Ws.Settings]].
  *
  * Thread safety: `send`, `close` and `abort` may be called from any thread.
  * `receive` may be called from one thread at a time.
  *
  * Interruption: an interrupt only cancels the calling thread's wait in `send`
  * or `receive`. It never changes the connection's state, loses a received
  * message, or puts a partial frame on the wire. If the thread's interrupt
  * flag is already set on entry, they throw `InterruptedException` at once.
  */
trait WsConnection:

  /** Queues a message for sending. Messages are sent in order.
    *
    * Blocks while the send queue is full; this is what slows down a sender
    * whose peer is not keeping up.
    *
    * @throws Ws.ConnectionClosedException if `close()` or `abort()` has been
    *   called, the peer has closed, or the connection failed, including while
    *   this call was blocked. The message was not queued.
    * @throws InterruptedException if interrupted while waiting for space. The
    *   message was not queued; the connection is unaffected.
    */
  def send(message: Ws.Data): Unit

  /** Returns the next event, blocking until one arrives.
    *
    * Messages received before the connection ended are returned first. Then
    * `Closed` is returned, on this and every later call, however the
    * connection ended.
    *
    * Messages are only read from the network while there is room in a small
    * buffer, so a handler that is slow to call `receive()` slows down the peer.
    *
    * After calling `close()`, keep calling `receive()` until `Closed` to read
    * messages the peer sent before it saw the Close frame. That loop always
    * ends: if the peer does not answer within the close timeout, the connection
    * is aborted.
    *
    * @throws InterruptedException if interrupted while waiting. No event was
    *   consumed; the connection is unaffected.
    */
  def receive(): Ws.Event

  /** Starts the closing handshake. Never blocks.
    *
    * From this point on, `send()` throws. Messages already queued are sent
    * first, then the Close frame. If that has not happened and the peer has not
    * answered with its own Close frame within the close timeout, the connection
    * is aborted. A peer too slow to receive the queued messages in that time is
    * therefore cut off.
    *
    * Only the first call has an effect, and it does nothing if the connection
    * is already closing or has ended.
    *
    * @throws IllegalArgumentException if `code` may not be sent (1004, 1005,
    *   1006, 1015, or outside 1000..4999) or `reason` exceeds 123 UTF-8 bytes.
    *   Checked before anything else.
    */
  def close(code: Int = Ws.CloseStatus.Normal, reason: String = ""): Unit

  /** Discards unsent messages, including a pending Close frame, and drops the
    * connection without a Close frame. `receive()` then returns `Closed` with
    * code 1006, and the peer sees an abnormal close too.
    *
    * Never blocks, never throws, and does nothing if the connection has already
    * ended.
    */
  def abort(): Unit

  /** Blocks until the connection has ended, however it ended (closed by either
    * side, aborted, timed out or failed), and returns how it ended.
    *
    * Does not start closing by itself, and does not consume messages: the
    * reader still receives everything up to `Closed`, which carries the same
    * status. Thanks to the close timeout and keepalive, this always returns
    * eventually once `close()` has been called.
    *
    * Any number of threads may call it.
    *
    * @throws InterruptedException if interrupted while waiting. The connection
    *   is unaffected.
    */
  def awaitClose(): Ws.CloseStatus

  /** Like `awaitClose()`, but gives up after `timeout`.
    *
    * @return None if the connection had not ended in time.
    */
  def awaitClose(timeout: FiniteDuration): Option[Ws.CloseStatus]
