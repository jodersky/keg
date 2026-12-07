package keg.httpd

import java.net.SocketAddress
import javax.net.ssl.SSLSession
import scala.concurrent.duration.*

/** The server's implementation of [[Request]], for one request on a
  * connection.
  *
  * @param sendContinue writes `100 Continue` to the client. The server must
  *   skip it if the response has already been committed.
  */
private[httpd] final class ServerRequest(
  head: RequestHead,
  in: BufferedInput,
  fieldParser: HeadParser,
  defaultMaxBodySize: Long,
  defaultBodyTimeout: Duration,
  defaultMinBodyRate: DataRate,
  remote: SocketAddress,
  tls: Option[SSLSession],
  sendContinue: () => Unit
) extends Request:

  private var stream: BodyInputStream | Null = null
  private var continued = false

  def method(): String = head.method
  def target(): String = head.target
  def version(): String = head.version
  def headers(): Headers = head.headers
  def upgradeProtocol(): Option[String] = Option(head.upgrade)
  def remoteAddress(): SocketAddress = remote
  def tlsSession(): Option[SSLSession] = tls

  def body(
    maxSize: Long | Null,
    timeout: Duration | Null,
    minRate: DataRate | Null
  ): java.io.InputStream =
    if stream != null then throw new IllegalStateException("body() may only be called once")
    val max: Long = maxSize match
      case null => defaultMaxBodySize
      case n: Long => n
    require(max >= 0, "maxSize must not be negative")
    val t: Duration = timeout match
      case null => defaultBodyTimeout
      case d: Duration => d
    require(t ne Duration.Undefined, "timeout must not be Duration.Undefined")
    val rate: DataRate = minRate match
      case null => defaultMinBodyRate
      case r: DataRate => r

    head.framing match
      case Framing.Length(n) if n > max =>
        // Rejected without reading. The body (if the client sends it) is
        // unread, so the connection can't be reused.
        stream = Broken
        throw new PayloadTooLargeException(max)
      case _ =>

    setDeadline(t)
    in.setMinRate(rate)
    if head.expectContinue && head.framing != Framing.Length(0) then
      sendContinue()
      continued = true

    val s = openStream(max)
    stream = s
    s

  /** Whether the request body (if any) has been read to the end. */
  def bodyConsumed: Boolean = stream match
    case null => head.framing == Framing.Length(0)
    case s: BodyInputStream => s.complete

  def trailers(): Headers =
    val s = stream
    if s == null || !s.complete then
      throw new IllegalStateException("the body has not been read to the end")
    s.trailers

  private def setDeadline(timeout: Duration): Unit =
    timeout match
      case d: FiniteDuration =>
        val nanos = d.toNanos
        // far-away deadlines would overflow System.nanoTime arithmetic
        if nanos > Long.MaxValue / 4 then in.setIdleTimeout(0)
        else in.setDeadline(System.nanoTime() + nanos)
      case Duration.Inf => in.setIdleTimeout(0)
      case _ => in.setDeadline(System.nanoTime()) // MinusInf: already expired

  private def openStream(max: Long): BodyInputStream = head.framing match
    case Framing.Length(0) => EmptyInputStream()
    case Framing.Length(n) => FixedLengthInputStream(in, n)
    case Framing.Chunked => ChunkedInputStream(in, fieldParser, max)

  /** Called by the server once the handler has returned. Discards up to
    * `maxDrain` bytes of unread body, within the given deadline.
    *
    * @return true if the whole request has been consumed and the connection
    *   can be reused for the next one
    */
  def finish(maxDrain: Long, deadline: Long): Boolean =
    val s = stream match
      case null =>
        if head.framing == Framing.Length(0) then return true
        // The client was told to wait for 100 Continue, which was never sent.
        // It may or may not send the body, so the connection is in an
        // unknown state.
        if head.expectContinue then return false
        openStream(Long.MaxValue)
      case s: BodyInputStream => s
    in.setDeadline(deadline)
    in.setMinRate(DataRate.Off) // bounded by the deadline
    s.drain(maxDrain)

  private object Broken extends BodyInputStream:
    def complete = false
    protected def readBody(buf: Array[Byte], off: Int, len: Int) =
      throw new IllegalStateException("unreachable")
    override def broken = true
