package keg.httpd.websocket

import keg.httpd.Tunnel
import java.io.{ByteArrayOutputStream, EOFException, IOException, InputStream}
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{CompletableFuture, LinkedBlockingDeque, Semaphore, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import scala.concurrent.duration.*
import scala.util.control.NonFatal

/** The implementation of [[WsSession]].
  *
  * Three threads are involved:
  *   - the application's, which sends and receives;
  *   - a reader, which decodes frames, answers pings and closes, and queues
  *     messages;
  *   - a keeper, which pings a silent client, and aborts the connection when
  *     the client stays silent or doesn't answer a close.
  * Frames are written under a lock, by any of them.
  */
private[websocket] final class Session(
  tunnel: Tunnel,
  options: WsOptions,
  val subprotocol: Option[String]
) extends WsSession:
  import Session.*

  // messages for receive(); data messages need a permit, so that the queue
  // is bounded but Shutdown and Closed can always be added
  private val queue = new LinkedBlockingDeque[WsMessage]()
  private val permits = new Semaphore(options.queueSize)
  @volatile private var last: WsMessage.Closed | Null = null // returned forever

  private val writeLock = new ReentrantLock()
  @volatile private var closeSent = false
  @volatile private var closeSentAt = 0L
  @volatile private var closedDelivered = false
  private val closedOnce = new AtomicBoolean(false)
  private val ended = new CompletableFuture[WsMessage.Closed]()

  @volatile private var lastReceived = System.nanoTime()
  // while the reader waits for room in the queue, the client isn't read, so
  // its silence doesn't count
  @volatile private var waitingForApp = false
  @volatile private var lastPing = System.nanoTime()
  @volatile private var abortReason: String | Null = null
  @volatile private var finished = false
  @volatile private var _shuttingDown = false

  private var reader: Thread | Null = null
  private var keeper: Thread | Null = null

  def start(): Unit =
    tunnel.readTimeout(Duration.Inf) // liveness is checked by the keeper
    reader = Thread.ofVirtual().name("websocket-reader").start(() => readLoop())
    keeper = Thread.ofVirtual().name("websocket-keeper").start(() => keepLoop())

  // --- application API -----------------------------------------------------

  def receive(): WsMessage =
    val l = last
    if l != null then return l
    queue.take() match
      case c: WsMessage.Closed =>
        last = c
        c
      case m @ (WsMessage.Text(_) | WsMessage.Binary(_)) =>
        permits.release()
        m
      case m => m

  def send(text: String): Unit = sendData(OpText, text.getBytes(UTF_8))
  def send(data: Array[Byte]): Unit = sendData(OpBinary, data)

  private def sendData(opcode: Int, payload: Array[Byte]): Unit =
    locked:
      if closeSent then throw new IOException("websocket is closed")
      writeFrame(opcode, payload)

  def close(code: Int, reason: String): Unit =
    require(validCode(code) && code != 1005 && code != 1006 && code != 1015, s"invalid close code: $code")
    val r = reason.getBytes(UTF_8)
    require(r.length <= 123, "close reason longer than 123 bytes")
    sendClose(code, r)

  def shuttingDown: Boolean = _shuttingDown

  def abort(): Unit = abort("aborted")

  def awaitClose(): WsMessage.Closed = ended.get()

  def awaitClose(timeout: FiniteDuration): Option[WsMessage.Closed] =
    try Some(ended.get(timeout.toNanos, TimeUnit.NANOSECONDS))
    catch case _: TimeoutException => None

  // --- server API ------------------------------------------------------------

  /** Called on server shutdown. */
  def signalShutdown(): Unit =
    if !_shuttingDown then
      _shuttingDown = true
      queue.offerFirst(WsMessage.Shutdown)

  /** Called once the handler has returned: close with `code` if not closed
    * already, wait for the closing handshake, and stop.
    */
  def finish(code: Int): Unit =
    try sendClose(code, Array.emptyByteArray)
    catch case _: IOException => ()
    // don't block the reader anymore: discard what the handler didn't consume
    finished = true
    permits.release(Int.MaxValue / 2)
    val r = reader.nn
    r.join(java.time.Duration.ofNanos(options.closeTimeout.toNanos))
    if r.isAlive then abort("close timeout")
    keeper.nn.interrupt()

  // --- writing -----------------------------------------------------------------

  private inline def locked[A](inline op: A): A =
    writeLock.lock()
    try op
    finally writeLock.unlock()

  /** Send a close frame, unless one has been sent. */
  private def sendClose(code: Int, reason: Array[Byte]): Unit =
    locked:
      if !closeSent then
        closeSent = true
        closeSentAt = System.nanoTime()
        val payload = new Array[Byte](2 + reason.length)
        payload(0) = (code >> 8).toByte
        payload(1) = code.toByte
        System.arraycopy(reason, 0, payload, 2, reason.length)
        writeFrame(OpClose, payload)

  /** Write one unmasked, final frame (server to client), and flush. */
  private def writeFrame(opcode: Int, payload: Array[Byte]): Unit =
    val out = tunnel.out
    val n = payload.length
    val head =
      if n < 126 then Array((0x80 | opcode).toByte, n.toByte)
      else if n < 65536 then Array((0x80 | opcode).toByte, 126.toByte, (n >> 8).toByte, n.toByte)
      else
        val h = ByteBuffer.allocate(10)
        h.put((0x80 | opcode).toByte).put(127.toByte).putLong(n.toLong)
        h.array()
    out.write(head)
    out.write(payload)
    out.flush()

  // --- reading -----------------------------------------------------------------

  private def readLoop(): Unit =
    val in = tunnel.in
    val result: (Int, String) =
      try readFrames(in)
      catch
        case e: ProtocolException =>
          // fail the connection (RFC 6455 §7.1.7)
          try sendClose(e.code, Array.emptyByteArray)
          catch case _: IOException => ()
          tunnel.abort()
          (e.code, e.getMessage)
        case _: IOException => (1006, abortReason match { case null => ""; case r: String => r })
    deliverClosed(result._1, result._2)

  /** Read frames until a close frame from the client.
    *
    * @return the client's close code and reason
    */
  private def readFrames(in: InputStream): (Int, String) =
    val header = new Array[Byte](14)
    val message = new ByteArrayOutputStream()
    var messageOpcode = -1 // of the fragmented message in progress, if any
    while true do
      readFully(in, header, 0, 2)
      lastReceived = System.nanoTime()
      val b0 = header(0) & 0xff
      val b1 = header(1) & 0xff
      val fin = (b0 & 0x80) != 0
      if (b0 & 0x70) != 0 then throw ProtocolException(1002, "reserved bits set")
      val opcode = b0 & 0x0f
      if (b1 & 0x80) == 0 then throw ProtocolException(1002, "unmasked frame")
      var length: Long = b1 & 0x7f
      if length == 126 then
        readFully(in, header, 2, 2)
        length = ((header(2) & 0xff) << 8) | (header(3) & 0xff)
      else if length == 127 then
        readFully(in, header, 2, 8)
        length = ByteBuffer.wrap(header, 2, 8).getLong
        if length < 0 then throw ProtocolException(1002, "invalid frame length")
      readFully(in, header, 10, 4) // masking key

      if opcode >= 8 then
        // control frame
        if !fin || length > 125 then throw ProtocolException(1002, "invalid control frame")
        val payload = readPayload(in, length.toInt, header)
        opcode match
          case OpClose =>
            val (code, reason) = parseClose(payload)
            // answer with the same code (RFC 6455 §5.5.1)
            try sendClose(if code == 1005 then 1000 else code, Array.emptyByteArray)
            catch case _: IOException => ()
            return (code, reason)
          case OpPing =>
            try locked(if !closeSent then writeFrame(OpPong, payload))
            catch case _: IOException => ()
          case OpPong => ()
          case _ => throw ProtocolException(1002, s"unknown opcode $opcode")
      else
        opcode match
          case OpContinuation =>
            if messageOpcode < 0 then throw ProtocolException(1002, "unexpected continuation")
          case OpText | OpBinary =>
            if messageOpcode >= 0 then throw ProtocolException(1002, "expected a continuation")
            messageOpcode = opcode
          case _ => throw ProtocolException(1002, s"unknown opcode $opcode")
        if message.size + length > options.maxMessageSize then
          throw ProtocolException(1009, "message too large")
        message.write(readPayload(in, length.toInt, header))
        if fin then
          val bytes = message.toByteArray
          message.reset()
          val m =
            if messageOpcode == OpText then WsMessage.Text(decodeUtf8(bytes))
            else WsMessage.Binary(bytes)
          messageOpcode = -1
          deliver(m)
    throw new IllegalStateException("unreachable")

  private def deliver(m: WsMessage): Unit =
    if !permits.tryAcquire() then
      waitingForApp = true
      try permits.acquire()
      finally
        lastReceived = System.nanoTime()
        waitingForApp = false
    if !finished then queue.put(m)

  private def deliverClosed(code: Int, reason: String): Unit =
    if closedOnce.compareAndSet(false, true) then
      val c = new WsMessage.Closed(code, reason)
      queue.put(c)
      ended.complete(c)

  private def readPayload(in: InputStream, length: Int, header: Array[Byte]): Array[Byte] =
    val payload = new Array[Byte](length)
    readFully(in, payload, 0, length)
    var i = 0
    while i < length do
      payload(i) = (payload(i) ^ header(10 + (i & 3))).toByte
      i += 1
    payload

  private def parseClose(payload: Array[Byte]): (Int, String) =
    if payload.isEmpty then (1005, "")
    else if payload.length == 1 then throw ProtocolException(1002, "invalid close frame")
    else
      val code = ((payload(0) & 0xff) << 8) | (payload(1) & 0xff)
      if !validCode(code) then throw ProtocolException(1002, s"invalid close code $code")
      (code, decodeUtf8(java.util.Arrays.copyOfRange(payload, 2, payload.length)))

  // --- liveness ----------------------------------------------------------------

  private def keepLoop(): Unit =
    val tick = math.max(10L, math.min(1000L, Seq(options.pingInterval, options.pingTimeout, options.closeTimeout).min.toMillis / 4))
    try
      while !closedOnce.get do
        Thread.sleep(tick)
        val now = System.nanoTime()
        if closeSent && now - closeSentAt > options.closeTimeout.toNanos then
          abort("close timeout")
        else if waitingForApp then ()
        else if now - lastReceived > options.pingTimeout.toNanos then
          abort("ping timeout")
        else if now - lastReceived > options.pingInterval.toNanos &&
          now - lastPing > options.pingInterval.toNanos
        then
          lastPing = now
          try locked(if !closeSent then writeFrame(OpPing, Array.emptyByteArray))
          catch case _: IOException => ()
    catch case _: InterruptedException => ()

  private def abort(reason: String): Unit =
    if abortReason == null then abortReason = reason
    tunnel.abort()

private[websocket] object Session:
  final val OpContinuation = 0
  final val OpText = 1
  final val OpBinary = 2
  final val OpClose = 8
  final val OpPing = 9
  final val OpPong = 10

  final class ProtocolException(val code: Int, message: String) extends Exception(message)

  /** Close codes that may appear in a close frame (RFC 6455 §7.4). */
  def validCode(code: Int): Boolean =
    (code >= 1000 && code <= 1003) || (code >= 1007 && code <= 1014) ||
      (code >= 3000 && code <= 4999)

  def readFully(in: InputStream, b: Array[Byte], off: Int, len: Int): Unit =
    var n = 0
    while n < len do
      val r = in.read(b, off + n, len - n)
      if r < 0 then throw new EOFException("connection closed")
      n += r

  def decodeUtf8(bytes: Array[Byte]): String =
    try
      UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString
    catch case _: CharacterCodingException => throw ProtocolException(1007, "invalid UTF-8")
