package keg.httpd

import java.net.SocketAddress
import javax.net.ssl.SSLSession
import scala.concurrent.duration.*

/** The server's implementation of [[Request]], for one exchange: the
  * protocol-independent part. The body comes from the protocol, see
  * [[RequestSource]].
  *
  * @param upgrade the requested protocol upgrade, or null
  * @param sendContinue sends `100 Continue` to the client, unless the
  *   response has already been sent
  */
private[httpd] final class ServerRequest(
  _method: String,
  _target: String,
  _version: String,
  _headers: Headers,
  upgrade: String | Null,
  source: RequestSource,
  defaultMaxBodySize: Long,
  defaultBodyTimeout: Duration,
  defaultMinBodyRate: DataRate,
  remote: SocketAddress,
  tls: Option[SSLSession],
  sendContinue: () => Unit
) extends Request:

  private var stream: BodyInputStream | Null = null

  def method(): String = _method
  def target(): String = _target
  def version(): String = _version
  def headers(): Headers = _headers
  def upgradeProtocol(): Option[String] = Option(upgrade)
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

    if source.length > max then
      // Rejected without reading. The body (if the client sends it) is unread.
      stream = Broken
      throw new PayloadTooLargeException(max)

    source.limits(t, rate)
    if source.expectContinue && source.length != 0 then sendContinue()

    val s = source.open(max)
    stream = s
    s

  /** Whether the request body (if any) has been read to the end. */
  def bodyConsumed: Boolean = stream match
    case null => source.length == 0
    case s: BodyInputStream => s.complete

  def trailers(): Headers =
    val s = stream
    if s == null || !s.complete then
      throw new IllegalStateException("the body has not been read to the end")
    s.trailers

  /** Called by the server once the handler has returned. Discards up to
    * `maxDrain` bytes of unread body, within the given deadline, if the
    * protocol needs to.
    *
    * @return true if the whole request has been consumed and the connection
    *   can be reused for the next one
    */
  def finish(maxDrain: Long, deadline: Long): Boolean =
    if stream eq Broken then false
    else source.finish(stream, maxDrain, deadline)

  private object Broken extends BodyInputStream:
    def complete = false
    protected def readBody(buf: Array[Byte], off: Int, len: Int) =
      throw new IllegalStateException("unreachable")
    override def broken = true

private[httpd] object ServerRequest:

  /** An HTTP/1.x request, see [[Http1Source]]. */
  def apply(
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
