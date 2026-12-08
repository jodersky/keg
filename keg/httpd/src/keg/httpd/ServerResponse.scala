package keg.httpd

import java.io.IOException
import java.nio.channels.FileChannel
import scala.concurrent.duration.*

/** The server's implementation of [[Response]], for one exchange: the
  * protocol-independent part. Framing and sending are the protocol's, see
  * [[ResponseSink]].
  *
  * Status and headers are decided when [[body]] is called. Until the head has
  * reached the client, the server can still replace the response with an
  * error (see [[sendError]]).
  *
  * @param sink the protocol's side of the response
  * @param guard enforces write deadlines and rates
  * @param isHead whether the request method is HEAD
  * @param tunnels what [[tunnel]] needs from the exchange; null if tunnels
  *   aren't possible
  */
private[httpd] final class ServerResponse(
  sink: ResponseSink,
  guard: IoGuard,
  isHead: Boolean,
  defaultWriteTimeout: Duration,
  defaultMinWriteRate: DataRate,
  tunnels: ServerResponse.TunnelSupport | Null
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
  private var out: BodySink | Null = null

  /** Whether any of the response has reached the client, in which case it
    * can no longer be replaced.
    */
  def headSent: Boolean = sink.headSent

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
    state = State.Streaming
    applyLimits()
    // The protocol may send a large head right away. If that fails, the error
    // is reported by the stream.
    try out = sink.open(head(), length, bodyAllowed, closeRequested)
    catch case _: IOException => state = State.Broken
    new BodyStream

  def trailer(name: String, value: String): Unit =
    if state != State.Streaming then
      throw new IllegalStateException("trailers can only be added while sending the body")
    if !bodyAllowed || !sink.trailersAllowed then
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
    statusCode = 0 // chosen by the protocol
    reason = ""
    state = State.Tunnel
    applyLimits()
    try sink.tunnel(t, head())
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
    if state == State.Done then sink.keepAlive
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

  /** Send `100 Continue`, unless the head has already been sent. May be
    * called from another thread than the one writing the response.
    */
  def sendContinue(): Unit =
    if !headSent then
      applyLimits()
      sink.sendContinue()

  /** Replace the response with an empty error response, and close the
    * connection afterwards. Possible only as long as the head has not been
    * sent.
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
      sink.discard() // head and body data of the replaced response, if any
      applyLimits()
      sink.open(head(), length, bodyAllowed, close = true).close(null)
      state = State.Done
    catch
      case e: IOException =>
        state = State.Broken
        throw e

  // --- implementation ------------------------------------------------------

  private def bodyAllowed: Boolean =
    !isHead && statusCode != 204 && statusCode != 304

  /** Status, reason and headers, with a date. */
  private def head(): ResponseHead =
    // RFC 9110 §6.6.1: origin servers with a clock must send a date
    if headers.result().get("date").isEmpty then headers.add("date", HttpDate.now())
    ResponseHead(statusCode, reason, headers.result())

  /** The response body: checks, then the protocol's [[BodySink]]. */
  private final class BodyStream extends BodyOutputStream:
    private var written = 0L // body bytes accepted from the application

    private def checkWritable(): BodySink =
      state match
        case State.Streaming => out.nn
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
      val o = checkWritable()
      if len == 0 then return
      checkLength(len)
      written += len
      if !bodyAllowed then return // discarded
      guarded(o.write(b, off, len))

    def transferFrom(in: java.io.InputStream): Long =
      val o = checkWritable()
      if !bodyAllowed then return 0
      val max = if length >= 0 then length - written else Long.MaxValue
      var total = 0L
      guarded:
        total = o.transferFrom(in, max)
        written += total
        // the declared length is reached, so `in` must be at its end
        if total == max && in.read() != -1 then
          throw new IOException("response body exceeds the declared content length")
      total

    def transferFrom(file: FileChannel, position: Long, count: Long): Unit =
      require(position >= 0 && count >= 0, "position and count must not be negative")
      val o = checkWritable()
      checkLength(count)
      if !bodyAllowed || count == 0 then return
      guarded(o.transferFile(file, position, count))
      written += count

    override def flush(): Unit =
      val o = checkWritable()
      guarded(o.flush())

    override def close(): Unit =
      if state == State.Done then return
      val o = checkWritable()
      if bodyAllowed && length >= 0 && written < length then
        state = State.Broken
        throw new IOException(
          s"response body closed after $written of $length declared bytes"
        )
      guarded(o.close(trailers match
        case null => null
        case t: Headers.Builder => t.result()
      ))
      state = State.Done

    private inline def guarded(inline body: Unit): Unit =
      try body
      catch
        case e: IOException =>
          state = State.Broken
          throw e

  private def validName(name: String): String =
    require(Syntax.isToken(name), s"invalid header name: '$name'")
    val n = Syntax.toLowerAscii(name)
    require(!Reserved.contains(n), s"header '$n' is managed by the server")
    n

  private def validValue(name: String, value: String): String =
    require(Syntax.isFieldValue(value), s"invalid value for header '$name'")
    value

private[httpd] object ServerResponse:

  /** An HTTP/1.1 response, see [[Http1Sink]]. */
  def apply(
    out: ConnectionOutput,
    guard: IoGuard,
    isHead: Boolean,
    http11: Boolean,
    requestKeepAlive: Boolean,
    defaultWriteTimeout: Duration,
    defaultMinWriteRate: DataRate = DataRate.Off,
    closing: () => Boolean = () => false,
    tunnels: TunnelSupport | Null = null
  ): ServerResponse =
    new ServerResponse(
      Http1Sink(out, http11, requestKeepAlive, closing),
      guard,
      isHead,
      defaultWriteTimeout,
      defaultMinWriteRate,
      tunnels
    )

  enum State:
    case Open, Streaming, Done, Broken, Tunnel

  /** What a response needs from its exchange to open a tunnel. */
  trait TunnelSupport:
    def isConnect: Boolean
    /** The requested upgrade, or null. */
    def upgrade: String | Null
    /** Whether the request body has been read to the end. */
    def requestConsumed: Boolean
    /** Called once the head has been sent. */
    def open(): Tunnel

  /** Headers that the server sets itself. (HTTP/2 also drops the other
    * connection-specific headers, see [[http2.Http2.ConnectionSpecific]].)
    */
  private val Reserved = Set("content-length", "transfer-encoding", "connection")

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
