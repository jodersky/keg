package keg.transport

import io.undertow.websockets.WebSocketConnectionCallback
import io.undertow.websockets.core.{
  AbstractReceiveListener,
  BufferedBinaryMessage,
  BufferedTextMessage,
  CloseMessage,
  WebSocketChannel,
  WebSockets
}
import io.undertow.websockets.spi.WebSocketHttpExchange
import keg.model.{Ws, WsConnection}

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.{CompletableFuture, LinkedBlockingQueue, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal

/** Websocket support for Undertow, with blocking connections served by
  * virtual threads.
  *
  * Every connection has two threads: the handler thread, which runs the
  * application's handler, and a writer thread, which drains the send queue
  * with Undertow's blocking send methods.
  *
  * Receiving: Undertow delivers inbound frames via callbacks on its IO
  * threads, which must never block. Messages are therefore put into a queue,
  * and reading from the network is suspended while the queue holds more than
  * `ReceiveHighWater` messages. It is resumed once the handler has drained it
  * to `ReceiveLowWater`. This propagates backpressure to the peer through TCP.
  * Once the connection is closing, reading is never suspended, so that the
  * peer's Close frame is always seen.
  *
  * Sending: `send` puts messages into a bounded queue and blocks while it is
  * full. The writer thread writes them out, so a slow peer slows down senders.
  *
  * Pings are answered by Undertow. Keepalive pings and the close timeout run
  * as timers on the connection's IO thread.
  */
private[transport] object UndertowWs:

  val ReceiveHighWater = 16
  val ReceiveLowWater = 4
  val SendQueueSize = 16

  private val ids = AtomicLong()

  def callback(handler: WsConnection => Unit, settings: Ws.Settings): WebSocketConnectionCallback =
    (exchange: WebSocketHttpExchange, channel: WebSocketChannel) =>
      channel.suspendReceives()
      val conn = Connection(ids.incrementAndGet(), channel, settings)
      // Fires however the channel ends: close handshake, abort, network
      // failure, or the peer process dying.
      channel.addCloseTask(_ => conn.channelClosed())
      channel.getReceiveSetter.set(conn.listener)
      channel.resumeReceives()
      conn.start(handler)

  private enum State:
    case Open, Closing, Closed

  private class Connection(id: Long, channel: WebSocketChannel, settings: Ws.Settings) extends WsConnection:

    // -- receiving -----------------------------------------------------------

    private val inbox = LinkedBlockingQueue[Ws.Event]()

    // Only modified on the channel's IO thread, which is also the thread that
    // calls suspendReceives/resumeReceives.
    @volatile private var suspended = false

    // Set once closing starts; flow control is off from then on.
    @volatile private var closing = false

    // Set once the handler has returned; from then on nobody reads the inbox.
    @volatile private var discarding = false

    // The status from the peer's Close frame, if one was received.
    @volatile private var peerStatus: Ws.CloseStatus = null

    // When anything was last received from the peer, for keepalive.
    @volatile private var lastSeen = System.nanoTime()

    // Completed by the channel's close task, with the final status.
    private val ended = CompletableFuture[Ws.CloseStatus]()

    // -- sending -------------------------------------------------------------

    private val lock = ReentrantLock()
    private val notFull = lock.newCondition()
    private val notEmpty = lock.newCondition()
    // The following are guarded by `lock`.
    private val outbox = java.util.ArrayDeque[Ws.Data]()
    private var pendingClose: Ws.CloseStatus = null // sent after the outbox drains
    private var state = State.Open

    // -- lifecycle -----------------------------------------------------------

    def start(handler: WsConnection => Unit): Unit =
      Thread.ofVirtual().name(s"keg-ws-$id-writer").start(() => writeLoop())
      scheduleKeepalive()
      Thread.ofVirtual().name(s"keg-ws-$id").start: () =>
        var code = Ws.CloseStatus.InternalError
        try
          handler(this)
          code = Ws.CloseStatus.Normal
        catch
          case NonFatal(e) =>
            if channel.isOpen then scribe.error("Websocket handler failed", e)
            else scribe.debug(s"Websocket handler failed after the connection ended: $e")
        finally
          close(code, "")
          handlerDone()

    /** Close task of the channel. */
    def channelClosed(): Unit =
      lock.lock()
      try
        state = State.Closed
        outbox.clear()
        pendingClose = null
        notFull.signalAll()
        notEmpty.signalAll()
      finally lock.unlock()
      val status = Option(peerStatus).getOrElse(Ws.CloseStatus(Ws.CloseStatus.Abnormal, ""))
      // Bypasses `enqueue`: it must always be delivered, and must not trigger
      // flow control.
      inbox.put(Ws.Closed(status))
      ended.complete(status)

    private def handlerDone(): Unit =
      // Keep reading after the handler is gone, otherwise we could never see
      // the peer's reply to our Close frame.
      discarding = true
      inbox.clear()
      if suspended then scheduleResume()

    // -- WsConnection --------------------------------------------------------

    def send(message: Ws.Data): Unit =
      lock.lockInterruptibly() // throws at once if the interrupt flag is set
      try
        while state == State.Open && outbox.size >= SendQueueSize do notFull.await()
        if state != State.Open then throw Ws.ConnectionClosedException()
        outbox.add(message)
        notEmpty.signal()
      finally lock.unlock()

    def receive(): Ws.Event =
      inbox.take() match // throws at once if the interrupt flag is set
        case e: Ws.Closed =>
          // Put it back so that this and any other receive() call keeps
          // returning it, instead of blocking forever.
          inbox.put(e)
          e
        case e =>
          if suspended && inbox.size <= ReceiveLowWater then scheduleResume()
          e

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
          startClosing()
      finally lock.unlock()

    def abort(): Unit =
      lock.lock()
      try
        if state != State.Closed then
          outbox.clear()
          pendingClose = null
      finally lock.unlock()
      // Runs the close task, which sets the state to Closed and wakes up
      // everyone. Any blocked write fails.
      org.xnio.IoUtils.safeClose(channel)

    def awaitClose(): Ws.CloseStatus =
      ended.get() // never completes exceptionally

    def awaitClose(timeout: FiniteDuration): Option[Ws.CloseStatus] =
      try Some(ended.get(timeout.toNanos, TimeUnit.NANOSECONDS))
      catch case _: TimeoutException => None

    // -- internals -----------------------------------------------------------

    /** Must be called once, when the state goes from Open to Closing. */
    private def startClosing(): Unit =
      closing = true
      if suspended then scheduleResume()
      channel.getIoThread.executeAfter(
        () => if channel.isOpen then abort(),
        settings.closeTimeout.toMillis,
        TimeUnit.MILLISECONDS
      )

    /** Run by the writer thread until the connection is closing and the queue
      * is drained, or it has closed. */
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
                val c = pendingClose // null if the peer started the close
                pendingClose = null
                c
            finally lock.unlock()

          next match
            case Ws.Text(data)   => WebSockets.sendTextBlocking(data, channel)
            case Ws.Binary(data) => WebSockets.sendBinaryBlocking(ByteBuffer.wrap(data), channel)
            case Ws.CloseStatus(code, reason) =>
              WebSockets.sendCloseBlocking(code, reason, channel)
              running = false
            case null => running = false
      catch
        case e: java.io.IOException =>
          scribe.debug(s"Websocket write failed: $e")
          abort()
        case _: InterruptedException => // nobody interrupts the writer, but just in case
          abort()

    /** Called on the IO thread for every inbound message. */
    private def enqueue(event: Ws.Event): Unit =
      if !discarding then
        inbox.put(event) // unbounded queue, never blocks
        if !suspended && !closing && inbox.size >= ReceiveHighWater then
          suspended = true
          channel.suspendReceives()
          // The handler may have drained the inbox before it could see
          // `suspended`, in which case it will not schedule a resume. Any
          // take after this point will see it.
          resumeIfDrained()

    /** Must run on the IO thread. */
    private def resumeIfDrained(): Unit =
      if suspended && (discarding || closing || inbox.size <= ReceiveLowWater) then
        suspended = false
        if channel.isOpen then channel.resumeReceives()

    private def scheduleResume(): Unit =
      channel.getIoThread.execute(() => resumeIfDrained())

    private def scheduleKeepalive(): Unit =
      channel.getIoThread.executeAfter(
        () => keepalive(),
        settings.keepaliveInterval.toMillis,
        TimeUnit.MILLISECONDS
      )

    /** Runs on the IO thread. */
    private def keepalive(): Unit =
      if channel.isOpen then
        val now = System.nanoTime()
        // While reads are suspended, we are not reading the peer's replies,
        // so its silence says nothing.
        if suspended then lastSeen = now
        if now - lastSeen > settings.keepaliveTimeout.toNanos then
          scribe.debug(s"Websocket peer has not responded for ${settings.keepaliveTimeout}, aborting")
          abort()
        else
          if !channel.isCloseFrameSent then
            try WebSockets.sendPing(ByteBuffer.allocate(0), channel, null)
            catch case NonFatal(e) => scribe.debug(s"Failed to send keepalive ping: $e")
          scheduleKeepalive()

    /** The peer sent a Close frame. Runs on the IO thread. */
    private def remoteClose(message: BufferedBinaryMessage): Unit =
      val data = message.getData
      val status =
        try
          val buffer = WebSockets.mergeBuffers(data.getResource*)
          if buffer.remaining() >= 2 then
            val cm = CloseMessage(buffer)
            Ws.CloseStatus(cm.getCode, cm.getReason)
          else Ws.CloseStatus(Ws.CloseStatus.NoStatus, "")
        finally data.free()
      peerStatus = status

      lock.lock()
      try
        // Whoever started it, the peer will not read anything we send from now
        // on except our Close frame, so drop what is queued.
        outbox.clear()
        pendingClose = null
        if state == State.Open then
          state = State.Closing
          notFull.signalAll()
          notEmpty.signal()
          startClosing()
      finally lock.unlock()

      // Answer with our own Close frame, unless we have sent one already.
      // Undertow closes the connection once it has been written.
      if !channel.isCloseFrameSent then
        try
          if Ws.CloseStatus.isSendable(status.code) then
            WebSockets.sendClose(status.code, status.reason, channel, null)
          else WebSockets.sendClose(ByteBuffer.allocate(0), channel, null)
        catch case NonFatal(e) => scribe.debug(s"Failed to answer websocket close: $e")

    private def bytes(message: BufferedBinaryMessage): Array[Byte] =
      val data = message.getData
      try WebSockets.mergeBuffers(data.getResource*).array()
      finally data.free()

    val listener = new AbstractReceiveListener:
      override def onFullTextMessage(channel: WebSocketChannel, message: BufferedTextMessage): Unit =
        lastSeen = System.nanoTime()
        enqueue(Ws.Text(message.getData))

      override def onFullBinaryMessage(channel: WebSocketChannel, message: BufferedBinaryMessage): Unit =
        lastSeen = System.nanoTime()
        enqueue(Ws.Binary(bytes(message)))

      override def onFullPingMessage(channel: WebSocketChannel, message: BufferedBinaryMessage): Unit =
        lastSeen = System.nanoTime()
        super.onFullPingMessage(channel, message) // answers with a pong

      override def onFullPongMessage(channel: WebSocketChannel, message: BufferedBinaryMessage): Unit =
        lastSeen = System.nanoTime()
        super.onFullPongMessage(channel, message)

      override def onFullCloseMessage(channel: WebSocketChannel, message: BufferedBinaryMessage): Unit =
        lastSeen = System.nanoTime()
        remoteClose(message)

      override def onError(channel: WebSocketChannel, error: Throwable): Unit =
        scribe.debug(s"Websocket error: $error")
        super.onError(channel, error) // closes the channel
