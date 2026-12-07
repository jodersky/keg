package keg.httpd

import java.io.{IOException, OutputStream}
import java.nio.charset.StandardCharsets.ISO_8859_1
import scala.concurrent.duration.*

/** The server's implementation of [[Response]], for one request on a
  * connection.
  *
  * Headers are frozen when [[body]] is called, but nothing is written until
  * the connection's buffer fills up, the body is flushed, or it is closed.
  * Framing is decided at that point: a body that is closed while still fully
  * buffered is sent with a content length rather than chunked. Until then,
  * the server can still replace the response with an error (see
  * [[sendError]]).
  *
  * @param out the connection's output
  * @param guard enforces write deadlines on `out`
  * @param isHead whether the request method is HEAD
  * @param http11 whether the client speaks HTTP/1.1 (otherwise 1.0)
  * @param requestKeepAlive whether the client allows reusing the connection
  * @param closing whether the server is shutting down, in which case the
  *   connection is not reused
  */
private[httpd] final class ServerResponse(
  out: ConnectionOutput,
  guard: WriteGuard,
  isHead: Boolean,
  http11: Boolean,
  requestKeepAlive: Boolean,
  defaultWriteTimeout: Duration,
  closing: () => Boolean = () => false
) extends Response:
  import ServerResponse.*

  private var state = State.Open
  private var statusCode = 200
  private var reason = ""
  private var headers = new Headers.Builder
  private var length = -1L
  private var closeRequested = false
  private var timeoutSet = false

  private var trailers: Headers.Builder | Null = null
  private var stream: BodyStream | Null = null

  private var _headWritten = false
  private var _keepAlive = false

  /** Whether the status line and headers have been written. */
  def headWritten: Boolean = _headWritten

  // --- application API ---------------------------------------------------

  private def checkOpen(): Unit =
    if state != State.Open then throw new IllegalStateException("response already committed")

  def status(code: Int, message: String): Unit =
    checkOpen()
    require(code >= 200 && code <= 599, s"invalid status code: $code")
    require(Syntax.isFieldValue(message), "invalid reason phrase")
    statusCode = code
    reason = message

  def header(name: String, value: String): Unit =
    checkOpen()
    headers.add(validName(name), validValue(name, value))

  def contentLength(length: Long): Unit =
    checkOpen()
    require(length >= 0, "content length must not be negative")
    this.length = length

  def closeConnection(): Unit = closeRequested = true

  def writeTimeout(timeout: Duration): Unit =
    require(timeout ne Duration.Undefined, "timeout must not be Duration.Undefined")
    timeoutSet = true
    guard.setTimeout(timeout)

  def body(): OutputStream =
    checkOpen()
    state = State.Streaming
    val s = new BodyStream
    stream = s
    s

  def trailer(name: String, value: String): Unit =
    if state != State.Streaming then
      throw new IllegalStateException("trailers can only be added while sending the body")
    if length >= 0 || !http11 || !bodyAllowed || (_headWritten && framing != Framing.Chunked) then
      throw new IllegalStateException("trailers require a chunked body")
    val n = validName(name)
    val v = validValue(name, value)
    val t = trailers match
      case null =>
        val t = new Headers.Builder
        trailers = t
        t
      case t: Headers.Builder => t
    t.add(n, v)

  def websocket(handler: WsConnection => Unit, options: WsOptions): Unit =
    throw new UnsupportedOperationException("websockets are not implemented yet")

  // --- server API ----------------------------------------------------------

  /** Called by the server once the handler has returned normally.
    *
    * @return true if the response is complete and the connection can be
    *   reused
    */
  def finish(): Boolean =
    if state == State.Done then _keepAlive
    else
      // The application didn't complete the response. If nothing was sent
      // yet, it can still be replaced by an error.
      if !_headWritten then sendError(500)
      false

  /** Whether the application completed the response (closed the body). */
  def complete: Boolean = state == State.Done

  /** Send `100 Continue`, unless the head has already been written. */
  def sendContinue(): Unit =
    if !_headWritten then
      if !timeoutSet then guard.setTimeout(defaultWriteTimeout)
      // body data may be buffered already; this must go out before it
      out.writeDirect(Continue)

  /** Replace the response with an empty error response, and close the
    * connection afterwards. Possible only as long as the head has not been
    * written.
    */
  def sendError(code: Int): Unit =
    if _headWritten then throw new IllegalStateException("response already sent")
    statusCode = code
    reason = ""
    headers = new Headers.Builder
    trailers = null
    length = 0
    closeRequested = true
    state = State.Streaming
    try
      out.discard() // body data of the replaced response, if any
      out.write(head(Framing.Fixed).toString.getBytes(ISO_8859_1))
      out.flush()
      state = State.Done
    catch
      case e: IOException =>
        state = State.Broken
        throw e

  // --- implementation ------------------------------------------------------

  private def bodyAllowed: Boolean =
    !isHead && statusCode != 204 && statusCode != 304

  private var framing = Framing.Fixed

  /** The status line and headers, with the given framing. Commits to the
    * framing: the caller must send them.
    */
  private def head(f: Framing): java.lang.StringBuilder =
    framing = f
    _keepAlive = requestKeepAlive && !closeRequested && f != Framing.CloseDelimited &&
      !closing()
    if !timeoutSet then guard.setTimeout(defaultWriteTimeout)

    val sb = new java.lang.StringBuilder(256)
    sb.append("HTTP/1.1 ").append(statusCode).append(' ')
    sb.append(if reason.isEmpty then reasonPhrase(statusCode) else reason).append("\r\n")
    val h = headers.result()
    var i = 0
    while i < h.size do
      sb.append(h.names(i)).append(": ").append(h.values(i)).append("\r\n")
      i += 1
    // RFC 9110 §6.6.1: origin servers with a clock must send a date
    if h.get("date").isEmpty then sb.append("date: ").append(HttpDate.now()).append("\r\n")
    f match
      case Framing.Fixed =>
        // RFC 9110 §8.6: never with 204
        if length >= 0 && statusCode != 204 then
          sb.append("content-length: ").append(length).append("\r\n")
      case Framing.Chunked =>
        sb.append("transfer-encoding: chunked\r\n")
      case Framing.CloseDelimited =>
    if http11 && !_keepAlive then sb.append("connection: close\r\n")
    else if !http11 && _keepAlive then sb.append("connection: keep-alive\r\n")
    sb.append("\r\n")

    _headWritten = true
    sb

  /** The response body, written in place into the connection's buffer.
    *
    * Data is written into segments of the connection's buffer (see
    * [[ConnectionOutput]]). When a segment is complete (the buffer is full,
    * or the body is flushed or closed), its prefix is filled in: the head, for
    * the first one, and a chunk header if the body is chunked. Head, framing
    * and data then leave in one socket write, and the data is copied only
    * once, from the application's array into the buffer.
    */
  private final class BodyStream extends OutputStream:
    private var written = 0L // body bytes accepted from the application
    private var dataStart = out.beginSegment(out.headReserve)

    private def checkWritable(): Unit =
      state match
        case State.Streaming =>
        case State.Broken => throw new IOException("response broken by a previous error")
        case _ => throw new IOException("stream closed")

    def write(b: Int): Unit =
      val a = new Array[Byte](1)
      a(0) = b.toByte
      write(a, 0, 1)

    override def write(b: Array[Byte], off: Int, len: Int): Unit =
      java.util.Objects.checkFromIndexSize(off, len, b.length)
      checkWritable()
      if len == 0 then return
      if length >= 0 && written + len > length then
        throw new IOException("response body exceeds the declared content length")
      written += len
      if !bodyAllowed then return // discarded
      guarded:
        var pos = off
        var left = len
        while left > 0 do
          var room = out.space(Crlf.length)
          if room == 0 then
            finishSegment(last = false)
            out.send()
            dataStart = out.beginSegment(out.chunkReserve)
            room = out.space(Crlf.length)
          val n = math.min(left, room)
          out.append(b, pos, n)
          pos += n
          left -= n

    override def flush(): Unit =
      checkWritable()
      guarded:
        finishSegment(last = false)
        out.flush()
        dataStart = out.beginSegment(out.chunkReserve)

    override def close(): Unit =
      if state == State.Done then return
      checkWritable()
      if bodyAllowed && length >= 0 && written < length then
        state = State.Broken
        throw new IOException(
          s"response body closed after $written of $length declared bytes"
        )
      guarded:
        finishSegment(last = true)
        if framing == Framing.Chunked then
          out.write(LastChunk)
          trailers match
            case null =>
            case t: Headers.Builder =>
              val h = t.result()
              val sb = new java.lang.StringBuilder
              var i = 0
              while i < h.size do
                sb.append(h.names(i)).append(": ").append(h.values(i)).append("\r\n")
                i += 1
              out.write(sb.toString.getBytes(ISO_8859_1))
          out.write(Crlf)
        out.flush()
      state = State.Done

    private inline def guarded(inline body: Unit): Unit =
      try body
      catch
        case e: IOException =>
          state = State.Broken
          throw e

    /** Complete the current segment: fill in its prefix (the head if it
      * hasn't been written, and a chunk header if chunked) and suffix. The
      * segment stays pending in the connection's buffer.
      */
    private def finishSegment(last: Boolean): Unit =
      val dataLength = out.position - dataStart
      val prefix =
        if !_headWritten then
          val f =
            if !bodyAllowed then Framing.Fixed // sends the declared length, if any
            else if length >= 0 then Framing.Fixed
            else if last && trailers == null then
              length = dataLength
              Framing.Fixed
            else if http11 then Framing.Chunked
            else Framing.CloseDelimited
          head(f)
        else new java.lang.StringBuilder(8)
      if framing == Framing.Chunked && dataLength > 0 then
        prefix.append(Integer.toHexString(dataLength)).append("\r\n")
        out.append(Crlf, 0, Crlf.length) // room was kept, see write
      if prefix.length > 0 then out.prefix(dataStart, prefix.toString.getBytes(ISO_8859_1))

  private def validName(name: String): String =
    require(Syntax.isToken(name), s"invalid header name: '$name'")
    val n = Syntax.toLowerAscii(name)
    require(!Reserved.contains(n), s"header '$n' is managed by the server")
    n

  private def validValue(name: String, value: String): String =
    require(Syntax.isFieldValue(value), s"invalid value for header '$name'")
    value

private[httpd] object ServerResponse:

  enum State:
    case Open, Streaming, Done, Broken

  enum Framing:
    case Fixed, Chunked, CloseDelimited

  private val Reserved = Set("content-length", "transfer-encoding", "connection")

  private val Crlf = "\r\n".getBytes(ISO_8859_1)
  private val LastChunk = "0\r\n".getBytes(ISO_8859_1)
  private val Continue = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(ISO_8859_1)

  def reasonPhrase(code: Int): String = code match
    case 100 => "Continue"
    case 101 => "Switching Protocols"
    case 200 => "OK"
    case 201 => "Created"
    case 202 => "Accepted"
    case 203 => "Non-Authoritative Information"
    case 204 => "No Content"
    case 205 => "Reset Content"
    case 206 => "Partial Content"
    case 300 => "Multiple Choices"
    case 301 => "Moved Permanently"
    case 302 => "Found"
    case 303 => "See Other"
    case 304 => "Not Modified"
    case 307 => "Temporary Redirect"
    case 308 => "Permanent Redirect"
    case 400 => "Bad Request"
    case 401 => "Unauthorized"
    case 402 => "Payment Required"
    case 403 => "Forbidden"
    case 404 => "Not Found"
    case 405 => "Method Not Allowed"
    case 406 => "Not Acceptable"
    case 407 => "Proxy Authentication Required"
    case 408 => "Request Timeout"
    case 409 => "Conflict"
    case 410 => "Gone"
    case 411 => "Length Required"
    case 412 => "Precondition Failed"
    case 413 => "Content Too Large"
    case 414 => "URI Too Long"
    case 415 => "Unsupported Media Type"
    case 416 => "Range Not Satisfiable"
    case 417 => "Expectation Failed"
    case 421 => "Misdirected Request"
    case 422 => "Unprocessable Content"
    case 426 => "Upgrade Required"
    case 428 => "Precondition Required"
    case 429 => "Too Many Requests"
    case 431 => "Request Header Fields Too Large"
    case 451 => "Unavailable For Legal Reasons"
    case 500 => "Internal Server Error"
    case 501 => "Not Implemented"
    case 502 => "Bad Gateway"
    case 503 => "Service Unavailable"
    case 504 => "Gateway Timeout"
    case 505 => "HTTP Version Not Supported"
    case _ => ""

/** The current date in IMF-fixdate format (RFC 9110 §5.6.7), cached per
  * second.
  */
private[httpd] object HttpDate:
  private val format = java.time.format.DateTimeFormatter
    .ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
    .withZone(java.time.ZoneOffset.UTC)

  private final class Cached(val second: Long, val value: String)
  @volatile private var cached = Cached(-1, "")

  def now(): String =
    val second = System.currentTimeMillis() / 1000
    val c = cached
    if c.second == second then c.value
    else
      val value = format.format(java.time.Instant.ofEpochSecond(second))
      cached = Cached(second, value)
      value
