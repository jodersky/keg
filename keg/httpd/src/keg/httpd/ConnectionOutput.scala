package keg.httpd

import java.io.OutputStream

/** A connection's output buffer.
  *
  * Besides plain buffered writes, it supports writing response bodies in
  * place: a body's data is written into the buffer behind a reserved gap (a
  * "segment"), and once the data is complete, its prefix (the response head
  * and/or a chunk header) is filled into the gap, right before the data. Head,
  * framing and data then leave in a single socket write, without the data
  * being copied again. See `ServerResponse.BodyStream`.
  *
  * Not thread-safe.
  *
  * @param socket the connection's (guarded) socket output
  * @param size the size of the buffer
  * @param headReserve the gap left in front of a response's first segment,
  *   for its head. A head that doesn't fit is written separately.
  */
private[httpd] final class ConnectionOutput(
  socket: OutputStream,
  size: Int = ConnectionOutput.DefaultSize,
  val headReserve: Int = ConnectionOutput.DefaultHeadReserve
):
  /** The gap left in front of later segments, for a chunk header: the chunk
    * size in hex, and CRLF.
    */
  val chunkReserve: Int = Integer.toHexString(size).length + 2

  require(size > headReserve + chunkReserve + 2, "buffer too small for its reserves")

  private val buf = new Array[Byte](size)
  private var start = 0 // first pending byte
  private var end = 0 // end of pending bytes

  // --- plain buffered writes -----------------------------------------------

  def write(b: Array[Byte]): Unit = write(b, 0, b.length)

  /** Append bytes after the pending ones, sending them when the buffer is
    * full.
    */
  def write(b: Array[Byte], off: Int, len: Int): Unit =
    if len > size - end then
      send()
      if len > size then
        socket.write(b, off, len)
        return
    System.arraycopy(b, off, buf, end, len)
    end += len

  /** Write pending bytes to the socket. */
  def send(): Unit =
    if end > start then socket.write(buf, start, end - start)
    start = 0
    end = 0

  def flush(): Unit =
    send()
    socket.flush()

  /** Write bytes to the socket right away, ahead of pending ones, and flush.
    *
    * Only for bytes that must precede data that is still being buffered, e.g.
    * `100 Continue` while a response body is being written.
    */
  def writeDirect(b: Array[Byte]): Unit =
    socket.write(b)
    socket.flush()

  /** Drop pending bytes. */
  def discard(): Unit =
    start = 0
    end = 0

  // --- in-place segments ---------------------------------------------------

  /** Start a segment: send pending bytes, and leave a gap of `reserve` bytes.
    *
    * @return the position where the segment's data starts
    */
  def beginSegment(reserve: Int): Int =
    send()
    start = reserve
    end = reserve
    reserve

  /** Room left for data, keeping `suffix` bytes free at the end. */
  def space(suffix: Int): Int = size - suffix - end

  /** Position after the last byte of data. */
  def position: Int = end

  /** Append data to the segment. The caller checks that it fits, see
    * [[space]].
    */
  def append(b: Array[Byte], off: Int, len: Int): Unit =
    System.arraycopy(b, off, buf, end, len)
    end += len

  /** Put `prefix` in front of the segment's data, which starts at
    * `dataStart`. If it doesn't fit in the gap, it is written to the socket
    * directly (nothing else is pending in front of a segment).
    */
  def prefix(dataStart: Int, prefix: Array[Byte]): Unit =
    if prefix.length <= dataStart then
      System.arraycopy(prefix, 0, buf, dataStart - prefix.length, prefix.length)
      start = dataStart - prefix.length
    else socket.write(prefix)

private[httpd] object ConnectionOutput:
  final val DefaultSize = 16 * 1024
  final val DefaultHeadReserve = 2048
