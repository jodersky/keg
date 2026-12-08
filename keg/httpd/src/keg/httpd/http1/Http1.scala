package keg.httpd
package http1

import java.io.EOFException
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.ISO_8859_1
import javax.net.ssl.SSLSession
import scala.concurrent.duration.*
import keg.httpd.exchange.*
import keg.httpd.io.{BufferedInput, ConnectionOutput, IoGuard}

/** The HTTP/1.x side of a response.
  *
  * A declared content length gives a fixed-length body, otherwise it is
  * chunked (or delimited by closing the connection for HTTP/1.0 clients). The
  * head is put in the connection's buffer, and nothing is sent until the
  * buffer fills up, the body is flushed, or it is closed.
  *
  * @param out the connection's output
  * @param http11 whether the client speaks HTTP/1.1 (otherwise 1.0)
  * @param requestKeepAlive whether the client allows reusing the connection
  * @param closing whether the server is shutting down, in which case the
  *   connection is not reused
  */
private[httpd] final class Http1Sink(
  out: ConnectionOutput,
  http11: Boolean,
  requestKeepAlive: Boolean,
  closing: () => Boolean
) extends ResponseSink:
  import Http1Sink.*

  // out.sends when the head was put in the buffer; -1 before
  @volatile private var sendsAtCommit = -1L
  private var _keepAlive = false
  private var framing = Framing.Fixed

  def headSent: Boolean =
    val s = sendsAtCommit
    s >= 0 && out.sends != s

  def keepAlive: Boolean = _keepAlive

  // body data may be buffered already; this must go out before it
  def sendContinue(): Unit = out.writeDirect(Continue, unless = headSent)

  def open(head: ResponseHead, length: Long, bodyAllowed: Boolean, close: Boolean): BodySink =
    val f =
      if !bodyAllowed || length >= 0 then Framing.Fixed // sends the declared length, if any
      else if http11 then Framing.Chunked
      else Framing.CloseDelimited
    commit(head.status, head.reason, head.headers, length, f, close, null)
    new Body(bodyAllowed)

  def trailersAllowed: Boolean = framing == Framing.Chunked

  def discard(): Unit = out.discard()

  def tunnel(t: ServerResponse.TunnelSupport, head: ResponseHead): Unit =
    val status = if t.isConnect then 200 else 101
    commit(status, "", head.headers, -1, Framing.Tunnel, close = true, t.upgrade)
    out.flush()

  /** Put the status line and headers, with the given framing, in the
    * connection's buffer.
    */
  private def commit(
    status: Int,
    reason: String,
    h: Headers,
    length: Long,
    f: Framing,
    close: Boolean,
    upgrade: String | Null
  ): Unit =
    framing = f
    _keepAlive = requestKeepAlive && !close && f != Framing.CloseDelimited &&
      f != Framing.Tunnel && !closing()

    val sb = new java.lang.StringBuilder(256)
    sb.append("HTTP/1.1 ").append(status).append(' ')
    sb.append(if reason.isEmpty then ServerResponse.reasonPhrase(status) else reason).append("\r\n")
    var i = 0
    while i < h.size do
      sb.append(h.names(i)).append(": ").append(h.values(i)).append("\r\n")
      i += 1
    f match
      case Framing.Fixed =>
        // RFC 9110 §8.6: never with 204
        if length >= 0 && status != 204 then
          sb.append("content-length: ").append(length).append("\r\n")
      case Framing.Chunked =>
        sb.append("transfer-encoding: chunked\r\n")
      case Framing.CloseDelimited =>
      case Framing.Tunnel =>
    if f == Framing.Tunnel then
      // RFC 9110 §7.8; nothing for CONNECT (§9.3.6: no framing headers)
      if status == 101 then
        sb.append("connection: upgrade\r\nupgrade: ").append(upgrade).append("\r\n")
    else if http11 && !_keepAlive then sb.append("connection: close\r\n")
    else if !http11 && _keepAlive then sb.append("connection: keep-alive\r\n")
    sb.append("\r\n")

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
  private final class Body(bodyAllowed: Boolean) extends BodySink:
    private var dataStart = out.position // buffered body data starts here
    private def chunked = bodyAllowed && framing == Framing.Chunked

    def write(b: Array[Byte], off: Int, len: Int): Unit =
      if len <= out.space then out.append(b, off, len)
      else if len >= out.size / 2 then
        // large: sent along with what's buffered, without copying
        send(ByteBuffer.wrap(b, off, len), last = false, null)
      else
        var pos = off
        var left = len
        while left > 0 do
          val n = math.min(left, room())
          out.append(b, pos, n)
          pos += n
          left -= n

    def transferFrom(in: java.io.InputStream, max: Long): Long =
      var total = 0L
      var done = false
      while !done && total < max do
        val n = out.appendFrom(in, math.min(room().toLong, max - total).toInt)
        if n < 0 then done = true
        else total += n
      total

    def transferFile(file: FileChannel, position: Long, count: Long): Unit =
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

    /** Room in the buffer, sending it if it is full. */
    private def room(): Int =
      if out.space == 0 then send(null, last = false, null)
      out.space

    def flush(): Unit = send(null, last = false, null)

    def close(trailers: Headers | Null): Unit = send(null, last = true, trailers)

    /** Send everything buffered and `extra`, as one chunk if chunked. */
    private def send(extra: ByteBuffer | Null, last: Boolean, trailers: Headers | Null): Unit =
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
        if last then add(ByteBuffer.wrap(lastChunk(trailers)))
        out.gather(if n == bufs.length then bufs else java.util.Arrays.copyOf(bufs, n))
        out.discard()
      dataStart = 0

    private def chunkHeader(n: Long): ByteBuffer =
      ByteBuffer.wrap((java.lang.Long.toHexString(n) + "\r\n").getBytes(ISO_8859_1))

    /** The last chunk, trailers and the final CRLF. */
    private def lastChunk(trailers: Headers | Null): Array[Byte] = trailers match
      case null => LastChunk
      case h: Headers =>
        val sb = new java.lang.StringBuilder("0\r\n")
        var i = 0
        while i < h.size do
          sb.append(h.names(i)).append(": ").append(h.values(i)).append("\r\n")
          i += 1
        sb.append("\r\n").toString.getBytes(ISO_8859_1)

private[httpd] object Http1Sink:

  /** An HTTP/1.x response. */
  def response(
    out: ConnectionOutput,
    guard: IoGuard,
    isHead: Boolean,
    http11: Boolean,
    requestKeepAlive: Boolean,
    defaultWriteTimeout: Duration,
    defaultMinWriteRate: DataRate = DataRate.Off,
    closing: () => Boolean = () => false,
    tunnels: ServerResponse.TunnelSupport | Null = null
  ): ServerResponse =
    new ServerResponse(
      Http1Sink(out, http11, requestKeepAlive, closing),
      guard,
      isHead,
      defaultWriteTimeout,
      defaultMinWriteRate,
      tunnels
    )

  enum Framing:
    case Fixed, Chunked, CloseDelimited, Tunnel

  private val Crlf = "\r\n".getBytes(ISO_8859_1)
  private val LastChunk = "0\r\n\r\n".getBytes(ISO_8859_1)
  private val Continue = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(ISO_8859_1)

/** The HTTP/1.x side of a request body: fixed-length or chunked, read from
  * the connection's buffered input.
  *
  * @param fieldParser parses chunked trailers
  */
private[httpd] final class Http1Source(head: RequestHead, in: BufferedInput, fieldParser: HeadParser)
    extends RequestSource:

  def length: Long = head.framing match
    case Framing.Length(n) => n
    case Framing.Chunked => -1

  def expectContinue: Boolean = head.expectContinue

  def limits(timeout: Duration, minRate: DataRate): Unit =
    timeout match
      case d: FiniteDuration =>
        val nanos = d.toNanos
        // far-away deadlines would overflow System.nanoTime arithmetic
        if nanos > Long.MaxValue / 4 then in.setIdleTimeout(0)
        else in.setDeadline(System.nanoTime() + nanos)
      case Duration.Inf => in.setIdleTimeout(0)
      case _ => in.setDeadline(System.nanoTime()) // MinusInf: already expired
    in.setMinRate(minRate)

  def open(maxSize: Long): BodyInputStream = head.framing match
    case Framing.Length(0) => EmptyInputStream()
    case Framing.Length(n) => FixedLengthInputStream(in, n)
    case Framing.Chunked => ChunkedInputStream(in, fieldParser, maxSize)

  def finish(stream: BodyInputStream | Null, maxDrain: Long, deadline: Long): Boolean =
    val s = stream match
      case null =>
        if head.framing == Framing.Length(0) then return true
        // The client was told to wait for 100 Continue, which was never sent.
        // It may or may not send the body, so the connection is in an
        // unknown state.
        if head.expectContinue then return false
        open(Long.MaxValue)
      case s: BodyInputStream => s
    in.setDeadline(deadline)
    in.setMinRate(DataRate.Off) // bounded by the deadline
    s.drain(maxDrain)

private[httpd] object Http1Source:

  /** An HTTP/1.x request. */
  def request(
    head: RequestHead,
    in: BufferedInput,
    fieldParser: HeadParser,
    defaultMaxBodySize: Long,
    defaultBodyTimeout: Duration,
    defaultMinBodyRate: DataRate,
    remote: SocketAddress,
    tls: Option[SSLSession],
    sendContinue: () => Unit
  ): ServerRequest =
    new ServerRequest(
      head.method,
      head.target,
      head.version,
      head.headers,
      head.upgrade,
      Http1Source(head, in, fieldParser),
      defaultMaxBodySize,
      defaultBodyTimeout,
      defaultMinBodyRate,
      remote,
      tls,
      sendContinue
    )
