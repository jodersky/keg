package keg.httpd
package http2

import keg.httpd.exchange.{BodyInputStream, BodySink, Exchange, ResponseHead, ServerRequest, ServerResponse}
import keg.httpd.io.{BufferedInput, ConnectionOutput, IoGuard, Platform, Watchdog}
import java.io.{EOFException, IOException, InputStream, OutputStream}
import java.lang.System.Logger.Level
import java.net.{SocketAddress, SocketTimeoutException}
import java.nio.channels.FileChannel
import java.util.concurrent.locks.{Condition, ReentrantLock}
import javax.net.ssl.SSLSession
import scala.concurrent.duration.*
import scala.util.control.NonFatal
import Frame.*
import ErrorCode.*

/** An HTTP/2 connection (RFC 9113), from the client's preface on.
  *
  * The connection's thread reads frames and dispatches them to streams. Each
  * request runs its handler on a thread of its own, which reads the request
  * body from the stream's buffer and writes the response as frames. Frames
  * are written under a lock, one frame (or a header block) at a time.
  *
  * Flow control is blocking: reading a request body waits for data, and
  * credit is returned to the client as the application consumes it; writing
  * a response waits for the stream's and the connection's windows. A stream's
  * buffer is bounded by the window we give it: a client that sends more is in
  * error, so the reader never waits for a handler.
  *
  * Timeouts and rates apply per stream, as they do per request in HTTP/1.1,
  * and reset the stream when exceeded. The connection's own write guard
  * bounds socket writes, as in HTTP/1.1.
  *
  * Locking: `lock` guards the state shared between the reader and the
  * streams; `writeLock` serializes frame writes. Nothing is written while
  * holding `lock`.
  *
  * @param in the connection's input, past the preface
  * @param readGuard the connection's read guard: its deadline is the idle
  *   timeout, while no stream is open
  * @param endInput shuts the connection's input down, ending the reader
  */
private[httpd] final class Http2Connection(
  in: BufferedInput,
  out: ConnectionOutput,
  readGuard: IoGuard,
  writeGuard: IoGuard,
  handler: (Request, Response) => Unit,
  config: ServerConfig,
  watchdog: Watchdog,
  remote: SocketAddress,
  session: Option[SSLSession],
  endInput: () => Unit
):
  import Http2Connection.*

  private val settings = config.http2

  private val lock = ReentrantLock()
  private val allDone = lock.newCondition() // signalled when no handler runs
  private val writeLock = ReentrantLock()

  // --- shared state, under `lock` ------------------------------------------

  private val streams = new java.util.HashMap[Integer, Stream]()
  private var running = 0 // handlers running
  private var lastStreamId = 0 // the highest stream the client opened
  private var goAwaySent = false
  private var stopping = false // the server is stopping, see shutdown()
  private var ended = false // the reader is done: streams can't progress

  private var connSendWindow = DefaultWindow.toLong
  private var peerInitialWindow = DefaultWindow
  @volatile private var peerMaxFrame = DefaultMaxSize
  private var connRecvWindow = settings.connectionWindowSize.toLong
  private var connUnacked = 0 // consumed, not yet returned to the client

  // stream ids we reset recently: frames on them are ignored (§5.4.2)
  private val recentlyReset = new java.util.LinkedHashSet[Integer]()

  // --- writing, under `writeLock` ------------------------------------------

  private val encoder = HpackEncoder()
  private val headerBlock = ByteBuilder()
  private val frameHead = new Array[Byte](HeaderSize)

  // --- reading, on the connection's thread ---------------------------------

  private val decoder = HpackDecoder()
  private val header = new Array[Byte](HeaderSize)
  private val scratch = new Array[Byte](DefaultMaxSize)
  private val block = ByteBuilder() // a header block being received
  private var blockStream = 0 // its stream, while waiting for CONTINUATION
  private var blockEndStream = false
  private var blockError = 0 // stream error found before the block is decoded
  private var budget = 0 // see spend()
  private var budgetStart = System.nanoTime()

  /** Called when the server stops: no new streams; the connection ends once
    * its streams are done.
    */
  def shutdown(): Unit =
    goAway(NoError, "server stopping")
    val hooks = withLock:
      stopping = true
      val hs = List.newBuilder[() => Unit]
      streams.values.forEach: s =>
        hs ++= s.hooks.reverse
        s.hooks = Nil
      hs.result()
    hooks.foreach(runHook)
    if withLock(running == 0) then endInput() // otherwise, the last stream does

  private def runHook(f: () => Unit): Unit =
    try f()
    catch case NonFatal(e) => log.log(Level.ERROR, "error in a tunnel's shutdown hook", e)

  /** Interrupt the handlers, for [[HttpServer.kill]]. */
  def kill(): Unit = withLock(streams.values.forEach(s => interrupt(s.thread)))

  private def interrupt(t: Thread | Null): Unit = if t != null then t.interrupt()

  def run(): Unit =
    try
      readGuard.setMinRate(DataRate.Off)
      in.setIdleTimeout(0) // the deadline is managed here, see idle()
      readGuard.setDeadline(System.nanoTime() + config.idleTimeout.toNanos)
      sendPreface()
      read()
    catch
      case e: Http2Exception =>
        log.log(Level.DEBUG, s"HTTP/2 connection error with $remote: ${e.getMessage}")
        goAway(e.code, e.getMessage)
        linger()
      case e: HpackException =>
        log.log(Level.DEBUG, s"HTTP/2 compression error with $remote: ${e.getMessage}")
        goAway(CompressionError, e.getMessage)
        linger()
      case _: SocketTimeoutException => goAway(NoError, "idle")
      case _: EOFException => ()
    finally
      // fail what the handlers wait for, then wait for them to finish
      withLock:
        ended = true
        streams.values.forEach(_.cond.signalAll())
        while running > 0 do allDone.awaitUninterruptibly()

  /** After GOAWAY for an error, read and drop what the client still sends,
    * for a while: closing with unread data makes TCP reset the connection,
    * and the client may lose the GOAWAY (RFC 9113 §5.4.1).
    */
  private def linger(): Unit =
    readGuard.setDeadline(System.nanoTime() + LingerTime.toNanos)
    var left = LingerBytes
    try
      while left > 0 do
        val n = in.read(scratch, 0, scratch.length)
        if n < 0 then return
        left -= n
    catch case _: IOException => ()

  // --- reading -------------------------------------------------------------

  private def read(): Unit =
    readFully(header, HeaderSize)
    if (header(3) & 0xff) != Settings || (header(4) & Ack) != 0 then
      throw Http2Exception(ProtocolError, "the preface must be followed by SETTINGS")
    while true do
      val length = ((header(0) & 0xff) << 16) | ((header(1) & 0xff) << 8) | (header(2) & 0xff)
      val tpe = header(3) & 0xff
      val flags = header(4) & 0xff
      val id = readInt(header, 5) & 0x7fffffff
      if length > DefaultMaxSize then throw Http2Exception(FrameSizeError, s"frame of $length bytes")
      if blockStream != 0 && (tpe != Continuation || id != blockStream) then
        throw Http2Exception(ProtocolError, "header block interrupted")
      tpe match
        case Data => onData(flags, id, length)
        case HeadersType => onHeaders(flags, id, length)
        case Priority => onPriority(id, length)
        case RstStream => onRstStream(id, length)
        case Settings => onSettings(flags, id, length)
        case PushPromise => throw Http2Exception(ProtocolError, "PUSH_PROMISE from a client")
        case Ping => onPing(flags, id, length)
        case GoAway => onGoAway(id, length)
        case WindowUpdate => onWindowUpdate(id, length)
        case Continuation => onContinuation(flags, id, length)
        case _ => readFully(scratch, length) // unknown types are ignored (§4.1)
      if withLock(goAwaySent && running == 0 && streams.isEmpty) then return
      readFully(header, HeaderSize)

  private def readFully(b: Array[Byte], len: Int): Unit =
    var n = 0
    while n < len do
      val r = in.read(b, n, len - n)
      if r < 0 then throw new EOFException()
      n += r

  /** Count frames that cost us work but carry no request: too many, and the
    * client is flooding us (PING, SETTINGS, RST_STREAM, PRIORITY, empty
    * frames, refused streams).
    */
  private def spend(): Unit =
    val now = System.nanoTime()
    if now - budgetStart > BudgetPeriod.toNanos then
      budgetStart = now
      budget = 0
    budget += 1
    if budget > BudgetFrames then throw Http2Exception(EnhanceYourCalm, "too many control frames")

  private def onData(flags: Int, id: Int, length: Int): Unit =
    if id == 0 then throw Http2Exception(ProtocolError, "DATA on stream 0")
    val data = new Array[Byte](length)
    readFully(data, length)
    var start = 0
    var end = length
    if (flags & Padded) != 0 then
      if length == 0 || (data(0) & 0xff) >= length then
        throw Http2Exception(ProtocolError, "invalid padding")
      start = 1
      end = length - (data(0) & 0xff)
    val endStream = (flags & EndStream) != 0
    if end == start && !endStream then spend()

    var reset = 0 // stream error to send
    var credit = 0 // returned to the connection right away
    withLock:
      if id > lastStreamId then throw Http2Exception(ProtocolError, "DATA on an idle stream")
      if length > connRecvWindow then throw Http2Exception(FlowControlError, "connection window exceeded")
      connRecvWindow -= length
      credit = length - (end - start) // padding
      streams.get(id) match
        case null =>
          credit = length
          if !recentlyReset.contains(id) then reset = StreamClosed
        case s if s.reset =>
          credit = length
          // after the client's RST_STREAM, an error; after ours, ignored (§5.1)
          if s.peerReset then reset = StreamClosed
        case s if s.remoteClosed =>
          credit = length
          reset = StreamClosed
        case s =>
          if length > s.recvWindow then
            credit = length
            reset = FlowControlError
          else
            s.recvWindow -= length
            if end > start then s.receive(data, start, end)
            if endStream then reset = s.endOfRequest(null)
            else if s.declaredLength >= 0 && s.received > s.declaredLength then
              reset = ProtocolError // more than the content length
            s.cond.signalAll()
      if reset != 0 then credit += resetLocked(id)
    if reset != 0 then sendReset(id, reset)
    returnCredit(null, 0, credit)

  private def onHeaders(flags: Int, id: Int, length: Int): Unit =
    if id == 0 then throw Http2Exception(ProtocolError, "HEADERS on stream 0")
    readFully(scratch, length)
    var start = 0
    var end = length
    if (flags & Padded) != 0 then
      if length == 0 || (scratch(0) & 0xff) >= length then
        throw Http2Exception(ProtocolError, "invalid padding")
      start = 1
      end = length - (scratch(0) & 0xff)
    blockError = 0
    if (flags & PriorityFlag) != 0 then
      if end - start < 5 then throw Http2Exception(FrameSizeError, "HEADERS too short for priority")
      if (readInt(scratch, start) & 0x7fffffff) == id then blockError = ProtocolError // §5.3.1
      start += 5
    if end < start then throw Http2Exception(ProtocolError, "invalid padding")
    block.clear()
    blockEndStream = (flags & EndStream) != 0
    appendBlock(start, end)
    if (flags & EndHeaders) != 0 then endBlock(id) else blockStream = id

  private def onContinuation(flags: Int, id: Int, length: Int): Unit =
    if blockStream == 0 then throw Http2Exception(ProtocolError, "CONTINUATION without HEADERS")
    readFully(scratch, length)
    appendBlock(0, length)
    if (flags & EndHeaders) != 0 then
      blockStream = 0
      endBlock(id)
    else if length == 0 then spend()

  private def appendBlock(start: Int, end: Int): Unit =
    // compressed fields are rarely larger than decoded ones: this bounds
    // CONTINUATION floods
    if block.length + (end - start) > 2 * config.maxHeaderSize + DefaultMaxSize then
      throw Http2Exception(EnhanceYourCalm, "header block too large")
    block.append(scratch, start, end - start)

  /** A complete header block: a new request, or trailers. */
  private def endBlock(id: Int): Unit =
    val fields = Fields(config.maxHeaderSize, config.maxHeaderCount)
    // always decoded, to keep the decoder in step with the client's encoder
    decoder.decode(block.array, 0, block.length)(fields.add)
    if id % 2 == 0 then throw Http2Exception(ProtocolError, "client streams have odd ids")

    val existing = withLock(streams.get(id))
    if existing != null then return onTrailers(existing, fields)
    if id <= lastStreamId then
      if !withLock(recentlyReset.contains(id)) then
        throw Http2Exception(StreamClosed, "HEADERS on a closed stream")
      return
    withLock { lastStreamId = id }
    if withLock(goAwaySent) then return // not processed, see GOAWAY's last stream id

    if blockError != 0 then return reject(id, blockError)
    if fields.tooLarge then return respond(id, 431, blockEndStream)
    val req = fields.request()
    if req == null then return reject(id, ProtocolError)
    val declared = req.contentLength
    if blockEndStream && declared > 0 then return reject(id, ProtocolError)

    val s = new Stream(id, req, if blockEndStream then 0 else declared)
    // The client may have maxConcurrentStreams streams open (§5.1.2: open or
    // half-closed). Handlers are bounded too: one may still be returning once
    // its stream is closed, and it keeps running after a reset (Rapid Reset,
    // CVE-2023-44487). They get as much room again for that.
    val refused = withLock:
      val limit = settings.maxConcurrentStreams
      // below the limit, so are the open streams: count them only above
      if running >= limit && (running >= 2 * limit || openStreams() >= limit) then true
      else
        running += 1
        streams.put(id, s)
        s.sendWindow = peerInitialWindow
        if blockEndStream then s.remoteClosed = true
        readGuard.clearDeadline() // not idle
        false
    if refused then
      spend()
      return reject(id, RefusedStream)
    s.thread = Platform.startThread("httpd-h2-stream")(serve(s))

  /** Streams open or half-closed, of those with a handler. Under `lock`. */
  private def openStreams(): Int =
    var n = 0
    val it = streams.values().iterator()
    while it.hasNext do
      val s = it.next()
      if !s.reset && !(s.localClosed && s.remoteClosed) then n += 1
    n

  private def onTrailers(s: Stream, fields: Fields): Unit =
    var error = 0
    withLock:
      if s.reset then
        if s.peerReset then error = StreamClosed // see onData
      else if s.remoteClosed then error = StreamClosed
      else if !blockEndStream || blockError != 0 then error = ProtocolError
      else
        val t = fields.trailers()
        if t == null then error = ProtocolError
        else error = s.endOfRequest(t)
        s.cond.signalAll()
      if error != 0 then
        val credit = resetLocked(s.id)
        connUnacked += credit
    if error != 0 then sendReset(s.id, error)

  private def onPriority(id: Int, length: Int): Unit =
    if id == 0 then throw Http2Exception(ProtocolError, "PRIORITY on stream 0")
    readFully(scratch, length)
    spend()
    if length != 5 then reject(id, FrameSizeError)
    else if (readInt(scratch, 0) & 0x7fffffff) == id then reject(id, ProtocolError)

  private def onRstStream(id: Int, length: Int): Unit =
    if length != 4 then throw Http2Exception(FrameSizeError, "RST_STREAM length")
    readFully(scratch, 4)
    if id == 0 then throw Http2Exception(ProtocolError, "RST_STREAM on stream 0")
    spend()
    val credit = withLock:
      if id > lastStreamId then throw Http2Exception(ProtocolError, "RST_STREAM on an idle stream")
      streams.get(id) match
        case null => 0
        case s =>
          val c = s.discard()
          s.reset = true
          s.peerReset = true
          s.remoteClosed = true
          s.localClosed = true
          s.cond.signalAll()
          c
    returnCredit(null, 0, credit)

  private def onSettings(flags: Int, id: Int, length: Int): Unit =
    if id != 0 then throw Http2Exception(ProtocolError, "SETTINGS on a stream")
    if (flags & Ack) != 0 then
      if length != 0 then throw Http2Exception(FrameSizeError, "SETTINGS ACK with a payload")
      return
    if length % 6 != 0 then throw Http2Exception(FrameSizeError, "SETTINGS length")
    readFully(scratch, length)
    spend()
    var i = 0
    while i < length do
      val key = ((scratch(i) & 0xff) << 8) | (scratch(i + 1) & 0xff)
      val value = readInt(scratch, i + 2)
      key match
        case Setting.EnablePush =>
          if value != 0 && value != 1 then throw Http2Exception(ProtocolError, "ENABLE_PUSH")
        case Setting.InitialWindowSize =>
          if value < 0 then throw Http2Exception(FlowControlError, "INITIAL_WINDOW_SIZE")
          withLock:
            val delta = value - peerInitialWindow
            peerInitialWindow = value
            streams.values.forEach: s =>
              s.sendWindow += delta
              if s.sendWindow > MaxWindow then
                throw Http2Exception(FlowControlError, "window too large")
              s.cond.signalAll()
        case Setting.MaxFrameSize =>
          if value < DefaultMaxSize || value > 0xffffff then
            throw Http2Exception(ProtocolError, "MAX_FRAME_SIZE")
          peerMaxFrame = value
        case _ => // HEADER_TABLE_SIZE: our encoder doesn't index; others: advisory
      i += 6
    writing(writeFrame(Settings, Ack, 0, null, 0, 0))

  private def onPing(flags: Int, id: Int, length: Int): Unit =
    if id != 0 then throw Http2Exception(ProtocolError, "PING on a stream")
    if length != 8 then throw Http2Exception(FrameSizeError, "PING length")
    readFully(scratch, 8)
    spend()
    if (flags & Ack) == 0 then writing(writeFrame(Ping, Ack, 0, scratch, 0, 8))

  private def onGoAway(id: Int, length: Int): Unit =
    if id != 0 then throw Http2Exception(ProtocolError, "GOAWAY on a stream")
    if length < 8 then throw Http2Exception(FrameSizeError, "GOAWAY length")
    readFully(scratch, length)
    spend()
    // The client opens no more streams. Those in progress finish, and the
    // connection goes on until the client closes it (or it is idle).

  private def onWindowUpdate(id: Int, length: Int): Unit =
    if length != 4 then throw Http2Exception(FrameSizeError, "WINDOW_UPDATE length")
    readFully(scratch, 4)
    val increment = readInt(scratch, 0) & 0x7fffffff
    var error = 0
    withLock:
      if id == 0 then
        if increment == 0 then throw Http2Exception(ProtocolError, "WINDOW_UPDATE of 0")
        connSendWindow += increment
        if connSendWindow > MaxWindow then throw Http2Exception(FlowControlError, "window too large")
        streams.values.forEach(_.cond.signalAll())
      else
        if id > lastStreamId then throw Http2Exception(ProtocolError, "WINDOW_UPDATE on an idle stream")
        streams.get(id) match
          case null => ()
          case s if s.reset => ()
          case s =>
            if increment == 0 then error = ProtocolError
            else
              s.sendWindow += increment
              if s.sendWindow > MaxWindow then error = FlowControlError
              s.cond.signalAll()
        if error != 0 then connUnacked += resetLocked(id)
    if error != 0 then sendReset(id, error)

  // --- streams -------------------------------------------------------------

  /** Reset a stream (sending RST_STREAM is up to the caller). Under `lock`.
    *
    * @return the credit of its unread data, to return to the connection
    */
  private def resetLocked(id: Int): Int =
    recentlyReset.add(id)
    if recentlyReset.size > MaxRecentlyReset then
      recentlyReset.remove(recentlyReset.iterator().next())
    streams.get(id) match
      case null => 0
      case s =>
        s.reset = true
        s.remoteClosed = true
        s.localClosed = true
        s.cond.signalAll()
        s.discard()

  /** Reset a stream that has no handler. */
  private def reject(id: Int, code: Int): Unit =
    val credit = withLock(resetLocked(id))
    sendReset(id, code)
    returnCredit(null, 0, credit)

  /** Answer a request that has no handler with an empty response. */
  private def respond(id: Int, status: Int, endStream: Boolean): Unit =
    writing:
      headerBlock.clear()
      encoder.begin(headerBlock)
      encoder.field(headerBlock, ":status", status.toString)
      writeHeaderBlock(id, EndStream)
    if !endStream then reject(id, NoError)

  /** Run a request's handler, then end the stream. */
  private def serve(s: Stream): Unit =
    watchdog.register(s.readGuard)
    watchdog.register(s.writeGuard)
    try
      val req = s.request
      val sink = ResponseSink(s)
      // CONNECT, with :protocol (RFC 8441) or without (§8.5): DATA frames
      // carry the tunnel
      val tunnels =
        if req.method != "CONNECT" then null
        else
          new ServerResponse.TunnelSupport:
            def isConnect = true
            def upgrade = req.protocol
            def requestConsumed = true // there is no body
            def open() = Tunnel(s, sink)
      val res = new ServerResponse(
        sink, s.writeGuard, req.method == "HEAD", config.writeTimeout, config.minWriteRate, tunnels
      )
      val request = new ServerRequest(
        req.method, req.path, "HTTP/2", req.headers, req.protocol, RequestSource(s),
        config.maxBodySize, config.bodyTimeout, config.minBodyRate, remote, session,
        () => res.sendContinue()
      )
      if Exchange.run(handler, request, res, req.method, req.path) then res.finish()
    catch
      case e: IOException => log.log(Level.DEBUG, s"HTTP/2 stream ${s.id} failed", e)
      case _: InterruptedException => () // killed
    finally
      watchdog.unregister(s.readGuard)
      watchdog.unregister(s.writeGuard)
      streamDone(s)

  /** The handler has returned: reset the stream if the request or the
    * response is incomplete, and forget it.
    */
  private def streamDone(s: Stream): Unit =
    var code = -1
    var credit = 0
    var last = false
    withLock:
      if !s.reset then
        // the response is incomplete: the client must not take it as complete
        if !s.localClosed then code = InternalError
        // the request isn't: the client can stop sending (§8.1)
        else if !s.remoteClosed then code = NoError
        if code >= 0 then credit = resetLocked(s.id)
      credit += s.discard()
      streams.remove(s.id)
      running -= 1
      if running == 0 then
        allDone.signalAll()
        readGuard.setDeadline(System.nanoTime() + config.idleTimeout.toNanos)
        last = goAwaySent
    if code >= 0 then
      try sendReset(s.id, code)
      catch case _: IOException => ()
    try returnCredit(null, 0, credit)
    catch case _: IOException => ()
    if last then endInput() // the reader is done too

  /** Send GOAWAY, once. */
  private def goAway(code: Int, message: String): Unit =
    val (send, last) = withLock:
      val first = !goAwaySent
      goAwaySent = true
      (first, lastStreamId)
    if send then
      val payload = new Array[Byte](8)
      writeInt(payload, 0, last)
      writeInt(payload, 4, code)
      try writing(writeFrame(GoAway, 0, 0, payload, 0, 8))
      catch case _: IOException => ()

  // --- writing -------------------------------------------------------------

  private inline def withLock[A](inline f: A): A =
    lock.lock()
    try f
    finally lock.unlock()

  /** Write frames and flush them, excluding other writers. */
  private inline def writing(inline f: Unit): Unit =
    writeLock.lock()
    var ok = false
    try
      f
      ok = true
    finally
      // Flush combining: when other writers wait for the lock, the frames
      // stay buffered, and the last writer sends them all in one write. Every
      // writer goes through here, and waits uninterruptibly: nothing is left
      // behind, even if `f` failed.
      try
        if !writeLock.hasQueuedThreads then
          writeGuard.setTimeout(config.writeTimeout)
          writeGuard.setMinRate(DataRate.Off)
          out.flush()
      catch case _: IOException if !ok => () // f's failure is the one to report
      finally writeLock.unlock()

  /** Put a frame in the output buffer. Under `writeLock`. */
  private def writeFrame(tpe: Int, flags: Int, id: Int, b: Array[Byte] | Null, off: Int, len: Int): Unit =
    frameHead(0) = (len >>> 16).toByte
    frameHead(1) = (len >>> 8).toByte
    frameHead(2) = len.toByte
    frameHead(3) = tpe.toByte
    frameHead(4) = flags.toByte
    writeInt(frameHead, 5, id)
    out.write(frameHead, 0, HeaderSize)
    if len > 0 then out.write(b.nn, off, len)

  /** Write `headerBlock` as HEADERS and CONTINUATION frames. Under
    * `writeLock`.
    */
  private def writeHeaderBlock(id: Int, flags: Int): Unit =
    val max = peerMaxFrame
    val total = headerBlock.length
    var pos = math.min(total, max)
    writeFrame(HeadersType, flags | (if pos == total then EndHeaders else 0), id, headerBlock.array, 0, pos)
    while pos < total do
      val n = math.min(total - pos, max)
      writeFrame(Continuation, if pos + n == total then EndHeaders else 0, id, headerBlock.array, pos, n)
      pos += n

  private def sendReset(id: Int, code: Int): Unit =
    val payload = new Array[Byte](4)
    writeInt(payload, 0, code)
    writing(writeFrame(RstStream, 0, id, payload, 0, 4))

  /** Return credit for consumed data to the client: to the stream (if not
    * null) and to the connection, once enough has accumulated.
    */
  private def returnCredit(s: Stream | Null, streamCredit: Int, connCredit: Int): Unit =
    var streamUpdate = 0
    var connUpdate = 0
    withLock:
      if s != null && !s.remoteClosed && !s.reset then
        s.unacked += streamCredit
        if s.unacked >= settings.streamWindowSize / 2 then
          streamUpdate = s.unacked
          s.recvWindow += streamUpdate
          s.unacked = 0
      connUnacked += connCredit
      if connUnacked >= settings.connectionWindowSize / 2 && !ended then
        connUpdate = connUnacked
        connRecvWindow += connUpdate
        connUnacked = 0
    if streamUpdate > 0 || connUpdate > 0 then
      val payload = new Array[Byte](4)
      writing:
        if connUpdate > 0 then
          writeInt(payload, 0, connUpdate)
          writeFrame(WindowUpdate, 0, 0, payload, 0, 4)
        if streamUpdate > 0 then
          writeInt(payload, 0, streamUpdate)
          writeFrame(WindowUpdate, 0, s.nn.id, payload, 0, 4)

  private def sendPreface(): Unit =
    val b = ByteBuilder(32)
    def setting(key: Int, value: Int): Unit =
      b += key >>> 8
      b += key
      val v = new Array[Byte](4)
      writeInt(v, 0, value)
      b.append(v, 0, 4)
    setting(Setting.EnablePush, 0)
    setting(Setting.MaxConcurrentStreams, settings.maxConcurrentStreams)
    setting(Setting.InitialWindowSize, settings.streamWindowSize)
    setting(Setting.MaxHeaderListSize, config.maxHeaderSize)
    setting(Setting.EnableConnectProtocol, 1)
    writing:
      writeFrame(Settings, 0, 0, b.array, 0, b.length)
      val extra = settings.connectionWindowSize - DefaultWindow
      if extra > 0 then
        val p = new Array[Byte](4)
        writeInt(p, 0, extra)
        writeFrame(WindowUpdate, 0, 0, p, 0, 4)

  // --- a stream ------------------------------------------------------------

  /** A request in progress. Fields are guarded by `lock`. */
  private final class Stream(val id: Int, val request: RequestFields, val declaredLength: Long):
    val cond: Condition = lock.newCondition()
    val readGuard = IoGuard("read", () => wake())
    val writeGuard = IoGuard("write", () => wake())
    @volatile var thread: Thread | Null = null
    var hooks = List.empty[() => Unit] // of a tunnel, see Tunnel.onShutdown

    // the request body
    private val chunks = new java.util.ArrayDeque[Array[Byte]]()
    private var chunkPos = 0
    private val starts = new java.util.ArrayDeque[Integer]() // (data, start, end) of each chunk
    private val ends = new java.util.ArrayDeque[Integer]()
    var buffered = 0
    var received = 0L
    var recvWindow = settings.streamWindowSize
    var unacked = 0
    var trailers = Headers.empty
    var remoteClosed = false

    // the response
    var sendWindow = 0L
    @volatile var localClosed = false
    @volatile var reset = false
    var peerReset = false // by the client

    private def wake(): Unit = withLock(cond.signalAll())

    def receive(data: Array[Byte], start: Int, end: Int): Unit =
      if chunks.isEmpty then chunkPos = start
      chunks.add(data)
      starts.add(start)
      ends.add(end)
      buffered += end - start
      received += end - start

    /** END_STREAM: check the length. @return a stream error, or 0 */
    def endOfRequest(t: Headers | Null): Int =
      remoteClosed = true
      if t != null then trailers = t
      if declaredLength >= 0 && received != declaredLength then ProtocolError else 0

    /** Take up to `len` bytes. */
    def take(b: Array[Byte], off: Int, len: Int): Int =
      var n = 0
      while n < len && !chunks.isEmpty do
        val c = chunks.peek()
        val end: Int = ends.peek()
        val k = math.min(len - n, end - chunkPos)
        System.arraycopy(c, chunkPos, b, off + n, k)
        n += k
        chunkPos += k
        if chunkPos == end then
          chunks.poll()
          starts.poll()
          ends.poll()
          if !starts.isEmpty then chunkPos = starts.peek()
      buffered -= n
      n

    /** Drop unread data. @return its size */
    def discard(): Int =
      val n = buffered
      chunks.clear()
      starts.clear()
      ends.clear()
      buffered = 0
      n

  /** The request body of a stream. */
  private final class RequestSource(s: Stream) extends keg.httpd.exchange.RequestSource:
    // CONNECT has no body: its DATA frames are the tunnel's
    def length: Long = if s.request.method == "CONNECT" then 0 else s.declaredLength
    def expectContinue: Boolean =
      s.request.headers.get("expect").exists(_.equalsIgnoreCase("100-continue"))
    def limits(timeout: Duration, minRate: DataRate): Unit =
      s.readGuard.setTimeout(timeout)
      s.readGuard.setMinRate(minRate)
    def open(maxSize: Long): BodyInputStream =
      if s.request.method == "CONNECT" then
        new BodyInputStream:
          def complete = true
          protected def readBody(buf: Array[Byte], off: Int, len: Int) = -1
      else BodyStream(s, maxSize)
    def finish(stream: BodyInputStream | Null, maxDrain: Long, deadline: Long): Boolean = true

  private final class BodyStream(s: Stream, maxSize: Long) extends BodyInputStream:
    private var consumed = 0L

    def complete: Boolean = withLock(s.remoteClosed && s.buffered == 0 && !s.reset)

    override def trailers: Headers = withLock(s.trailers)

    override protected def remainingKnown: Long =
      if s.declaredLength >= 0 then s.declaredLength - consumed else -1

    override def available(): Int = withLock(s.buffered)

    protected def readBody(buf: Array[Byte], off: Int, len: Int): Int =
      val n = readData(s, buf, off, len)
      if n > 0 then
        consumed += n
        if consumed > maxSize then throw new PayloadTooLargeException(maxSize)
      n

  /** Read data the client sent on a stream, waiting for some (under the
    * stream's read guard), and return credit for it.
    *
    * @return the number of bytes read, or -1 at the end of the stream
    */
  private def readData(s: Stream, buf: Array[Byte], off: Int, len: Int): Int =
    lock.lock()
    val n =
      try
        s.readGuard.guard(0):
          while s.buffered == 0 && !s.remoteClosed && !ended && !s.readGuard.expired do
            s.cond.await()
        if s.reset then throw new StreamResetException("stream reset")
        if s.buffered == 0 then
          if !s.remoteClosed then throw new StreamResetException("connection closed")
          -1
        else s.take(buf, off, len)
      finally lock.unlock()
    if n > 0 then
      s.readGuard.transferred(n)
      returnCredit(s, n, n)
    n

  /** Reset a stream from its handler's side. */
  private def resetStream(s: Stream, code: Int): Unit =
    val credit = withLock:
      if s.reset then -1 else resetLocked(s.id)
    if credit >= 0 then
      try sendReset(s.id, code)
      catch case _: IOException => ()
      returnCredit(null, 0, credit)

  /** A tunnel over a stream: DATA frames both ways, see [[Response.tunnel]]. */
  private final class Tunnel(s: Stream, sink: ResponseSink) extends keg.httpd.Tunnel:
    @volatile private var readTimeoutValue: Duration = config.idleTimeout
    @volatile private var writeTimeoutValue: Duration = config.writeTimeout

    // tunnels have per-operation timeouts, no rates
    s.readGuard.setMinRate(DataRate.Off)
    s.writeGuard.setMinRate(DataRate.Off)

    def readTimeout(timeout: Duration): Unit =
      require(timeout ne Duration.Undefined, "timeout must not be Duration.Undefined")
      readTimeoutValue = timeout

    def writeTimeout(timeout: Duration): Unit =
      require(timeout ne Duration.Undefined, "timeout must not be Duration.Undefined")
      writeTimeoutValue = timeout

    def abort(): Unit = resetStream(s, Cancel)

    def onShutdown(f: () => Unit): Unit =
      val now = withLock:
        if !stopping then s.hooks ::= f
        stopping
      if now then runHook(f)

    val in: InputStream = new InputStream:
      def read(): Int =
        val b = new Array[Byte](1)
        if read(b, 0, 1) == -1 then -1 else b(0) & 0xff
      override def read(b: Array[Byte], off: Int, len: Int): Int =
        java.util.Objects.checkFromIndexSize(off, len, b.length)
        if len == 0 then return 0
        s.readGuard.setTimeout(readTimeoutValue)
        readData(s, b, off, len)
      override def available(): Int = withLock(s.buffered)

    val out: OutputStream = new OutputStream:
      private var closed = false

      private def checkOpen(): Unit =
        if closed then throw new IOException("stream closed")

      /** Each operation gets its own deadline; one that expires breaks the
        * stream.
        */
      private inline def timed(inline op: Unit): Unit =
        s.writeGuard.setTimeout(writeTimeoutValue)
        try op
        catch
          case e: java.net.SocketTimeoutException =>
            abort()
            throw e

      def write(b: Int): Unit = write(Array(b.toByte), 0, 1)

      override def write(b: Array[Byte], off: Int, len: Int): Unit =
        java.util.Objects.checkFromIndexSize(off, len, b.length)
        checkOpen()
        timed(sink.write(b, off, len))

      override def flush(): Unit =
        checkOpen()
        timed(sink.flush())

      /** Ends our side: END_STREAM. */
      override def close(): Unit =
        if !closed then
          closed = true
          timed(sink.close(null))

  /** The response of a stream. */
  private final class ResponseSink(s: Stream) extends keg.httpd.exchange.ResponseSink with BodySink:
    @volatile private var _headSent = false
    private var head: ResponseHead | Null = null // not yet sent
    private var length = -1L
    private var bodyAllowed = true
    // allocated as needed: most responses are small
    private var buf = EmptyBytes
    private var pos = 0

    /** Room for `n` bytes in `buf`, up to DefaultMaxSize. */
    private def ensure(n: Int): Unit =
      if n > buf.length then
        buf = java.util.Arrays.copyOf(buf, math.min(DefaultMaxSize, math.max(n, math.max(2 * buf.length, 512))))

    def headSent: Boolean = _headSent
    def keepAlive: Boolean = true
    def trailersAllowed: Boolean = true

    def sendContinue(): Unit =
      writing:
        if !_headSent && !s.reset then
          headerBlock.clear()
          encoder.begin(headerBlock)
          encoder.field(headerBlock, ":status", "100")
          writeHeaderBlock(s.id, 0)

    def open(h: ResponseHead, length: Long, bodyAllowed: Boolean, close: Boolean): BodySink =
      head = h
      this.length = length
      this.bodyAllowed = bodyAllowed
      pos = 0
      this

    def discard(): Unit =
      head = null
      pos = 0

    /** 200, and the stream stays open (RFC 9113 §8.5, RFC 8441 §5). */
    def tunnel(t: ServerResponse.TunnelSupport, h: ResponseHead): Unit =
      head = null
      pos = 0
      writing:
        checkOpen()
        headerBlock.clear()
        encoder.begin(headerBlock)
        encoder.field(headerBlock, ":status", "200")
        h.headers.foreach((n, v) => if !Http2.ConnectionSpecific(n) then encoder.field(headerBlock, n, v))
        writeHeaderBlock(s.id, 0)
        _headSent = true

    // --- body ---

    def write(b: Array[Byte], off: Int, len: Int): Unit =
      if len <= DefaultMaxSize - pos then
        ensure(pos + len)
        System.arraycopy(b, off, buf, pos, len)
        pos += len
      else
        send(false)
        if len <= DefaultMaxSize then
          ensure(len)
          System.arraycopy(b, off, buf, 0, len)
          pos = len
        else sendData(b, off, len, false)

    def transferFrom(in: InputStream, max: Long): Long =
      ensure(DefaultMaxSize)
      var total = 0L
      var done = false
      while !done && total < max do
        if pos == buf.length then send(false)
        val n = in.read(buf, pos, math.min(buf.length - pos, max - total).toInt)
        if n < 0 then done = true
        else
          pos += n
          total += n
      total

    def transferFile(file: FileChannel, position: Long, count: Long): Unit =
      ensure(DefaultMaxSize)
      var p = position
      val end = position + count
      while p < end do
        if pos == buf.length then send(false)
        val n = file.read(java.nio.ByteBuffer.wrap(buf, pos, math.min(buf.length - pos, end - p).toInt), p)
        if n < 0 then throw new EOFException(s"file ended after ${p - position} of $count bytes")
        pos += n
        p += n

    def flush(): Unit = send(false)

    def close(trailers: Headers | Null): Unit =
      if trailers == null || trailers.isEmpty then send(true)
      else
        send(false)
        writing:
          checkOpen()
          headerBlock.clear()
          encoder.begin(headerBlock)
          trailers.foreach((n, v) => if !Http2.ConnectionSpecific(n) then encoder.field(headerBlock, n, v))
          writeHeaderBlock(s.id, EndStream)
          s.localClosed = true

    /** Send what's buffered, and the head if not sent yet. */
    private def send(end: Boolean): Unit =
      val n = pos
      pos = 0
      if n > 0 then sendData(buf, 0, n, end)
      else if end || head != null then
        writing:
          checkOpen()
          if head != null then writeHead(end)
          else writeFrame(Data, EndStream, s.id, null, 0, 0)
          if end then s.localClosed = true

    private def checkOpen(): Unit =
      if s.reset then throw new StreamResetException("stream reset")
      if withLock(ended) then throw new StreamResetException("connection closed")

    /** Send data as DATA frames, as the windows allow. */
    private def sendData(b: Array[Byte], off: Int, len: Int, end: Boolean): Unit =
      var p = off
      var left = len
      while left > 0 do
        val n = acquire(left)
        val last = end && n == left
        writing:
          checkOpen()
          if head != null then writeHead(false)
          writeFrame(Data, if last then EndStream else 0, s.id, b, p, n)
          if last then s.localClosed = true
        s.writeGuard.transferred(n)
        p += n
        left -= n

    /** Wait for room in the windows, and take up to `len` bytes of it. */
    private def acquire(len: Int): Int =
      lock.lock()
      try
        s.writeGuard.guard(len):
          while !s.reset && !ended && (s.sendWindow <= 0 || connSendWindow <= 0) &&
            !s.writeGuard.expired
          do s.cond.await()
        if s.reset then throw new StreamResetException("stream reset")
        if ended then throw new StreamResetException("connection closed")
        val n = math.min(math.min(len.toLong, s.sendWindow), math.min(connSendWindow, peerMaxFrame.toLong)).toInt
        s.sendWindow -= n
        connSendWindow -= n
        n
      finally lock.unlock()

    /** HEADERS for the response head. Under `writeLock`. */
    private def writeHead(end: Boolean): Unit =
      val h = head.nn
      head = null
      headerBlock.clear()
      encoder.begin(headerBlock)
      encoder.field(headerBlock, ":status", h.status.toString)
      h.headers.foreach((n, v) => if !Http2.ConnectionSpecific(n) then encoder.field(headerBlock, n, v))
      // RFC 9110 §8.6: never with 204
      if length >= 0 && h.status != 204 then encoder.field(headerBlock, "content-length", length.toString)
      writeHeaderBlock(s.id, if end then EndStream else 0)
      _headSent = true

private[httpd] object Http2Connection:
  private val EmptyBytes = new Array[Byte](0)

  /** See `spend()`: at most this many control frames per period. */
  final val BudgetFrames = 2000
  final val BudgetPeriod: FiniteDuration = 10.seconds

  final val MaxRecentlyReset = 1024

  /** See `linger()`. */
  final val LingerTime: FiniteDuration = 1.second
  final val LingerBytes = 1024 * 1024

  def readInt(b: Array[Byte], off: Int): Int =
    ((b(off) & 0xff) << 24) | ((b(off + 1) & 0xff) << 16) | ((b(off + 2) & 0xff) << 8) |
      (b(off + 3) & 0xff)

  def writeInt(b: Array[Byte], off: Int, v: Int): Unit =
    b(off) = (v >>> 24).toByte
    b(off + 1) = (v >>> 16).toByte
    b(off + 2) = (v >>> 8).toByte
    b(off + 3) = v.toByte

  /** The fields of a request, once validated. */
  final class RequestFields(
    val method: String,
    val path: String,
    val headers: Headers,
    val contentLength: Long,
    /** `:protocol` (RFC 8441), or null */
    val protocol: String | Null
  )

  /** Collects the fields of a header block, and checks them (RFC 9113
    * §8.2, §8.3).
    */
  final class Fields(maxSize: Int, maxCount: Int):
    private var method: String | Null = null
    private var scheme: String | Null = null
    private var path: String | Null = null
    private var authority: String | Null = null
    private var protocol: String | Null = null
    private var pseudoAfterRegular = false
    private var seenRegular = false
    private var malformed = false
    private val regular = new Headers.Builder
    private var count = 0
    private var size = 0L
    private var contentLength = -1L
    private var hasHost = false

    /** Over the server's header limits (the block is still decoded). */
    def tooLarge: Boolean = count > maxCount || size > maxSize

    def add(name: String, value: String): Unit =
      count += 1
      size += name.length + value.length
      if tooLarge then return
      if !validValue(value) then malformed = true
      if name.startsWith(":") then
        if seenRegular then pseudoAfterRegular = true
        name match
          case ":method" => method = once(method, value)
          case ":scheme" => scheme = once(scheme, value)
          case ":path" => path = once(path, value)
          case ":authority" => authority = once(authority, value)
          case ":protocol" => protocol = once(protocol, value)
          case _ => malformed = true
      else
        seenRegular = true
        if !validName(name) || Http2.ConnectionSpecific(name) then malformed = true
        else if name == "te" && value != "trailers" then malformed = true
        else if name == "content-length" then
          val n = value.toLongOption.getOrElse(-1L)
          if n < 0 || (contentLength >= 0 && n != contentLength) || value.exists(!_.isDigit) then
            malformed = true
          contentLength = n
        if name == "host" then hasHost = true
        regular.add(name, value)

    private def once(previous: String | Null, value: String): String =
      if previous != null then malformed = true
      value

    /** A request, or null if malformed. */
    def request(): RequestFields | Null =
      if malformed || pseudoAfterRegular || method == null then return null
      val m = method.nn
      if protocol != null then
        // RFC 8441 §4: extended CONNECT, with all of the pseudo-headers
        if m != "CONNECT" || scheme == null || path == null || path.nn.isEmpty || authority == null then
          return null
      else if m == "CONNECT" then
        // §8.5: only :method and :authority
        if scheme != null || path != null || authority == null then return null
      else if scheme == null || path == null || path.nn.isEmpty then return null
      if !Syntax.isToken(m) then return null
      val p = if path == null then authority.nn else path.nn
      if !p.forall(c => Syntax.isTargetByte(c)) then return null
      // for applications written for HTTP/1.1 (§8.3.1)
      if !hasHost && authority != null then regular.add("host", authority.nn)
      RequestFields(m, p, regular.result(), contentLength, protocol)

    /** Trailers, or null if malformed. */
    def trailers(): Headers | Null =
      if malformed || method != null || scheme != null || path != null || authority != null then null
      else regular.result()

    private def validName(name: String): Boolean =
      Syntax.isToken(name) && name.forall(c => c < 'A' || c > 'Z')

    private def validValue(value: String): Boolean =
      Syntax.isFieldValue(value) && (value.isEmpty || {
        val first = value.charAt(0)
        val last = value.charAt(value.length - 1)
        first != ' ' && first != '\t' && last != ' ' && last != '\t'
      })
