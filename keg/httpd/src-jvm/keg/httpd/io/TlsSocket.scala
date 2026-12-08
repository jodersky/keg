package keg.httpd
package io

import java.io.{EOFException, IOException}
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.{SSLEngine, SSLException, SSLHandshakeException, SSLSession}
import javax.net.ssl.SSLEngineResult.{HandshakeStatus, Status}

/** TLS over a stream socket, with an `SSLEngine`.
  *
  * All I/O goes through `net`, the plain socket, so the connection's guards
  * and the watchdog work as without TLS: they unblock `net`.
  *
  * Reads and writes may run at the same time on two threads (tunnels), and
  * are serialized by a lock each. Reading sometimes requires writing (a TLS
  * 1.3 key update must be answered, a TLS 1.2 close_notify too): the reader
  * then takes the write lock. The writer never takes the read lock, so they
  * can't deadlock.
  *
  * Such a write blocks if the client doesn't read, and the read guard can't
  * end it by shutting down input. So `shutdownInput` closes the socket
  * instead while one is in progress; otherwise a client could hold a
  * connection forever.
  *
  * Renegotiation (TLS 1.2) is refused: a writer would have to wait for the
  * reader to receive the new handshake, which may never be read (no request
  * is being read while a response is written).
  */
private[httpd] final class TlsSocket(net: StreamSocket, engine: SSLEngine) extends StreamSocket:
  import TlsSocket.*

  def remoteAddress: SocketAddress = net.remoteAddress

  @volatile private var established = false

  // a write made while reading is in progress; input was shut down. Each
  // side sets its flag, then checks the other's: one sees the other.
  @volatile private var writingForReader = false
  @volatile private var inputShutDown = false

  // --- reading, guarded by readLock -------------------------------------------

  private val readLock = ReentrantLock()
  // received bytes, not yet decrypted (write mode)
  private var netIn = ByteBuffer.allocate(engine.getSession.getPacketBufferSize)
  // decrypted bytes, not yet returned (read mode)
  private var appIn = ByteBuffer.allocate(engine.getSession.getApplicationBufferSize).flip()
  private var appBufferSize = engine.getSession.getApplicationBufferSize
  private var inputClosed = false

  // --- writing, guarded by writeLock ------------------------------------------

  private val writeLock = ReentrantLock()
  // encrypted bytes, not yet sent (write mode)
  private var netOut = ByteBuffer.allocate(engine.getSession.getPacketBufferSize)
  private var fileBuf: Array[Byte] | Null = null

  /** Do the handshake. Any application data received with its last messages
    * is kept for `read`.
    */
  def handshake(): SSLSession =
    try
      engine.beginHandshake()
      var hs = engine.getHandshakeStatus
      while hs != HandshakeStatus.NOT_HANDSHAKING && hs != HandshakeStatus.FINISHED do
        hs match
          case HandshakeStatus.NEED_WRAP => wrapHandshake()
          case HandshakeStatus.NEED_TASK => runTasks()
          case _ => // NEED_UNWRAP, NEED_UNWRAP_AGAIN
            readLock.lock()
            try
              decryptBuffered()
              if inputClosed then throw new EOFException("connection closed during the TLS handshake")
            finally readLock.unlock()
        hs = engine.getHandshakeStatus
    catch
      case e: SSLException =>
        // tell the client why: the engine has prepared an alert
        writeLock.lock()
        try
          engine.closeOutbound()
          while !engine.isOutboundDone do wrap(NoData, 0, 0)
          flush()
        catch case _: IOException => ()
        finally writeLock.unlock()
        throw e
    established = true
    appBufferSize = engine.getSession.getApplicationBufferSize
    engine.getSession

  // --- StreamSocket -------------------------------------------------------------

  def read(b: Array[Byte], off: Int, len: Int): Int =
    if len == 0 then return 0
    readLock.lock()
    try
      var result = 0
      while result == 0 do
        if appIn.hasRemaining then
          result = math.min(len, appIn.remaining)
          appIn.get(b, off, result)
        else if inputClosed then result = -1
        else if len >= appBufferSize then
          // a whole record fits: decrypt it in place, without copying
          unwrap(ByteBuffer.wrap(b, off, len)) match
            case EndOfInput => inputClosed = true
            case Overflow => decryptBuffered()
            case n => result = n
        else decryptBuffered()
      result
    finally readLock.unlock()

  def write(b: Array[Byte], off: Int, len: Int): Int =
    write(Array(ByteBuffer.wrap(b, off, len)), 0, 1).toInt

  /** Encrypts and sends everything: records are sent as they fill the output
    * buffer, one system call each.
    */
  def write(bufs: Array[ByteBuffer], off: Int, len: Int): Long =
    writeLock.lock()
    try
      var total = 0L
      while hasRemaining(bufs, off, len) do total += wrap(bufs, off, len)
      flush()
      total
    finally writeLock.unlock()

  def sendFile(file: FileChannel, position: Long, count: Long): Long =
    // the data must be encrypted: copy it through a buffer
    writeLock.lock()
    try
      if fileBuf == null then fileBuf = new Array[Byte](16 * 1024)
      val buf = fileBuf.nn
      val n = file.read(ByteBuffer.wrap(buf, 0, math.min(count, buf.length.toLong).toInt), position)
      if n <= 0 then 0
      else
        write(buf, 0, n)
        n
    finally writeLock.unlock()

  /** Sends `close_notify`, then shuts down the socket's output. */
  def shutdownOutput(): Unit =
    writeLock.lock()
    try
      engine.closeOutbound()
      try
        while !engine.isOutboundDone do wrap(NoData, 0, 0)
        flush()
      catch case _: IOException => ()
    finally writeLock.unlock()
    net.shutdownOutput()

  /** May be called from any thread: doesn't wait for the locks. Closes the
    * socket if the reader is writing, see the class description.
    */
  def shutdownInput(): Unit =
    inputShutDown = true
    if writingForReader then net.close() else net.shutdownInput()

  /** May be called from any thread: doesn't wait for the locks, so sends no
    * `close_notify`, see [[shutdownOutput]].
    */
  def close(): Unit = net.close()

  // --- decrypting ---------------------------------------------------------------

  /** Decrypt into `appIn`, which must be empty or have room for a record. */
  private def decryptBuffered(): Unit =
    appIn.compact()
    val n = try unwrap(appIn) finally appIn.flip()
    if n == EndOfInput then inputClosed = true
    else if n == Overflow && !appIn.hasRemaining then
      // the record is larger than the buffer: the session's sizes changed
      appIn = ByteBuffer.allocate(math.max(appIn.capacity * 2, engine.getSession.getApplicationBufferSize)).flip()

  /** Decrypt into `dst`, reading from the socket as needed, until a record has
    * been processed.
    *
    * @return the number of bytes decrypted (0 for a handshake record),
    *   [[EndOfInput]] or [[Overflow]] (`dst` is too small for the record)
    */
  private def unwrap(dst: ByteBuffer): Int =
    var result = -3
    while result == -3 do
      netIn.flip()
      val r =
        try engine.unwrap(netIn, dst)
        finally netIn.compact()
      r.getStatus match
        case Status.OK =>
          handleHandshake(r.getHandshakeStatus)
          if r.bytesConsumed > 0 || r.bytesProduced > 0 then result = r.bytesProduced
        case Status.BUFFER_UNDERFLOW =>
          if !netIn.hasRemaining then
            // the record is larger than the buffer: the session's sizes changed
            val bigger = ByteBuffer.allocate(math.max(netIn.capacity * 2, engine.getSession.getPacketBufferSize))
            netIn.flip()
            bigger.put(netIn)
            netIn = bigger
          val n = net.read(netIn.array, netIn.arrayOffset + netIn.position, netIn.remaining)
          if n < 0 then
            // closed without close_notify: a truncation attack in theory, but
            // common, and HTTP's framing tells whether a message is complete
            try engine.closeInbound()
            catch case _: SSLException => ()
            result = EndOfInput
          else netIn.position(netIn.position + n)
        case Status.BUFFER_OVERFLOW => result = Overflow
        case Status.CLOSED => // close_notify received
          if r.getHandshakeStatus == HandshakeStatus.NEED_WRAP then
            // TLS 1.2 answers with close_notify; best effort
            try writeForReader()
            catch case _: IOException => ()
          result = if r.bytesProduced > 0 then r.bytesProduced else EndOfInput
    result

  /** Act on the handshake status after decrypting a record. */
  private def handleHandshake(status: HandshakeStatus): Unit =
    var hs = status
    while hs == HandshakeStatus.NEED_TASK || hs == HandshakeStatus.NEED_WRAP do
      if established && engine.getSession.getProtocol != "TLSv1.3" then
        throw new SSLHandshakeException("TLS renegotiation is not supported")
      if hs == HandshakeStatus.NEED_TASK then runTasks()
      else if established then writeForReader()
      else wrapHandshake() // the handshake is under the write guard
      hs = engine.getHandshakeStatus

  private def runTasks(): Unit =
    var task = engine.getDelegatedTask
    while task != null do
      task.run()
      task = engine.getDelegatedTask

  // --- encrypting ---------------------------------------------------------------

  /** Send what the engine needs, for a reader. */
  private def writeForReader(): Unit =
    writingForReader = true
    try
      if inputShutDown then throw new java.net.SocketException("input shut down")
      wrapHandshake()
    finally writingForReader = false

  /** Send what the handshake needs (or a key update, or close_notify). */
  private def wrapHandshake(): Unit =
    writeLock.lock()
    try
      while engine.getHandshakeStatus == HandshakeStatus.NEED_WRAP do wrap(NoData, 0, 0)
      flush()
    finally writeLock.unlock()

  /** Encrypt one record into `netOut`, sending what's there first if needed.
    *
    * @return the number of bytes of `bufs` consumed
    */
  private def wrap(bufs: Array[ByteBuffer], off: Int, len: Int): Long =
    val r = engine.wrap(bufs, off, len, netOut)
    r.getStatus match
      case Status.OK =>
        if r.getHandshakeStatus == HandshakeStatus.NEED_TASK then runTasks()
        else if r.getHandshakeStatus == HandshakeStatus.NEED_UNWRAP && established then
          throw new SSLHandshakeException("TLS renegotiation is not supported")
        if r.bytesConsumed == 0 && r.bytesProduced == 0 then
          throw new SSLException(s"TLS engine made no progress (${r.getHandshakeStatus})")
        if netOut.remaining < engine.getSession.getPacketBufferSize then flush()
      case Status.BUFFER_OVERFLOW =>
        if netOut.position > 0 then flush()
        else netOut = ByteBuffer.allocate(math.max(netOut.capacity * 2, engine.getSession.getPacketBufferSize))
      case Status.CLOSED =>
        if r.bytesProduced == 0 then throw new SSLException("TLS connection closed")
        flush()
      case Status.BUFFER_UNDERFLOW => throw new IllegalStateException("unexpected underflow when encrypting")
    r.bytesConsumed

  private def flush(): Unit =
    netOut.flip()
    while netOut.hasRemaining do
      val n = net.write(netOut.array, netOut.arrayOffset + netOut.position, netOut.remaining)
      netOut.position(netOut.position + n)
    netOut.clear()

private[httpd] object TlsSocket:
  private final val EndOfInput = -1
  private final val Overflow = -2
  private val NoData = Array(ByteBuffer.allocate(0))

  private def hasRemaining(bufs: Array[ByteBuffer], off: Int, len: Int): Boolean =
    var i = off
    while i < off + len do
      if bufs(i).hasRemaining then return true
      i += 1
    false
