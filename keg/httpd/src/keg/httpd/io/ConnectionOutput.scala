package keg.httpd
package io

import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** A connection's output buffer.
  *
  * Besides plain buffered writes, it lets a response body send the buffered
  * bytes together with other pieces (a chunk header, a large array, a chunk
  * trailer) in a single gathering write (`writev`), so that framing never
  * requires moving or copying data. See `ServerResponse.BodyStream`.
  *
  * Not thread-safe, except that [[writeDirect]] may be called from another
  * thread: writes to the socket are serialized.
  *
  * @param socket the connection's socket
  * @param guard enforces write deadlines
  * @param size the size of the buffer
  */
private[httpd] final class ConnectionOutput(
  socket: StreamSocket,
  guard: IoGuard = IoGuard.unchecked("write"),
  val size: Int = ConnectionOutput.DefaultSize
):
  private val buf = new Array[Byte](size)
  private var end = 0 // end of pending bytes
  @volatile private var _sends = 0L
  private val lock = new Object

  /** Number of writes to the socket so far, except [[writeDirect]]. Tells
    * whether anything buffered at some point has been sent since.
    */
  def sends: Long = _sends

  // --- plain buffered writes -----------------------------------------------

  def write(b: Array[Byte]): Unit = write(b, 0, b.length)

  /** Append bytes after the pending ones, sending them when the buffer is
    * full.
    */
  def write(b: Array[Byte], off: Int, len: Int): Unit =
    if len > size - end then
      if len > size then
        gather(Array(slice(0, end), ByteBuffer.wrap(b, off, len)))
        end = 0
        return
      send()
    System.arraycopy(b, off, buf, end, len)
    end += len

  /** Write pending bytes to the socket. */
  def send(): Unit =
    if end > 0 then
      lock.synchronized:
        _sends += 1
        writeFully(buf, 0, end)
    end = 0

  def flush(): Unit = send()

  /** Write bytes to the socket right away, ahead of pending ones, unless
    * `unless` holds. `unless` is evaluated with other writes excluded.
    *
    * Only for bytes that must precede data that is still being buffered, e.g.
    * `100 Continue` while a response is being written. May be called from
    * another thread than the one writing.
    */
  def writeDirect(b: Array[Byte], unless: => Boolean = false): Unit =
    lock.synchronized:
      if !unless then writeFully(b, 0, b.length)

  /** Send pending bytes, then `count` bytes of `file` from `position`,
    * without copying them through the buffer where possible (sendfile).
    *
    * @throws EOFException if the file ends before `count` bytes
    */
  def transferFile(file: FileChannel, position: Long, count: Long): Unit =
    send()
    lock.synchronized:
      _sends += 1
      var pos = position
      val end = position + count
      while pos < end do
        val n = closed(guard.guard(end - pos)(socket.sendFile(file, pos, end - pos)))
        guard.transferred(n)
        if n == 0 && pos >= file.size() then
          throw new EOFException(s"file ended after ${pos - position} of $count bytes")
        pos += n

  /** Write all of `bufs` in as few system calls as possible (usually one).
    * The caller resets what it took from the buffer, see [[discard]].
    */
  def gather(bufs: Array[ByteBuffer]): Unit = lock.synchronized:
    _sends += 1
    var i = 0
    while i < bufs.length do
      if !bufs(i).hasRemaining then i += 1
      else if i == bufs.length - 1 then
        // a plain write is cheaper than writev with one buffer
        val b = bufs(i)
        val n = closed(guard.guard(b.remaining)(socket.write(b.array, b.arrayOffset + b.position, b.remaining)))
        guard.transferred(n)
        b.position(b.position + n)
      else
        var remaining = 0L
        var j = i
        while j < bufs.length do
          remaining += bufs(j).remaining
          j += 1
        guard.transferred(closed(guard.guard(remaining)(socket.write(bufs, i, bufs.length - i))))

  private def writeFully(b: Array[Byte], off: Int, len: Int): Unit =
    var pos = off
    val end = off + len
    while pos < end do
      val n = closed(guard.guard(end - pos)(socket.write(b, pos, end - pos)))
      guard.transferred(n)
      pos += n

  /** Drop pending bytes. */
  def discard(): Unit = end = 0

  // --- direct access, for response bodies ----------------------------------

  /** Room left in the buffer. */
  def space: Int = size - end

  /** Number of pending bytes. */
  def position: Int = end

  /** A view of pending bytes, for [[gather]]. */
  def slice(from: Int, until: Int): ByteBuffer = ByteBuffer.wrap(buf, from, until - from)

  /** Append data. The caller checks that it fits, see [[space]]. */
  def append(b: Array[Byte], off: Int, len: Int): Unit =
    System.arraycopy(b, off, buf, end, len)
    end += len

  /** Read up to `max` bytes from `in` into the buffer. The caller checks
    * that they fit, see [[space]].
    *
    * @return the number of bytes read, or -1 at the end of `in`
    */
  def appendFrom(in: java.io.InputStream, max: Int): Int =
    val n = in.read(buf, end, max)
    if n > 0 then end += n
    n

  /** Read up to `max` bytes of `file` at `position` into the buffer. The
    * caller checks that they fit, see [[space]].
    *
    * @return the number of bytes read, or -1 at the end of `file`
    */
  def appendFrom(file: FileChannel, position: Long, max: Int): Int =
    val n = file.read(ByteBuffer.wrap(buf, end, max), position)
    if n > 0 then end += n
    n

private[httpd] object ConnectionOutput:
  /** Gathers small writes (a head, a small body). Each connection has one,
    * idle or not; larger writes go out without it, see [[gather]].
    */
  final val DefaultSize = 4096

/** Run a socket operation; a failure other than a timeout means the
  * connection is gone (closed by the client, reset).
  */
private[httpd] inline def closed[A](inline op: => A): A =
  try op
  catch
    case e: (java.net.SocketTimeoutException | ConnectionClosedException) => throw e
    case e: java.io.IOException => throw ConnectionClosedException(s"connection closed: ${e.getMessage}", e)
