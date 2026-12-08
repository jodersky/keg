package keg.httpd
package exchange

import java.io.{IOException, InputStream}

/** A request body, as the protocol delivers it.
  *
  * Once a read fails (malformed body, limit exceeded, timeout, ...), the
  * stream is broken. In HTTP/1.1, the position in the connection is then
  * unknown, and the connection must be closed.
  *
  * Closing the stream does not close the connection.
  */
private[httpd] abstract class BodyInputStream extends InputStream:
  import BodyInputStream.SmallBody

  private var _broken = false
  private var _closed = false

  /** Whether a read failed. The connection can't be reused. */
  def broken: Boolean = _broken

  /** Whether the whole body has been read. */
  def complete: Boolean

  /** Trailers, available once the body is complete. */
  def trailers: Headers = Headers.empty

  /** Read up to `len` bytes of the body; -1 at the end. Called only with
    * len > 0, on a stream that is neither closed nor broken.
    */
  protected def readBody(buf: Array[Byte], off: Int, len: Int): Int

  /** Bytes known to remain, if the length is known. */
  protected def remainingKnown: Long = -1

  final override def read(): Int =
    val b = new Array[Byte](1)
    if read(b, 0, 1) == -1 then -1 else b(0) & 0xff

  final override def read(buf: Array[Byte], off: Int, len: Int): Int =
    java.util.Objects.checkFromIndexSize(off, len, buf.length)
    if _closed then throw new IOException("stream closed")
    if _broken then throw new IOException("stream broken by a previous error")
    if len == 0 then return 0
    try readBody(buf, off, len)
    catch
      case e: Throwable =>
        _broken = true
        throw e

  /** Reads small bodies of a known length straight into an array of their
    * size. `InputStream`'s version (behind `readAllBytes`) reads into a new
    * 16 KiB buffer and copies the result out of it: for a small body, that
    * costs more than the rest of reading it.
    *
    * Larger bodies take that path anyway, so that a declared length doesn't
    * make the server allocate memory for data that hasn't arrived.
    */
  override def readNBytes(len: Int): Array[Byte] =
    val known = remainingKnown
    if len < 0 || known < 0 || known > SmallBody then return super.readNBytes(len)
    val buf = new Array[Byte](math.min(len.toLong, known).toInt)
    var off = 0
    while off < buf.length do
      off += read(buf, off, buf.length - off) // the body can't end early: it throws
    buf

  override def close(): Unit = _closed = true

  /** Read and discard the rest of the body, if it is at most `max` bytes.
    *
    * Used by the server after the handler returns. Closing the stream does not
    * prevent draining.
    *
    * @return true if the body was read to the end and the connection can be
    *   reused
    */
  def drain(max: Long): Boolean =
    if broken then return false
    if complete then return true
    val known = remainingKnown
    if known > max then return false
    val buf = new Array[Byte](8192)
    var left = max
    try
      while !complete do
        // with no budget left, read one more byte: it tells us whether the
        // body ends here (-1) or is too large to drain
        val n = readBody(buf, 0, math.max(1, math.min(buf.length, left)).toInt)
        if n > 0 then
          left -= n
          if left < 0 then return false
      true
    catch
      case _: IOException =>
        _broken = true
        false

private[httpd] object BodyInputStream:
  /** The size up to which [[BodyInputStream.readNBytes]] reads into an array
    * of the body's size: `InputStream`'s own first buffer.
    */
  final val SmallBody = 16 * 1024
