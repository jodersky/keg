package keg.httpd
package http1

import keg.httpd.exchange.BodyInputStream
import keg.httpd.io.BufferedInput
import Syntax.*

// HTTP/1.1 request bodies, read from the connection's buffered input. They
// never read past the end of the body, so that the next request on the
// connection stays intact.

/** A body of a known length. */
private[httpd] final class FixedLengthInputStream(in: BufferedInput, length: Long)
    extends BodyInputStream:

  private var remaining = length

  def complete: Boolean = remaining == 0

  override protected def remainingKnown: Long = remaining

  protected def readBody(buf: Array[Byte], off: Int, len: Int): Int =
    if remaining == 0 then return -1
    val n = in.read(buf, off, math.min(len, remaining).toInt)
    if n == -1 then throw ConnectionClosedException("connection closed before the end of the body")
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

  private def eof() = ConnectionClosedException("connection closed before the end of the body")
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
      case _: java.io.EOFException => throw eof()

private[httpd] object ChunkedInputStream:
  final val MaxExtensionLength = 4096

/** An empty body. */
private[httpd] object EmptyInputStream:
  def apply(): BodyInputStream = new BodyInputStream:
    def complete = true
    override protected def remainingKnown = 0
    protected def readBody(buf: Array[Byte], off: Int, len: Int) = -1
