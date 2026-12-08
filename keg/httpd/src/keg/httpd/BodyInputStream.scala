package keg.httpd

import java.io.{EOFException, IOException, InputStream}
import Syntax.*

/** A request body, read from the connection's buffered input.
  *
  * Never reads past the end of the body, so that the next request on the
  * connection stays intact. Once a read fails (malformed body, limit exceeded,
  * timeout, ...), the stream is broken: the position in the connection is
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

/** A body of a known length. */
private[httpd] final class FixedLengthInputStream(in: BufferedInput, length: Long)
    extends BodyInputStream:

  private var remaining = length

  def complete: Boolean = remaining == 0

  override protected def remainingKnown: Long = remaining

  protected def readBody(buf: Array[Byte], off: Int, len: Int): Int =
    if remaining == 0 then return -1
    val n = in.read(buf, off, math.min(len, remaining).toInt)
    if n == -1 then throw new EOFException("connection closed before the end of the body")
    remaining -= n
    n

  override def available(): Int =
    math.min(in.buffered, remaining).toInt

/** A body in chunked transfer coding (RFC 9112 §7.1).
  *
  * Strict about syntax, as leniency here is a source of request smuggling:
  * chunk sizes must be hex digits, extensions may not contain control
  * characters, and every line must end in CRLF.
  *
  * The size limit is checked against each chunk's declared size, before its
  * data is read.
  *
  * @param fields parser for the trailer section, with the server's header
  *   limits
  */
private[httpd] final class ChunkedInputStream(
  in: BufferedInput,
  fields: HeadParser,
  maxSize: Long
) extends BodyInputStream:

  // bytes left in the current chunk; -1 before a chunk header has been read
  private var remaining = -1L
  private var total = 0L
  private var done = false
  private var _trailers = Headers.empty

  def complete: Boolean = done

  override def trailers: Headers = _trailers

  protected def readBody(buf: Array[Byte], off: Int, len: Int): Int =
    if done then return -1
    if remaining <= 0 then
      if remaining == 0 then expectCrlf() // end of previous chunk's data
      remaining = readChunkSize()
      if remaining == 0 then
        readTrailers()
        done = true
        return -1
    val n = in.read(buf, off, math.min(len, remaining).toInt)
    if n == -1 then throw eof()
    remaining -= n
    n

  override def available(): Int =
    if remaining > 0 then math.min(in.buffered, remaining).toInt else 0

  private def eof() = new EOFException("connection closed before the end of the body")
  private def malformed(msg: String) = new MalformedRequestException(msg)

  private def readByte(): Int =
    val b = in.read()
    if b == -1 then throw eof()
    b

  private def expectCrlf(): Unit =
    if readByte() != CR || readByte() != LF then
      throw malformed("chunk data not followed by CRLF")

  /** Parse `chunk-size [ chunk-ext ] CRLF`. */
  private def readChunkSize(): Long =
    var size = 0L
    var digits = 0
    var b = readByte()
    while hexValue(b) >= 0 do
      // 15 hex digits always fit in a Long; this also bounds leading zeros
      digits += 1
      if digits > 15 then throw malformed("chunk size too large")
      size = (size << 4) | hexValue(b)
      b = readByte()
    if digits == 0 then throw malformed("invalid chunk size")

    // chunk extensions: `*( BWS ";" ... )`. Ignored, but they must start with
    // ';', and be bounded and free of control characters.
    var extLength = 0
    while b == SP || b == HT do
      extLength += 1
      if extLength > ChunkedInputStream.MaxExtensionLength then
        throw malformed("chunk extensions too long")
      b = readByte()
    if b != CR && b != ';' then throw malformed("invalid chunk size")
    while b != CR do
      if !isFieldValueByte(b) then throw malformed("invalid character in chunk extension")
      extLength += 1
      if extLength > ChunkedInputStream.MaxExtensionLength then
        throw malformed("chunk extensions too long")
      b = readByte()
    if readByte() != LF then throw malformed("CR not followed by LF")

    if size > maxSize - total then throw new PayloadTooLargeException(maxSize)
    total += size
    size

  private def hexValue(b: Int): Int =
    if b >= '0' && b <= '9' then b - '0'
    else if b >= 'a' && b <= 'f' then b - 'a' + 10
    else if b >= 'A' && b <= 'F' then b - 'A' + 10
    else -1

  private def readTrailers(): Unit =
    try _trailers = fields.parseFields(in)
    catch
      case e: RequestHeadException => throw malformed("invalid trailers: " + e.getMessage)

private[httpd] object ChunkedInputStream:
  final val MaxExtensionLength = 4096

/** An empty body. */
private[httpd] object EmptyInputStream:
  def apply(): BodyInputStream = new BodyInputStream:
    def complete = true
    override protected def remainingKnown = 0
    protected def readBody(buf: Array[Byte], off: Int, len: Int) = -1
