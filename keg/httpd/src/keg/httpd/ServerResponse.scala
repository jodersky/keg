package keg.httpd

import java.io.{EOFException, IOException}
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.ISO_8859_1
import scala.concurrent.duration.*

/** The server's implementation of [[Response]], for one request on a
  * connection.
  *
  * Status, headers and framing are decided when [[body]] is called: a
  * declared content length gives a fixed-length body, otherwise it is chunked
  * (or delimited by closing the connection for HTTP/1.0 clients). The head is
  * put in the connection's buffer, and nothing is sent until the buffer fills
  * up, the body is flushed, or it is closed. Until then, the server can still
  * replace the response with an error (see [[sendError]]).
  *
  * @param out the connection's output
  * @param guard enforces write deadlines on `out`
  * @param isHead whether the request method is HEAD
  * @param http11 whether the client speaks HTTP/1.1 (otherwise 1.0)
  * @param requestKeepAlive whether the client allows reusing the connection
  * @param closing whether the server is shutting down, in which case the
  *   connection is not reused
  * @param tunnels what [[tunnel]] needs from the connection; null if tunnels
  *   aren't possible
  */
private[httpd] final class ServerResponse(
  out: ConnectionOutput,
  guard: IoGuard,
  isHead: Boolean,
  http11: Boolean,
  requestKeepAlive: Boolean,
  defaultWriteTimeout: Duration,
  defaultMinWriteRate: DataRate = DataRate.Off,
  closing: () => Boolean = () => false,
  tunnels: ServerResponse.TunnelSupport | Null = null
) extends Response:
  import ServerResponse.*

  private var state = State.Open
  private var statusCode = 200
  private var reason = ""
  private var headers = new Headers.Builder
  private var length = -1L
  private var closeRequested = false
  private var timeoutSet = false
  private var rateSet = false

  private var trailers: Headers.Builder | Null = null
  private var stream: BodyStream | Null = null

  private var committed = false // head put in the buffer
  private var sendsAtCommit = 0L
  private var _keepAlive = false

  /** Whether the status line and headers have been sent, in which case the
    * response can no longer be replaced.
    */
  def headSent: Boolean = committed && out.sends != sendsAtCommit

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

  def minWriteRate(rate: DataRate): Unit =
    rateSet = true
    guard.setMinRate(rate)

  /** Apply the defaults for limits the application hasn't set. */
  private def applyLimits(): Unit =
    if !timeoutSet then guard.setTimeout(defaultWriteTimeout)
    if !rateSet then guard.setMinRate(defaultMinWriteRate)

  def body(): BodyOutputStream =
    checkOpen()
    val f =
      if !bodyAllowed || length >= 0 then Framing.Fixed // sends the declared length, if any
      else if http11 then Framing.Chunked
      else Framing.CloseDelimited
    state = State.Streaming
    // A head larger than the buffer is sent right away. If that fails, the
    // error is reported by the stream.
    try commit(f)
    catch case _: IOException => state = State.Broken
    val s = new BodyStream
    stream = s
    s

  def trailer(name: String, value: String): Unit =
    if state != State.Streaming then
      throw new IllegalStateException("trailers can only be added while sending the body")
    if framing != Framing.Chunked || !bodyAllowed then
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

  def tunnel(): Tunnel =
    checkOpen()
    val t = tunnels
    if t == null || (!t.isConnect && t.upgrade == null) then
      throw new IllegalStateException("not an upgrade or CONNECT request")
    if !t.requestConsumed then
      throw new IllegalStateException("the request body must be read to the end first")
    statusCode = if t.isConnect then 200 else 101
    reason = ""
    state = State.Tunnel
    commit(Framing.Tunnel)
    try out.flush()
    catch
      case e: IOException =>
        state = State.Broken
        throw e
    t.open()

  // --- server API ----------------------------------------------------------

  /** Called by the server once the handler has returned normally.
    *
    * @return true if the response is complete and the connection can be
    *   reused
    */
  def finish(): Boolean =
    if state == State.Done then _keepAlive
    else if state == State.Tunnel then false
    else
      // The application didn't complete the response. If nothing was sent
      // yet, it can still be replaced by an error.
      if !headSent then sendError(500)
      false

  /** Whether the application completed the response (closed the body, or
    * used a tunnel).
    */
  def complete: Boolean = state == State.Done || state == State.Tunnel

  /** Send `100 Continue`, unless the head has already been sent. */
  def sendContinue(): Unit =
    if !headSent then
      applyLimits()
      // body data may be buffered already; this must go out before it
      out.writeDirect(Continue)

  /** Replace the response with an empty error response, and close the
    * connection afterwards. Possible only as long as the head has not been
    * written.
    */
  def sendError(code: Int): Unit =
    if headSent then throw new IllegalStateException("response already sent")
    statusCode = code
    reason = ""
    headers = new Headers.Builder
    trailers = null
    length = 0
    closeRequested = true
    state = State.Streaming
    try
      out.discard() // head and body data of the replaced response, if any
      commit(Framing.Fixed)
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

  /** Put the status line and headers, with the given framing, in the
    * connection's buffer.
    */
  private def commit(f: Framing): Unit =
    framing = f
    _keepAlive = requestKeepAlive && !closeRequested && f != Framing.CloseDelimited &&
      f != Framing.Tunnel && !closing()
    applyLimits()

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
      case Framing.Tunnel =>
    if f == Framing.Tunnel then
      // RFC 9110 §7.8; nothing for CONNECT (§9.3.6: no framing headers)
      if statusCode == 101 then
        sb.append("connection: upgrade\r\nupgrade: ").append(tunnels.nn.upgrade).append("\r\n")
    else if http11 && !_keepAlive then sb.append("connection: close\r\n")
    else if !http11 && _keepAlive then sb.append("connection: keep-alive\r\n")
    sb.append("\r\n")

    committed = true
    sendsAtCommit = out.sends
    out.write(sb.toString.getBytes(ISO_8859_1))

  /** The response body.
    *
    * Data is buffered in the connection's buffer, behind the head (and, after
    * a chunked body's first send, behind the previous chunk's CRLF). Each send
    * is one gathering write of: what precedes the data, the chunk header, the
    * buffered data, an array too large to buffer (if any), and the chunk's
    * CRLF (plus the last chunk and trailers on close). Every send of a chunked
    * body is one chunk, so chunks are as large as the buffer, whatever the
    * size of the application's writes.
    */
  private final class BodyStream extends BodyOutputStream:
    private var written = 0L // body bytes accepted from the application
    private var dataStart = out.position // buffered body data starts here
    private def chunked = framing == Framing.Chunked

    private def checkWritable(): Unit =
      state match
        case State.Streaming =>
        case State.Broken => throw new IOException("response broken by a previous error")
        case _ => throw new IOException("stream closed")

    private def checkLength(n: Long): Unit =
      if length >= 0 && written + n > length then
        throw new IOException("response body exceeds the declared content length")

    def write(b: Int): Unit =
      val a = new Array[Byte](1)
      a(0) = b.toByte
      write(a, 0, 1)

    override def write(b: Array[Byte], off: Int, len: Int): Unit =
      java.util.Objects.checkFromIndexSize(off, len, b.length)
      checkWritable()
      if len == 0 then return
      checkLength(len)
      written += len
      if !bodyAllowed then return // discarded
      guarded:
        if len <= out.space then out.append(b, off, len)
        else if len >= out.size / 2 then
          // large: sent along with what's buffered, without copying
          send(ByteBuffer.wrap(b, off, len), last = false)
        else
          var pos = off
          var left = len
          while left > 0 do
            val n = math.min(left, room())
            out.append(b, pos, n)
            pos += n
            left -= n

    def transferFrom(in: java.io.InputStream): Long =
      checkWritable()
      if !bodyAllowed then return 0
      var total = 0L
      guarded:
        var done = false
        while !done do
          val max =
            if length >= 0 then math.min(room().toLong, length - written).toInt
            else room()
          if max == 0 then
            // the declared length is reached, so `in` must be at its end
            if in.read() != -1 then
              throw new IOException("response body exceeds the declared content length")
            done = true
          else
            val n = out.appendFrom(in, max)
            if n < 0 then done = true
            else
              written += n
              total += n
      total

    def transferFrom(file: FileChannel, position: Long, count: Long): Unit =
      require(position >= 0 && count >= 0, "position and count must not be negative")
      checkWritable()
      checkLength(count)
      if !bodyAllowed || count == 0 then return
      guarded:
        if count <= out.space then
          // small: copied into the buffer, saving a system call
          var pos = position
          val end = position + count
          while pos < end do
            val n = out.appendFrom(file, pos, (end - pos).toInt)
            if n < 0 then
              throw new EOFException(s"file ended after ${pos - position} of $count bytes")
            pos += n
        else
          // zero copy: send what's buffered and the chunk header, then the
          // file (sendfile), then buffer the chunk's CRLF
          if chunked then
            val dataLength = out.position - dataStart
            out.gather(Array(
              out.slice(0, dataStart),
              chunkHeader(dataLength + count),
              out.slice(dataStart, out.position)
            ))
            out.discard()
          out.transferFile(file, position, count)
          if chunked then out.append(Crlf, 0, Crlf.length)
          dataStart = out.position
      written += count

    /** Room in the buffer, sending it if it is full. */
    private def room(): Int =
      if out.space == 0 then send(null, last = false)
      out.space

    override def flush(): Unit =
      checkWritable()
      guarded(send(null, last = false))

    override def close(): Unit =
      if state == State.Done then return
      checkWritable()
      if bodyAllowed && length >= 0 && written < length then
        state = State.Broken
        throw new IOException(
          s"response body closed after $written of $length declared bytes"
        )
      guarded(send(null, last = true))
      state = State.Done

    private inline def guarded(inline body: Unit): Unit =
      try body
      catch
        case e: IOException =>
          state = State.Broken
          throw e

    /** Send everything buffered and `extra`, as one chunk if chunked. */
    private def send(extra: ByteBuffer | Null, last: Boolean): Unit =
      val extraLength = if extra == null then 0 else extra.remaining
      if !chunked then
        if extra == null then out.send()
        else
          out.gather(Array(out.slice(0, out.position), extra))
          out.discard()
      else
        val dataLength = out.position - dataStart + extraLength
        val bufs = new Array[ByteBuffer](6)
        var n = 0
        def add(b: ByteBuffer) =
          bufs(n) = b
          n += 1
        add(out.slice(0, dataStart))
        if dataLength > 0 then
          add(chunkHeader(dataLength))
          add(out.slice(dataStart, out.position))
          if extra != null then add(extra)
          add(ByteBuffer.wrap(Crlf))
        if last then add(ByteBuffer.wrap(lastChunk()))
        out.gather(if n == bufs.length then bufs else java.util.Arrays.copyOf(bufs, n))
        out.discard()
      dataStart = 0

    private def chunkHeader(n: Long): ByteBuffer =
      ByteBuffer.wrap((java.lang.Long.toHexString(n) + "\r\n").getBytes(ISO_8859_1))

    /** The last chunk, trailers and the final CRLF. */
    private def lastChunk(): Array[Byte] = trailers match
      case null => LastChunk
      case t: Headers.Builder =>
        val h = t.result()
        val sb = new java.lang.StringBuilder("0\r\n")
        var i = 0
        while i < h.size do
          sb.append(h.names(i)).append(": ").append(h.values(i)).append("\r\n")
          i += 1
        sb.append("\r\n").toString.getBytes(ISO_8859_1)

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
    case Open, Streaming, Done, Broken, Tunnel

  enum Framing:
    case Fixed, Chunked, CloseDelimited, Tunnel

  /** What a response needs from its connection to open a tunnel. */
  trait TunnelSupport:
    def isConnect: Boolean
    /** The requested upgrade, or null. */
    def upgrade: String | Null
    /** Whether the request body has been read to the end. */
    def requestConsumed: Boolean
    /** Called once the head has been sent. */
    def open(): Tunnel

  private val Reserved = Set("content-length", "transfer-encoding", "connection")

  private val Crlf = "\r\n".getBytes(ISO_8859_1)
  private val LastChunk = "0\r\n\r\n".getBytes(ISO_8859_1)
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
  private final class Cached(val second: Long, val value: String)
  @volatile private var cached = Cached(-1, "")

  def now(): String =
    val second = System.currentTimeMillis() / 1000
    val c = cached
    if c.second == second then c.value
    else
      val value = format(second)
      cached = Cached(second, value)
      value

  private val Days = Array("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
  private val Months =
    Array("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

  /** Format seconds since the epoch, e.g. "Sun, 06 Nov 1994 08:49:37 GMT".
    * (Written out rather than with java.time, which Scala Native lacks.)
    */
  def format(epochSecond: Long): String =
    val days = Math.floorDiv(epochSecond, 86400L)
    val secs = Math.floorMod(epochSecond, 86400L).toInt
    // civil date from days (H. Hinnant, "chrono-Compatible Low-Level Date Algorithms")
    val z = days + 719468
    val era = Math.floorDiv(z, 146097L)
    val doe = z - era * 146097 // [0, 146096]
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365 // [0, 399]
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100) // [0, 365]
    val mp = (5 * doy + 2) / 153 // [0, 11], from March
    val day = (doy - (153 * mp + 2) / 5 + 1).toInt
    val month = (if mp < 10 then mp + 3 else mp - 9).toInt
    val year = yoe + era * 400 + (if month <= 2 then 1 else 0)
    val weekday = Math.floorMod(days + 4, 7L).toInt // 1970-01-01 was a Thursday

    val sb = new java.lang.StringBuilder(29)
    def two(n: Int) = sb.append((n / 10 + '0').toChar).append((n % 10 + '0').toChar)
    sb.append(Days(weekday)).append(", ")
    two(day)
    sb.append(' ').append(Months(month - 1)).append(' ').append(year).append(' ')
    two(secs / 3600)
    sb.append(':')
    two(secs / 60 % 60)
    sb.append(':')
    two(secs % 60)
    sb.append(" GMT").toString
