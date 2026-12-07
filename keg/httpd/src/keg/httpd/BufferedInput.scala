package keg.httpd

import java.io.InputStream
import java.net.SocketTimeoutException

/** A buffered reader over a connection's input stream.
  *
  * One instance lives for the whole connection and is shared by the head
  * parser and the body streams, so that bytes read ahead (e.g. of a pipelined
  * request) are never lost.
  *
  * Every read from the underlying stream is bounded either by an idle timeout
  * (each read may block at most that long) or by a deadline (all reads
  * together must finish before it). Timeouts are applied through
  * `setReadTimeout`, which is typically `Socket.setSoTimeout`. Exceeding them
  * throws a [[java.net.SocketTimeoutException]].
  *
  * Not thread-safe.
  */
private[httpd] final class BufferedInput(
  in: InputStream,
  setReadTimeout: Int => Unit,
  bufferSize: Int = 8192
):
  private val buf = new Array[Byte](bufferSize)
  private var pos = 0
  private var lim = 0

  private var hasDeadline = false
  private var deadline = 0L // System.nanoTime based
  private var idleMillis = 0

  /** Bound all subsequent reads by a deadline, in System.nanoTime units. */
  def setDeadline(nanos: Long): Unit =
    hasDeadline = true
    deadline = nanos

  /** Bound each subsequent read by a timeout, in milliseconds. 0 means no
    * timeout.
    */
  def setIdleTimeout(millis: Int): Unit =
    hasDeadline = false
    idleMillis = millis

  /** Number of bytes buffered, which can be read without blocking. */
  def buffered: Int = lim - pos

  /** Wait until at least one byte is available.
    *
    * @return false on EOF
    */
  def await(): Boolean = pos < lim || fill() > 0

  /** Read one byte, or -1 on EOF. */
  def read(): Int =
    if pos == lim && fill() <= 0 then -1
    else
      val b = buf(pos) & 0xff
      pos += 1
      b

  /** Read up to `len` bytes, blocking only if nothing is buffered.
    *
    * @return the number of bytes read, or -1 on EOF
    */
  def read(dst: Array[Byte], off: Int, len: Int): Int =
    if len == 0 then return 0
    if pos == lim && fill() <= 0 then return -1
    val n = math.min(len, lim - pos)
    System.arraycopy(buf, pos, dst, off, n)
    pos += n
    n

  private def fill(): Int =
    pos = 0
    lim = 0
    var n = 0
    while n == 0 do
      applyTimeout()
      n = in.read(buf, 0, buf.length)
    if n > 0 then lim = n
    n

  private def applyTimeout(): Unit =
    if hasDeadline then
      val remaining = deadline - System.nanoTime()
      if remaining <= 0 then throw new SocketTimeoutException("deadline exceeded")
      // round up, so that we never pass 0 (which means no timeout)
      val millis = (remaining + 999_999) / 1_000_000
      setReadTimeout(math.min(millis, Int.MaxValue).toInt)
    else setReadTimeout(idleMillis)
