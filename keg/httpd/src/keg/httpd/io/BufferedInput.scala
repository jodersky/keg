package keg.httpd
package io

/** A buffered reader over a connection's input.
  *
  * One instance lives for the whole connection and is shared by the head
  * parser and the body streams, so that bytes read ahead (e.g. of a pipelined
  * request) are never lost.
  *
  * Every read from the socket is bounded either by an idle timeout (each read
  * may block at most that long) or by a deadline (all reads together must
  * finish before it). Both are enforced by `guard`. Exceeding them throws a
  * [[java.net.SocketTimeoutException]].
  *
  * Not thread-safe.
  */
private[httpd] final class BufferedInput(
  in: StreamSocket,
  guard: IoGuard = IoGuard.unchecked("read"),
  bufferSize: Int = BufferedInput.DefaultSize
):
  private val buf = new Array[Byte](bufferSize)
  private var pos = 0
  private var lim = 0

  private var hasDeadline = false
  private var idleNanos = 0L // 0: no timeout

  /** Bound all subsequent reads by a deadline, in System.nanoTime units. */
  def setDeadline(nanos: Long): Unit =
    hasDeadline = true
    guard.setDeadline(nanos)

  /** Bound each subsequent read by a timeout, in milliseconds. 0 means no
    * timeout.
    */
  def setIdleTimeout(millis: Int): Unit =
    hasDeadline = false
    idleNanos = millis * 1_000_000L
    guard.clearDeadline()

  /** Enforce a minimum rate on subsequent reads, see [[IoGuard]]. */
  def setMinRate(rate: DataRate): Unit = guard.setMinRate(rate)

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
    if pos == lim && len >= buf.length then return readDirect(dst, off, len)
    if pos == lim && fill() <= 0 then return -1
    val n = math.min(len, lim - pos)
    System.arraycopy(buf, pos, dst, off, n)
    pos += n
    n

  /** A large read with nothing buffered: straight into `dst`, so that the
    * buffer can be small without costing more reads for large bodies.
    */
  private def readDirect(dst: Array[Byte], off: Int, len: Int): Int =
    var n = 0
    while n == 0 do
      if !hasDeadline && idleNanos > 0 then guard.setDeadline(System.nanoTime() + idleNanos)
      n = closed(guard.guard(0)(in.read(dst, off, len)))
    if n > 0 then guard.transferred(n)
    n

  private def fill(): Int =
    pos = 0
    lim = 0
    var n = 0
    while n == 0 do
      if !hasDeadline && idleNanos > 0 then guard.setDeadline(System.nanoTime() + idleNanos)
      n = closed(guard.guard(0)(in.read(buf, 0, buf.length)))
    if n > 0 then
      lim = n
      guard.transferred(n)
    n

private[httpd] object BufferedInput:
  /** Room for most request heads. Each connection has one, idle or not; large
    * reads bypass it.
    */
  final val DefaultSize = 4096
